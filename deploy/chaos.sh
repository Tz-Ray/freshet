#!/usr/bin/env bash
# Kills a worker, the leader and then two workers under running simulations on the compose cluster, and checks that the
# answer is still exact. Start the cluster first; see README.md. Needs docker, curl and jq.
set -Eeuo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
# shellcheck source=chaos-lib.sh
source ./chaos-lib.sh
trap 'rm -rf "$WORK"' EXIT

IMAGE=${FRESHET_IMAGE:-freshet:dev}
NODES=(coordinator-{1..3} worker-{1..4})
PORTS=(8080 8081 8082)

kill_nodes() { docker compose kill --signal SIGKILL "$@"; }
revive_nodes() { docker compose start "$@"; }
reference() { docker run --rm --network none --read-only --volume "$1:/scenario.json:ro" "$IMAGE" reference /scenario.json; }
metrics() { docker compose exec -T "$1" wget -qO- http://127.0.0.1:8080/metrics; }

fallen() {
    local up node
    up=$(docker compose ps --status running --services)
    for node in "${NODES[@]}"; do
        grep -qx "$node" <<<"$up" || printf '%s ' "$node"
    done
}

diagnose() {
    docker compose ps --all
    docker compose logs --no-color --timestamps --tail 80 "${NODES[@]}" postgres
}

chmod 755 "$WORK" # the reference container reads the scenario as another user
prove
