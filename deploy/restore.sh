#!/usr/bin/env bash
set -euo pipefail

if (( $# != 1 )); then
    printf 'Usage: bash deploy/restore.sh FILE.tar.gz\n' >&2
    exit 2
fi
if [[ ! -f $1 || ! -r $1 ]]; then
    printf 'Backup archive must be a readable regular file.\n' >&2
    exit 1
fi

docker_cli() {
    MSYS_NO_PATHCONV=1 docker "$@"
}

root=$(cd -- "$(dirname -- "$0")/.." && pwd)
image=$(cd -- "$root" && docker_cli compose -f compose.yml config --images chroma)
if [[ -z $image || $image == *$'\n'* ]]; then
    printf 'Expected one Chroma image in compose.yml.\n' >&2
    exit 1
fi

umask 077
staged=$(mktemp)
volume=
extractor=
probe=
ready=0

cleanup() {
    local result=$?
    trap - EXIT
    if [[ -n $extractor ]] && ! docker_cli rm -f "$extractor" >/dev/null; then
        result=1
    fi
    if [[ -n $probe ]] && ! docker_cli rm -f "$probe" >/dev/null; then
        result=1
    fi
    if (( !ready )) && [[ -n $volume ]] && ! docker_cli volume rm "$volume" >/dev/null; then
        printf 'Could not remove the incomplete recovery volume %s.\n' "$volume" >&2
        result=1
    fi
    if [[ -n $staged ]] && ! rm -f -- "$staged"; then
        result=1
    fi
    exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Check and extract the same private copy of the archive.
cat -- "$1" > "$staged"
if ! gzip -t -- "$staged"; then
    printf 'Backup archive failed its gzip integrity check.\n' >&2
    exit 1
fi
if ! LC_ALL=C tar --force-local --absolute-names --numeric-owner --quoting-style=escape -tzvf "$staged" |
    LC_ALL=C awk '
        {
            type = substr($1, 1, 1)
            path = $6
            if (NF != 6 || (type != "-" && type != "d") ||
                path !~ /^\.\/([[:alnum:]_.-]+\/)*[[:alnum:]_.-]*$/ || path ~ /\/\.\.?(\/|$)/) {
                rejected = 1
                exit
            }
            sub(/\/$/, "", path)
            if (seen[path]++) {
                rejected = 1
                exit
            }
            if (path == "./chroma.sqlite3" && type == "-" && $3 > 0) {
                database = 1
            }
        }
        END { if (!database || rejected) exit 1 }
    '
then
    printf 'Expected a Chroma backup with a database and regular files and directories.\n' >&2
    exit 1
fi

volume=$(docker_cli volume create --label io.knowledgebot.restore=true)
extractor=$(docker_cli create --interactive --network none --volume "$volume:/data" --entrypoint bash "$image" -ec '
    tar -xzf - -C /data --no-same-owner --no-same-permissions
    [[ $(head -c 15 /data/chroma.sqlite3) == "SQLite format 3" ]]
')
if ! docker_cli start --attach --interactive "$extractor" < "$staged" >&2 ||
    [[ $(docker_cli inspect --format '{{.State.ExitCode}}' "$extractor") != 0 ]]
then
    printf 'Could not extract a valid SQLite database into the recovery volume.\n' >&2
    exit 1
fi
docker_cli rm "$extractor" >/dev/null
extractor=

probe=$(docker_cli create --network none --volume "$volume:/data" \
    -e CHROMA_PERSIST_PATH=/data -e ANONYMIZED_TELEMETRY=false \
    -e RAYON_NUM_THREADS=2 -e TOKIO_WORKER_THREADS=2 "$image")
docker_cli start "$probe" >/dev/null

catalog_ready() {
    docker_cli exec "$probe" timeout 3 bash -ec '
        exec 3<>/dev/tcp/127.0.0.1/8000
        printf "GET /api/v2/tenants/default_tenant/databases/default_database/collections HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n" >&3
        IFS= read -r status <&3
        [[ "$status" == "HTTP/1.1 200 "* ]]
    ' >/dev/null 2>&1
}

deadline=$((SECONDS + 60))
until catalog_ready; do
    if (( SECONDS >= deadline )) || [[ $(docker_cli inspect --format '{{.State.Running}}' "$probe") != true ]]; then
        printf 'Chroma failed to read the restored collection catalog.\n' >&2
        docker_cli logs --tail 20 "$probe" >&2
        exit 1
    fi
    sleep 1
done

docker_cli stop "$probe" >/dev/null
docker_cli rm "$probe" >/dev/null
probe=
rm -f -- "$staged"
staged=
ready=1
printf 'Verified the Chroma collection catalog in the restored volume.\n' >&2
printf '%s\n' "$volume"
