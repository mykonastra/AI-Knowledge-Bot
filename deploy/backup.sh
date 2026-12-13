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

chroma=$(compose ps --all -q chroma)
if [[ -z $chroma || $chroma == *$'\n'* ]]; then
    printf 'Expected one existing Chroma container in this Compose project.\n' >&2
    exit 1
fi
chroma_image=$(docker inspect --format '{{.Image}}' "$chroma")

umask 077
temporary=$(mktemp "$directory/.kb-backup.XXXXXX")
snapshot=
running=()
resume_services() {
    if (( ${#running[@]} )); then
        if ! compose start "${running[@]}" >&2; then
            printf 'Could not restart the previously running services.\n' >&2
            return 1
        fi
        running=()
    fi
}

cleanup() {
    local result=$?
    trap - EXIT
    if ! rm -f -- "$temporary"; then
        result=1
    fi
    if [[ -n $snapshot && $(docker inspect --format '{{.State.Running}}' "$snapshot") == true ]]; then
        if ! docker stop "$snapshot" >/dev/null; then
            result=1
        fi
    fi
    if ! resume_services; then
        result=1
    fi
    if [[ -n $snapshot ]] && ! docker rm "$snapshot" >/dev/null; then
        result=1
    fi
    exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Pin the container's actual mounts, including an external volume selected during recovery.
# A fixed name prevents overlapping backups of the same Chroma container.
snapshot=$(MSYS_NO_PATHCONV=1 docker create --name "kb-backup-${chroma:0:24}" --network none \
    --volumes-from "$chroma:ro" --entrypoint tar "$chroma_image" -C /data -czf - .)
for service in app chroma; do
    if [[ -n $(compose ps --status running -q "$service") ]]; then
        running+=("$service")
    fi
done
if (( ${#running[@]} )); then
    compose stop "${running[@]}" >&2
fi
if ! docker start --attach "$snapshot" > "$temporary" ||
    [[ $(docker inspect --format '{{.State.ExitCode}}' "$snapshot") != 0 ]]
then
    printf 'Chroma archive creation failed.\n' >&2
    exit 1
fi
# The snapshot is complete. Verify its compressed bytes with the original services running.
resume_services
gzip -t -- "$temporary"
if ! tar --force-local -tzf "$temporary" | grep -Fx './chroma.sqlite3' >/dev/null; then
    printf 'Chroma archive did not contain its database.\n' >&2
    exit 1
fi
ln -T -- "$temporary" "$archive"
printf 'Saved Chroma backup to %s\n' "$archive"
