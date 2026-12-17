#!/bin/sh
# Host cron: 30 3 * * * /bin/sh /opt/loomi/backup.sh
set -eu
umask 077
root=${LOOMI_BACKUP_ROOT:-/opt/loomi}
db=$root/data/loomi.db
out=$root/backups
test -s "$db"
mkdir -p "$out"
stamp=$(date -u +%Y%m%dT%H%M%SZ)
final="$out/loomi-$stamp"
test ! -e "$final.db" && test ! -e "$final.updates" || exit 1
work=$(mktemp -d "$out/.loomi-XXXXXXXX")
trap 'rm -rf "$work"' EXIT
trap 'exit 1' INT TERM HUP
# The SQLite online backup API includes committed data still in the WAL.
partial="$work/snapshot.db"
sqlite3 -readonly -bail -cmd '.timeout 5000' "$db" ".backup '$partial'"
test "$(sqlite3 -readonly -bail "$partial" 'PRAGMA quick_check;')" = ok
# Copy files named by this snapshot before making the database visible.
if test "$(sqlite3 -readonly -bail "$partial" "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='update_releases';")" = 1; then
    mkdir "$work/updates"
    sqlite3 -readonly -bail "$partial" 'SELECT DISTINCT sha256 FROM update_releases WHERE cleaned=0;' >"$work/files"
    while IFS= read -r digest; do
        case "$digest" in *[!0123456789abcdef]*) exit 1;; esac
        test "${#digest}" = 64
        source="$root/data/updates/$digest"
        test -f "$source" && test ! -L "$source" || exit 1
        cp "$source" "$work/updates/$digest"
    done <"$work/files"
    mv -T "$work/updates" "$final.updates"
fi
mv "$partial" "$final.db"
# Delete only matching files from the paired snapshot directory.
find "$out" -maxdepth 1 -regextype posix-extended -type f -regex '.*/loomi-[0-9]{8}T[0-9]{6}Z\.db' -mmin +20159 -print >"$work/expired"
while IFS= read -r snapshot; do
    files=${snapshot%.db}.updates
    rm -f "$snapshot"
    if test -d "$files" && test ! -L "$files"; then
        find "$files" -maxdepth 1 -regextype posix-extended -type f -regex '.*/[a-f0-9]{64}' -delete
        find "$files" -maxdepth 0 -empty -delete
    fi
done <"$work/expired"
