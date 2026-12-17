"""Exercise real WAL snapshots and ensure retention only removes owned backups."""

from contextlib import closing
from datetime import datetime, timedelta, timezone
import hashlib
import os
from pathlib import Path
import sqlite3
import tempfile
import unittest

from backup import backup


class BackupTest(unittest.TestCase):
    def test_snapshot_includes_wal_and_retention_is_scoped(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "data").mkdir()
            (root / "backups").mkdir()
            now = datetime(2026, 12, 16, 12, 0, tzinfo=timezone.utc)
            old = root / "backups" / "loomi-20261101T000000Z.db"
            unrelated = root / "backups" / "manual-copy.db"
            old.write_bytes(b"old")
            unrelated.write_bytes(b"keep")
            expired = (now - timedelta(days=15)).timestamp()
            os.utime(old, (expired, expired))
            os.utime(unrelated, (expired, expired))
            with closing(sqlite3.connect(root / "data" / "loomi.db")) as source:
                source.execute("PRAGMA journal_mode=WAL")
                source.execute("PRAGMA wal_autocheckpoint=0")
                source.execute("CREATE TABLE records(value TEXT)")
                source.execute("INSERT INTO records VALUES('committed')")
                source.commit()
                result = backup(root, now)
                with closing(sqlite3.connect(result.as_uri() + "?mode=ro", uri=True)) as restored:
                    self.assertEqual(restored.execute("SELECT value FROM records").fetchall(), [("committed",)])
                    self.assertEqual(restored.execute("PRAGMA journal_mode").fetchone(), ("delete",))
            self.assertFalse(old.exists())
            self.assertTrue(unrelated.exists())
            self.assertEqual(result.stat().st_mode & 0o777, 0o600)
            self.assertEqual(list((root / "backups").glob(".loomi-*")), [])

    def test_updates_are_recoverable_and_missing_artifacts_abort(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            updates = root / "data" / "updates"
            updates.mkdir(parents=True)
            digest = hashlib.sha256(b"published").hexdigest()
            (updates / digest).write_bytes(b"published")
            (updates / ".upload-stage").write_bytes(b"private")
            with closing(sqlite3.connect(root / "data" / "loomi.db")) as source:
                source.execute("CREATE TABLE update_releases(sha256 TEXT, cleaned INTEGER)")
                source.executemany("INSERT INTO update_releases VALUES (?,?)", [(digest, 0), ("c" * 64, 1)])
                source.commit()
            now = datetime(2026, 12, 16, 12, 0, tzinfo=timezone.utc)
            result = backup(root, now)
            artifacts = result.with_suffix(".updates")
            self.assertEqual(list(artifacts.iterdir()), [artifacts / digest])
            self.assertEqual((artifacts / digest).read_bytes(), b"published")
            (updates / digest).unlink()
            with self.assertRaises(FileNotFoundError):
                backup(root, now + timedelta(minutes=1))
            self.assertEqual(set((root / "backups").iterdir()), {result, artifacts})
            expired = (now - timedelta(days=15)).timestamp()
            os.utime(result, (expired, expired))
            (updates / digest).write_bytes(b"published")
            backup(root, now + timedelta(minutes=2))
            self.assertFalse(artifacts.exists())

    def test_missing_database_does_not_create_empty_snapshot(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with self.assertRaises(FileNotFoundError):
                backup(root)
            self.assertFalse((root / "backups").exists())


if __name__ == "__main__":
    unittest.main()
