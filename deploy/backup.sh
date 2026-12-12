#!/usr/bin/env bash
set -euo pipefail

if (( $# < 1 || $# > 2 )) || { (( $# == 2 )) && [[ $2 != --production ]]; }; then
    printf 'Usage: bash deploy/backup.sh FILE.tar.gz [--production]\n' >&2
    exit 2
fi

root=$(cd -- "$(dirname -- "$0")/.." && pwd)
directory=$(cd -- "$(dirname -- "$1")" && pwd)
archive="$directory/$(basename -- "$1")"
if [[ -e $archive || -L $archive ]]; then
    printf 'Backup path already exists: %s\n' "$archive" >&2
    exit 1
fi

compose_files=(-f compose.yml)
if [[ ${2:-} == --production ]]; then
    compose_files+=(-f compose.production.yml)
fi
compose() (
    cd -- "$root"
    MSYS_NO_PATHCONV=1 docker compose "${compose_files[@]}" "$@"
)

running=()
for service in app chroma; do
    container=$(compose ps --status running -q "$service")
    if [[ -n $container ]]; then
        running+=("$service")
    fi
done

umask 077
temporary=$(mktemp "$directory/.kb-backup.XXXXXX")
cleanup() {
    local result=$?
    trap - EXIT
    if ! rm -f -- "$temporary"; then
        result=1
    fi
    if (( ${#running[@]} )) && ! compose start "${running[@]}" >&2; then
        printf 'Could not restart the previously running services.\n' >&2
        result=1
    fi
    exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

if (( ${#running[@]} )); then
    compose stop "${running[@]}" >&2
fi
compose run --rm --no-deps -T --entrypoint tar chroma -C /data -czf - . > "$temporary"
tar -tzf "$temporary" | grep -Fx './chroma.sqlite3' >/dev/null
ln -- "$temporary" "$archive"
printf 'Saved Chroma backup to %s\n' "$archive"
