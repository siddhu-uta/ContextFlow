"""
The worker process that test_crash.py starts and kills.

Runs the real consumer and pipeline. Only S3 and the embedding model are replaced.
CRASH_AT says where the process kills itself with SIGKILL, which no handler can catch:
- "download": while it handles the document whose S3 key is "crash"
- "saved":    after that document's chunks are saved, before it is marked COMPLETED
"""

import logging
import os
import signal
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from consumer import kafka_consumer
from processor import pipeline

CRASH_AT = os.environ.get("CRASH_AT")
_current_key = ""
_real_save_chunks = pipeline.save_chunks


def _crash_if(point: str) -> None:
    if CRASH_AT == point and _current_key == "crash":
        os.kill(os.getpid(), signal.SIGKILL)


def _download(s3_key: str) -> str:
    global _current_key
    _current_key = s3_key
    _crash_if("download")
    with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as file:
        file.write(f"The text of {s3_key}. " * 20)
    return file.name


def _embed(chunks: list[dict]) -> list[dict]:
    for chunk in chunks:
        chunk["embedding"] = [0.1] * 384
    return chunks


def _save_chunks(*args) -> int:
    count = _real_save_chunks(*args)
    _crash_if("saved")
    return count


pipeline.download_document = _download
pipeline.embed_chunks = _embed
pipeline.save_chunks = _save_chunks

logging.basicConfig(level=logging.INFO)
kafka_consumer._consume_loop()
