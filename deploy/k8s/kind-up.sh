#!/usr/bin/env bash
# Creates a kind cluster and deploys the image freshet:dev to it. Remove everything with: kind delete cluster --name freshet
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

IMAGE=freshet:dev
k() { kubectl --context kind-freshet --namespace freshet "$@"; }

secret=overlays/kind/.env
if [[ ! -s $secret ]]; then
    (umask 077 && printf 'password=%s\n' "$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')" >"$secret")
fi

grep -qx freshet <<<"$(kind get clusters 2>/dev/null)" || kind create cluster --config kind-cluster.yaml --wait 180s
kind load docker-image "$IMAGE" --name freshet
k apply -k overlays/kind
k rollout status statefulset/postgres --timeout=300s
k rollout status statefulset/coordinator --timeout=300s
k rollout status deployment/worker --timeout=300s
