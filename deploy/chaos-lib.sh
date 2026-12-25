# shellcheck shell=bash
# The proof itself, shared by chaos.sh and k8s/chaos.sh: kill machines under running simulations, then demand the exact
# answer that one uninterrupted thread computes. The script that sources this says how to reach and kill things:
#
#   PORTS                   local ports of the coordinators' HTTP interfaces
#   kill_nodes NAME...      kills, and returns once they are dead
#   revive_nodes NAME...    brings them back, or waits for their replacements
#   reference FILE          runs `freshet reference FILE`
#   metrics NAME            prints a worker's metrics
#   fallen                  prints nodes that are down or have restarted, except through kill_nodes
#   diagnose                prints the state of the nodes and their logs

WORKERS=${WORKERS:-4}
REACHES=${REACHES:-20000}
STEPS=${STEPS:-6000}
# The cluster computes the same scenario this many times over, side by side, so that the kills find it busy. A fast machine
# gets more of them on the way. One reference run serves them all.
RUNS=${RUNS:-8}
RUN_TIMEOUT=${RUN_TIMEOUT:-1800}
# Seconds a killed node stays away.
AWAY=${AWAY:-5}

WORK=$(mktemp -d)
NAME=chaos-$(date +%s)-$$
STARTED=0
RESUMED=0
VICTIMS=()

say() { printf '%s  %s\n' "$(date +%T)" "$*"; }

fail() {
    trap - ERR
    printf '\nFAILED: %s\n' "$*" >&2
    {
        printf '\n--- cluster\n'; api GET /api/cluster || true
        printf '\n--- runs\n'; api GET /api/runs || true
        printf '\n'; diagnose || true
    } >&2
    exit 1
}

# until_true SECONDS WHAT COMMAND...
until_true() {
    local limit=$1 what=$2 end
    end=$((SECONDS + limit))
    shift 2
    until "$@"; do
        ((SECONDS < end)) || fail "waited $limit s for $what"
        sleep 0.3
    done
}

# api METHOD PATH [FILE]: prints the first good answer. Any coordinator will do, and one of them may be dead.
api() {
    local port status body=()
    [[ -z ${3-} ]] || body=(-H 'Content-Type: application/json' --data-binary "@$3")
    for port in "${PORTS[@]}"; do
        status=$(curl -sS --max-time 15 -X "$1" "${body[@]}" -o "$WORK/answer" -w '%{http_code}' "http://127.0.0.1:$port$2") || continue
        if [[ $status == 2?? ]]; then
            cat "$WORK/answer"
            return
        fi
        printf '%s %s: %s %s\n' "$1" "$2" "$status" "$(cat "$WORK/answer")" >&2
    done
    return 1
}

# Asks until some coordinator answers: there is no leader for a moment after each election.
ask() {
    local end=$((SECONDS + 60))
    until api "$@" 2>"$WORK/error"; do
        ((SECONDS < end)) || { cat "$WORK/error" >&2; return 1; }
        sleep 0.3
    done
}

cluster() { ask GET /api/cluster >"$WORK/cluster" || fail "no coordinator answers"; }

# "$WORK/runs" lists the runs, "$WORK/parts" every partition of every run.
look() {
    local i
    : >"$WORK/answers"
    for ((i = 1; i <= STARTED; i++)); do
        ask GET "/api/runs/$NAME-$i" >>"$WORK/answers" || fail "no coordinator answers"
    done
    jq -s . "$WORK/answers" >"$WORK/runs"
    jq '[.[] | .id as $run | .parts | to_entries[] | .value + {key: "\($run)/\(.key)"}]' "$WORK/runs" >"$WORK/parts"
}

percent() { jq -r '[.[].progress] | add / length * 100 | floor' "$WORK/runs"; }

ready() {
    api GET /api/cluster >"$WORK/cluster" 2>/dev/null &&
        jq -e --argjson n "$WORKERS" '.leader and (.workers | length) == $n' "$WORK/cluster" >/dev/null
}

# begin COUNT: starts that many more runs.
begin() {
    local id last=$((STARTED + $1))
    while ((STARTED < last)); do
        id=$NAME-$((STARTED + 1))
        jq --arg id "$id" '. + {id: $id}' "$WORK/scenario.json" >"$WORK/request.json"
        ask POST /api/runs "$WORK/request.json" >/dev/null || fail "$id was not accepted"
        STARTED=$((STARTED + 1))
    done
    say "started $1 runs of it, $NAME-$((last - $1 + 1)) to $NAME-$last"
}

# A fast machine would be done with everything before the next strike.
refill() {
    look
    (($(percent) < 50)) || begin "$(((RUNS + 1) / 2))"
}

must_be_running() {
    look
    jq -e 'any(.state == "RUNNING")' "$WORK/runs" >/dev/null ||
        fail "no run is going on $1, so killing machines proved nothing. Raise RUNS (now $RUNS) or STEPS (now $STEPS)"
}

# Workers by the number of unfinished partitions they hold that already have a checkpoint, most first.
busiest() {
    jq -r '[.[] | select(.worker and (.done | not) and .savedSteps > 0)] | group_by(.worker)
           | sort_by(-length, .[0].worker)[] | .[0].worker' "$WORK/parts"
}

# Victims are chosen from the same look that shows that work goes on, because a slow worker may lose its partitions at any time.
choose() {
    must_be_running "before the kill"
    mapfile -t VICTIMS < <(busiest | head -n "$1")
    ((${#VICTIMS[@]} == $1))
}

# "$WORK/held": the unfinished partitions of the workers about to die.
hold() {
    jq --args '[.[] | select((.done | not) and (.worker as $w | $ARGS.positional | index($w)))]' "$@" <"$WORK/parts" >"$WORK/held"
}

# Each of those has a new owner: its epoch rose. One may instead have finished just before its worker died.
taken_over() {
    look
    jq -e --slurpfile held "$WORK/held" '
        INDEX(.key) as $now | $held[0] | map({moved: ($now[.key].epoch > .epoch), done: $now[.key].done})
        | any(.moved) and all(.moved or .done)' "$WORK/parts" >/dev/null
}

# Partitions this worker resumed from a checkpoint since it started.
resumed() { metrics "$1" | awk '/^freshet_partitions_resumed_total/ { n += $NF } END { print n + 0 }'; }

strike_workers() {
    local count=$1 name
    local -A before=()
    cluster
    while read -r name; do before[$name]=$(resumed "$name"); done < <(jq -r '.workers[].id' "$WORK/cluster")
    until_true 120 "$count workers with checkpointed work" choose "$count"
    hold "${VICTIMS[@]}"
    say "at $(percent)%: killing ${VICTIMS[*]}, holding $(jq length "$WORK/held") unfinished partitions"
    kill_nodes "${VICTIMS[@]}"
    until_true 60 "the partitions of ${VICTIMS[*]} to be taken over" taken_over
    must_be_running "after the kill"
    say "at $(percent)%: all of them have new owners"
    sleep "$AWAY"
    for name in "${VICTIMS[@]}"; do unset "before[$name]"; done
    for name in "${!before[@]}"; do RESUMED=$((RESUMED + $(resumed "$name") - before[$name])); done
    revive_nodes "${VICTIMS[@]}"
    until_true 90 "$WORKERS live workers" ready
}

new_leader() {
    api GET /api/cluster >"$WORK/cluster" 2>/dev/null &&
        jq -e --argjson term "$1" '.leader and .term > $term' "$WORK/cluster" >/dev/null
}

strike_leader() {
    local leader term
    cluster
    leader=$(jq -r .leader "$WORK/cluster")
    term=$(jq .term "$WORK/cluster")
    must_be_running "before the kill"
    say "at $(percent)%: killing $leader, leader in term $term"
    kill_nodes "$leader"
    until_true 60 "a new leader" new_leader "$term"
    must_be_running "after the kill"
    say "at $(percent)%: $(jq -r '"\(.leader) leads in term \(.term)"' "$WORK/cluster")"
    sleep "$AWAY"
    revive_nodes "$leader"
    until_true 90 "$WORKERS live workers" ready
}

all_over() { look; jq -e 'all(.state != "RUNNING")' "$WORK/runs" >/dev/null; }

prove() {
    trap 'fail "line $LINENO: $BASH_COMMAND"' ERR
    local expected actual started down
    until_true 180 "a leader and $WORKERS workers" ready

    jq -n --argjson reaches "$REACHES" --argjson steps "$STEPS" \
        '{seed: 7, reaches: $reaches, steps: $steps, dtSeconds: 300, gaugeEvery: 500, partitions: 12, checkpointEvery: 200}' >"$WORK/scenario.json"
    say "computing $REACHES reaches x $STEPS steps on one thread"
    started=$SECONDS
    expected=$(reference "$WORK/scenario.json")
    [[ $expected =~ ^[0-9a-f]{16}$ ]] || fail "the reference run printed \"$expected\" instead of a fingerprint"
    say "expected fingerprint $expected, after $((SECONDS - started)) s"

    started=$SECONDS
    begin "$RUNS"
    strike_workers 1
    refill
    strike_leader
    refill
    strike_workers 2
    # The strikes count only because there was work going on before and after each. What follows is the answer.
    until_true "$RUN_TIMEOUT" "the runs to finish" all_over
    say "finished in $((SECONDS - started)) s, $(jq 'map(.epoch - 1) | add' "$WORK/parts") changes of owner, $RESUMED takeovers continued from a checkpoint"

    actual=$(jq -r '[.[] | if .state == "COMPLETE" then .fingerprint else .state end] | unique | join(" ")' "$WORK/runs")
    [[ $actual == "$expected" ]] || fail "the runs ended with $actual, expected $expected"
    ((RESUMED > 0)) || fail "no partition resumed from a checkpoint, so recovery was not tested"
    down=$(fallen)
    [[ -z $down ]] || fail "nodes fell without being killed: $down"
    printf '\nPASSED: 3 workers and a leader died, and all %s runs have the fingerprint %s, as on one thread\n' "$STARTED" "$actual"
}
