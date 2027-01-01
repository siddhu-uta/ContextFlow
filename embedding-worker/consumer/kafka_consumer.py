"""
Kafka consumer for document.uploaded events.

Runs in a background thread (started by FastAPI lifespan).
Each message is committed on its own once it is handled, so after a crash the worker continues
with the message it was working on (tests/test_crash.py).
Known defect: a failed document is not retried once a later one commits.
"""

import json
import logging
import threading

from kafka import KafkaConsumer, TopicPartition
from kafka.errors import KafkaError
from kafka.structs import OffsetAndMetadata
from pydantic import ValidationError

from config.settings import settings
from models.events import DocumentUploadedEvent
from processor.pipeline import process

logger = logging.getLogger(__name__)

_stop_event = threading.Event()


def start_consumer_thread() -> threading.Thread:
    """Starts the Kafka consumer in a daemon thread. Returns the thread."""
    thread = threading.Thread(target=_consume_loop, name="kafka-consumer", daemon=True)
    thread.start()
    logger.info("Kafka consumer thread started.")
    return thread


def stop_consumer() -> None:
    _stop_event.set()


def _consume_loop() -> None:
    consumer = _make_consumer()
    logger.info(
        "Subscribing to topic '%s' (group=%s)",
        settings.kafka_topic_document_uploaded,
        settings.kafka_group_id,
    )

    try:
        while not _stop_event.is_set():
            records = consumer.poll(timeout_ms=1000)
            for messages in records.values():
                for message in messages:
                    _handle_message(consumer, message)
    except KafkaError:
        logger.exception("Kafka consumer error")
    finally:
        consumer.close()
        logger.info("Kafka consumer closed.")


def _handle_message(consumer: KafkaConsumer, message) -> None:
    try:
        raw = message.value
        if isinstance(raw, bytes):
            raw = json.loads(raw.decode("utf-8"))

        event = DocumentUploadedEvent(**raw)
        logger.info(
            "Processing document %s (job=%s, tenant=%s)",
            event.documentId, event.jobId, event.tenantId,
        )

        chunk_count = process(event)
        logger.info("Completed document %s — %d chunks", event.documentId, chunk_count)

        # Commit only after successful processing
        _commit(consumer, message)

    except ValidationError as exc:
        logger.error("Malformed event, skipping: %s", exc)
        _commit(consumer, message)  # Don't retry corrupt messages

    except Exception:
        logger.exception("Processing failed; the document is marked FAILED")


def _commit(consumer: KafkaConsumer, message) -> None:
    """Commits this message only. Without arguments, commit() covers the whole polled batch."""
    partition = TopicPartition(message.topic, message.partition)
    consumer.commit({partition: OffsetAndMetadata(message.offset + 1, "")})


def _make_consumer() -> KafkaConsumer:
    return KafkaConsumer(
        settings.kafka_topic_document_uploaded,
        bootstrap_servers=settings.kafka_bootstrap_servers,
        group_id=settings.kafka_group_id,
        auto_offset_reset=settings.kafka_auto_offset_reset,
        enable_auto_commit=False,   # Committed after each message, see module docstring
        value_deserializer=lambda m: m,  # Raw bytes; we deserialize in _handle_message
        consumer_timeout_ms=-1,     # Block indefinitely in poll
        max_poll_interval_ms=600_000,  # 10 min — embedding can be slow for large docs
    )
