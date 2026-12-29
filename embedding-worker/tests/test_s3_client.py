"""Downloads must not leave temp files behind."""

from unittest.mock import MagicMock, patch

import pytest

from storage import s3_client


def test_failed_download_removes_the_temp_file(tmp_path, monkeypatch):
    monkeypatch.setattr(s3_client.tempfile, "tempdir", str(tmp_path))
    s3 = MagicMock()
    s3.download_fileobj.side_effect = ConnectionError("S3 is down")

    with patch.object(s3_client, "_make_client", return_value=s3), pytest.raises(ConnectionError):
        s3_client.download_document("tenant/doc.pdf")

    s3.download_fileobj.assert_called_once()
    assert list(tmp_path.iterdir()) == []
