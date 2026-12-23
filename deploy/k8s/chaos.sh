#!/usr/bin/env bash
# The proof of ../chaos.sh on Kubernetes: deletes a worker's pod, the leader's, then two workers' at once. Kubernetes asks a
# process to stop and kills it a second later, so this is gentler than ../chaos.sh; replacements come with new addresses and,
# for workers, new names. Deploy first, with kind-up.sh. Needs kubectl, curl and jq.
set -Eeuo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
# shellcheck source=../chaos-lib.sh
source ../chaos-lib.sh

# Not the current context: this script deletes pods.
CONTEXT=${KUBE_CONTEXT:-kind-freshet}
NAMESPACE=${NAMESPACE:-freshet}
NODES='app.kubernetes.io/name in (coordinator, worker)'
PORTS=(28080 28081 28082)
FORWARDS=()

k() { kubectl --context "$CONTEXT" --namespace "$NAMESPACE" "$@"; }

# A forward ends with its pod, so it is started again and again.
forward() {
    local child
    trap 'kill "$child"; exit' TERM
    while true; do
        kubectl --context "$CONTEXT" --namespace "$NAMESPACE" port-forward "pod/$1" "$2:8080" & # not k: $! must be kubectl
        child=$!
        wait "$child" || true
        sleep 0.5
    done >/dev/null 2>&1
}

cleanup() {
    kill "${FORWARDS[@]}" 2>/dev/null || true
    k delete job,configmap --ignore-not-found "$NAME" >/dev/null 2>&1 || true
    rm -rf "$WORK"
}
trap cleanup EXIT

kill_nodes() { k delete pod --now "$@"; }
revive_nodes() {
    k rollout status statefulset/coordinator --timeout=180s
    k rollout status deployment/worker --timeout=180s
}
metrics() { k exec "$1" -- wget -qO- http://127.0.0.1:8080/metrics; }

reference() {
    local image
    image=$(k get statefulset coordinator -o 'jsonpath={.spec.template.spec.containers[0].image}')
    k create configmap "$NAME" --from-file=scenario.json="$1" >/dev/null
    k create -f - >/dev/null <<YAML
apiVersion: batch/v1
kind: Job
metadata:
  name: $NAME
spec:
  backoffLimit: 0
  template:
    spec:
      restartPolicy: Never
      automountServiceAccountToken: false
      securityContext: { runAsNonRoot: true, runAsUser: 10001, seccompProfile: { type: RuntimeDefault } }
      containers:
        - name: reference
          image: $image
          args: [reference, /scenario/scenario.json]
          resources: { requests: { cpu: "1", memory: 512Mi }, limits: { cpu: "2", memory: 512Mi } }
          securityContext: { allowPrivilegeEscalation: false, readOnlyRootFilesystem: true, capabilities: { drop: [ALL] } }
          volumeMounts: [{ name: scenario, mountPath: /scenario }, { name: tmp, mountPath: /tmp }]
      volumes: [{ name: scenario, configMap: { name: $NAME } }, { name: tmp, emptyDir: {} }]
YAML
    k wait --for=condition=complete --timeout="${RUN_TIMEOUT}s" "job/$NAME" >/dev/null
    k logs "job/$NAME"
}

fallen() {
    k get pods --selector "$NODES" -o json |
        jq -r '.items[] | select(.status.phase != "Running" or any(.status.containerStatuses[]?; .restartCount > 0)) | .metadata.name'
}

diagnose() {
    k get pods -o wide
    k get events --sort-by=.lastTimestamp | tail -n 40
    k logs --selector "$NODES" --prefix --timestamps --tail 80
}

for i in 0 1 2; do
    # Whatever listens there already is some other program, perhaps some other cluster.
    if (: <>"/dev/tcp/127.0.0.1/${PORTS[i]}") 2>/dev/null; then
        fail "port ${PORTS[i]} is in use"
    fi
    forward "coordinator-$i" "${PORTS[i]}" &
    FORWARDS+=($!)
done
prove
