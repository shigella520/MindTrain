#!/bin/sh
# Create a timestamped PostgreSQL custom-format dump of a running MindTrain
# database container, verify it and optionally prune old dumps.
#
# POSIX sh only (no bash, no python) so it runs on a NAS. Needs `docker`
# (prefix with sudo if your NAS requires it).
#
# Environment:
#   MINDTRAIN_PG_CONTAINER  PostgreSQL container name
#                           (default: core-only-postgres-1; Dockge stack
#                           "mindtrain-dev" uses mindtrain-dev-postgres-1)
#   MINDTRAIN_BACKUP_DIR    Target directory (default: ./backup)
#   MINDTRAIN_BACKUP_KEEP   Keep only the newest N dumps; 0 or empty keeps all
#
# Usage:
#   MINDTRAIN_PG_CONTAINER=mindtrain-dev-postgres-1 \
#   MINDTRAIN_BACKUP_DIR=/volume1/backup/mindtrain \
#   MINDTRAIN_BACKUP_KEEP=14 sh deploy/scripts/backup.sh
#
# Dumps contain private learning data: never commit them (backup/ is ignored).

set -eu

container=${MINDTRAIN_PG_CONTAINER:-core-only-postgres-1}
backup_dir=${MINDTRAIN_BACKUP_DIR:-./backup}
keep=${MINDTRAIN_BACKUP_KEEP:-0}

fail() {
    echo "backup: $*" >&2
    exit 1
}

case "$keep" in
    ''|*[!0-9]*) fail "MINDTRAIN_BACKUP_KEEP must be a non-negative integer" ;;
esac

command -v docker >/dev/null 2>&1 || fail "docker not found in PATH"

running=$(docker inspect -f '{{.State.Running}}' "$container" 2>/dev/null) \
    || fail "container '$container' not found (set MINDTRAIN_PG_CONTAINER; see 'docker ps')"
[ "$running" = "true" ] || fail "container '$container' is not running"

umask 077
mkdir -p "$backup_dir"

timestamp=$(date -u +%Y%m%dT%H%M%SZ)
target="$backup_dir/mindtrain-$timestamp.dump"
partial="$target.partial"

[ ! -e "$target" ] || fail "$target already exists"

cleanup() {
    rm -f "$partial"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

echo "backup: dumping $container -> $target"
# POSTGRES_USER / POSTGRES_DB come from the container's own environment, so
# no credential is passed on this host's command line.
docker exec "$container" sh -c 'exec pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc' > "$partial" \
    || fail "pg_dump failed"

[ -s "$partial" ] || fail "pg_dump produced an empty file"

# Verify the archive is readable before declaring success.
docker exec -i "$container" pg_restore --list < "$partial" > /dev/null \
    || fail "pg_restore --list could not read the dump"

chmod 600 "$partial"
mv "$partial" "$target"
trap - EXIT

size=$(wc -c < "$target" | tr -d ' ')
echo "backup: ok ($size bytes) $target"

if [ "$keep" -gt 0 ]; then
    # Names are fixed-format UTC timestamps, so lexical order is chronological.
    for f in "$backup_dir"/mindtrain-[0-9]*T[0-9]*Z.dump; do
        [ -f "$f" ] && printf '%s\n' "$f"
    done | sort -r | tail -n +"$((keep + 1))" | while IFS= read -r old; do
        echo "backup: pruning $old"
        rm -f "$old"
    done
fi
