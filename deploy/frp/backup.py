#!/usr/bin/env python3
"""Create a consistent SQLite snapshot without requiring the sqlite3 CLI."""

import argparse
from contextlib import closing
from datetime import datetime, timedelta, timezone
import logging
import os
from pathlib import Path
import re
import shutil
import sqlite3
import tempfile

BACKUP_NAME = re.compile(r"loomi-\d{8}T\d{6}Z\.db")


def copy_updates(db: sqlite3.Connection, root: Path, target: Path) -> None:
    """Copy only referenced content, excluding staged uploads and cleaned records."""
    if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='update_releases'").fetchone():
        return
    with tempfile.TemporaryDirectory(prefix=".loomi-updates-", dir=target.parent) as temp:
        staging = Path(temp)
        for (digest,) in db.execute("SELECT DISTINCT sha256 FROM update_releases WHERE cleaned=0"):
            if not re.fullmatch(r"[0-9a-f]{64}", digest):
                raise sqlite3.DatabaseError("invalid update filename")
            source = root / "data" / "updates" / digest
            if source.is_symlink() or not source.is_file():
                raise FileNotFoundError("missing update artifact")
            shutil.copyfile(source, staging / digest)
            (staging / digest).chmod(0o600)
        staging.rename(target)


def backup(root: Path, now: datetime | None = None) -> Path:
    """Include committed WAL data and retain matching snapshots for 14 days."""
    now = now or datetime.now(timezone.utc)
    database = root / "data" / "loomi.db"
    if not database.is_file() or database.stat().st_size == 0:
        raise FileNotFoundError("database is missing or empty")
    directory = root / "backups"
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    final = directory / ("loomi-" + now.strftime("%Y%m%dT%H%M%SZ") + ".db")
    artifacts = final.with_suffix(".updates")
    if final.exists() or artifacts.exists():
        raise FileExistsError("snapshot already exists for this second")
    descriptor, filename = tempfile.mkstemp(prefix=".loomi-", suffix=".db", dir=directory)
    os.close(descriptor)
    partial = Path(filename)
    try:
        with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True, timeout=5)) as source:
            source.execute("PRAGMA query_only=ON")
            with closing(sqlite3.connect(partial, timeout=5)) as destination:
                source.backup(destination)
                # Each snapshot is standalone and does not depend on WAL sidecars.
                destination.execute("PRAGMA journal_mode=DELETE")
                if destination.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
                    raise sqlite3.DatabaseError("snapshot integrity check failed")
                copy_updates(destination, root, artifacts)
        partial.replace(final)
    finally:
        partial.unlink(missing_ok=True)
        if not final.exists() and artifacts.is_dir():
            shutil.rmtree(artifacts)
    cutoff = (now - timedelta(days=14)).timestamp()
    for entry in directory.iterdir():
        if entry.is_file() and BACKUP_NAME.fullmatch(entry.name) and entry.stat().st_mtime < cutoff:
            entry.unlink()
            expired = entry.with_suffix(".updates")
            if expired.is_dir() and not expired.is_symlink():
                for file in expired.iterdir():
                    if file.is_file() and re.fullmatch(r"[0-9a-f]{64}", file.name):
                        file.unlink()
                if not any(expired.iterdir()):
                    expired.rmdir()
    return final


def main() -> None:
    """Run from cron; report only a fixed outcome and the snapshot filename."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent)
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    os.umask(0o077)
    try:
        result = backup(args.root)
    except (OSError, sqlite3.Error):
        logging.error("backup failed")
        raise SystemExit(1) from None
    logging.info("backup created: %s", result.name)


if __name__ == "__main__":
    main()
