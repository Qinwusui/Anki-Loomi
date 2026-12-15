#!/bin/sh
# Host cron: 30 3 * * * /bin/sh /opt/loomi/backup.sh
set -eu
umask 077
db=/opt/loomi/data/loomi.db
out=/opt/loomi/backups
test -s "$db"
mkdir -p "$out"
stamp=$(date -u +%Y%m%dT%H%M%SZ)
partial=$(mktemp "$out/.loomi-XXXXXXXX")
trap 'rm -f "$partial"' EXIT
trap 'exit 1' INT TERM HUP
# The SQLite online backup API includes committed data still in the WAL.
sqlite3 -readonly -bail -cmd '.timeout 5000' "$db" ".backup '$partial'"
test "$(sqlite3 -readonly -bail "$partial" 'PRAGMA quick_check;')" = ok
mv "$partial" "$out/loomi-$stamp.db"
find "$out" -maxdepth 1 -type f -name 'loomi-????????T??????Z.db' -mmin +20159 -delete
