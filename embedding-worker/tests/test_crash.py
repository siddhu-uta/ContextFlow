"""
A worker that is killed must not lose documents.

Needs Docker: starts its own Kafka and PostgreSQL. Each test uploads several documents,
so that the worker reads them in one batch, kills the worker part-way through,
starts it again and looks at what happened to every document.
"""

import json
import os
import signal
import socket
import subprocess
import sys
import time
import uuid
from datetime import UTC, datetime
from pathlib import Path

import psycopg2
import pytest
from kafka import KafkaProducer
from testcontainers.core.container import DockerContainer

TESTS = Path(__file__).parent
REPO = TESTS.parent.parent
MIGRATIONS = REPO / "ingestion-service/src/main/resources/db/migration"
TENANT = str(uuid.uuid4())


def _wait_for(check, seconds: float, what: str):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = check()
        if result:
            return result
        time.sleep(0.2)
    pytest.fail(f"Timed out after {seconds:.0f}s waiting for {what}")


@pytest.fixture(scope="module")
def kafka():
    # Clients connect to the address the broker advertises, so the port is chosen up front
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    container = DockerContainer("apache/kafka:3.7.0").with_bind_ports(9092, port)
    for key, value in {
        "KAFKA_NODE_ID": "1",
        "KAFKA_PROCESS_ROLES": "broker,controller",
        "KAFKA_CONTROLLER_QUORUM_VOTERS": "1@localhost:9093",
        "KAFKA_LISTENERS": "PLAINTEXT://:9092,CONTROLLER://:9093",
        "KAFKA_ADVERTISED_LISTENERS": f"PLAINTEXT://localhost:{port}",
        "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP": "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT",
        "KAFKA_CONTROLLER_LISTENER_NAMES": "CONTROLLER",
        "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR": "1",
        "KAFKA_OFFSETS_TOPIC_NUM_PARTITIONS": "1",
        "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS": "0",
    }.items():
        container.with_env(key, value)

    with container:
        # The client library can crash on a broker that is still starting, so wait for its log line
        _wait_for(lambda: b"Kafka Server started" in container.get_logs()[0], 60, "Kafka to start")
        producer = KafkaProducer(bootstrap_servers=f"localhost:{port}", acks="all")
        yield f"localhost:{port}", producer
        producer.close()


@pytest.fixture(scope="module")
def db():
    container = DockerContainer("pgvector/pgvector:0.8.7-pg16").with_exposed_ports(5432)
    for name in ("USER", "PASSWORD", "DB"):
        container.with_env(f"POSTGRES_{name}", "contextflow")

    with container:
        address = {
            "host": container.get_container_host_ip(),
            "port": int(container.get_exposed_port(5432)),
        }

        def connect():
            try:
                return psycopg2.connect(
                    dbname="contextflow", user="contextflow", password="contextflow", **address
                )
            except psycopg2.OperationalError:
                return None

        connection = _wait_for(connect, 60, "PostgreSQL to start")
        connection.autocommit = True
        with connection.cursor() as cur:
            cur.execute((REPO / "scripts/init-db.sql").read_text())
            for migration in sorted(MIGRATIONS.glob("V*.sql")):
                cur.execute(migration.read_text())
        yield connection, address
        connection.close()


class Worker:
    """One topic and consumer group, and the worker processes that read from it."""

    def __init__(self, kafka, db, log_path: Path):
        self.servers, self.producer = kafka
        self.connection, self.address = db
        self.topic = f"test.{uuid.uuid4().hex}"
        self.log_path = log_path
        self.process: subprocess.Popen | None = None

    def upload(self, name: str) -> str:
        """Does what the ingestion service does: a PENDING row, then an event."""
        document_id, job_id = str(uuid.uuid4()), str(uuid.uuid4())
        with self.connection.cursor() as cur:
            cur.execute(
                """INSERT INTO ingestion.documents
                       (id, tenant_id, uploaded_by, original_filename, s3_key, job_id)
                   VALUES (%s, %s, %s, %s, %s, %s)""",
                (document_id, TENANT, str(uuid.uuid4()), name, name, job_id),
            )
        self.send({
            "documentId": document_id,
            "jobId": job_id,
            "tenantId": TENANT,
            "s3Key": name,
            "originalFilename": name,
            "contentType": "text/plain",
            "fileSizeBytes": 1,
            "uploadedAt": datetime.now(UTC).isoformat(),
        })
        return document_id

    def send(self, event: dict) -> None:
        self.producer.send(self.topic, json.dumps(event).encode(), partition=0).get(timeout=20)

    def start(self, crash_at: str = "") -> None:
        env = os.environ | {
            "CRASH_AT": crash_at,
            "KAFKA_BOOTSTRAP_SERVERS": self.servers,
            "KAFKA_TOPIC_DOCUMENT_UPLOADED": self.topic,
            "KAFKA_GROUP_ID": self.topic,
            "DB_HOST": self.address["host"],
            "DB_PORT": str(self.address["port"]),
        }
        with self.log_path.open("a") as log:
            self.process = subprocess.Popen(
                [sys.executable, str(TESTS / "crash_worker.py")],
                env=env, stdout=log, stderr=subprocess.STDOUT,
            )

    def wait_until_killed(self) -> None:
        assert self.process.wait(timeout=60) == -signal.SIGKILL, self.log_path.read_text()

    def finish(self) -> None:
        """
        Waits until the worker has passed every document uploaded so far.
        There is one partition, read in order: once a later document is done,
        an earlier one that is not done never will be.
        """
        last = self.upload("last")
        _wait_for(lambda: self.status(last) == "COMPLETED", 60, "the last document")

    def status(self, document_id: str) -> str:
        with self.connection.cursor() as cur:
            cur.execute("SELECT status FROM ingestion.documents WHERE id = %s", (document_id,))
            return cur.fetchone()[0]

    def chunks(self, document_id: str) -> int:
        with self.connection.cursor() as cur:
            cur.execute(
                "SELECT count(*) FROM ingestion.document_chunks WHERE document_id = %s",
                (document_id,),
            )
            return cur.fetchone()[0]

    def kill(self) -> None:
        if self.process and self.process.poll() is None:
            self.process.kill()
            self.process.wait()


@pytest.fixture
def worker(kafka, db, tmp_path):
    w = Worker(kafka, db, tmp_path / "worker.log")
    yield w
    w.kill()
    print(w.log_path.read_text() if w.log_path.exists() else "")  # pytest shows this on failure


def test_crash_part_way_through_a_batch_loses_no_document(worker):
    names = ["first", "second", "crash", "fourth", "fifth"]
    documents = {name: worker.upload(name) for name in names}

    worker.start(crash_at="download")
    worker.wait_until_killed()
    assert worker.status(documents["second"]) == "COMPLETED"
    assert worker.status(documents["fourth"]) == "PENDING"

    worker.start()
    worker.finish()

    assert {n: worker.status(d) for n, d in documents.items()} == dict.fromkeys(names, "COMPLETED")
    assert all(worker.chunks(d) > 0 for d in documents.values())


def test_crash_after_a_malformed_event_loses_no_document(worker):
    """Skipping a malformed event must skip that event only."""
    worker.send({"documentId": 42})
    documents = {name: worker.upload(name) for name in ("crash", "after")}

    worker.start(crash_at="download")
    worker.wait_until_killed()
    worker.start()
    worker.finish()

    assert {n: worker.status(d) for n, d in documents.items()} == {
        "crash": "COMPLETED", "after": "COMPLETED",
    }


def test_crash_between_saving_chunks_and_marking_the_document_finishes_it(worker):
    document = worker.upload("crash")

    worker.start(crash_at="saved")
    worker.wait_until_killed()
    assert worker.status(document) == "PROCESSING"
    saved = worker.chunks(document)
    assert saved > 0

    worker.start()
    worker.finish()

    assert worker.status(document) == "COMPLETED"
    assert worker.chunks(document) == saved
