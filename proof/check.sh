#!/usr/bin/env bash
# Checks the proof: builds it, looks for holes, prints the axioms it rests on, and replays it in Lean's kernel.
# Needs `lake` on the path (https://github.com/leanprover/elan installs it). Everything else is in `lean-toolchain`.
set -euo pipefail
cd "$(dirname "$0")"

lake build --wfail

# The axiom check below finds these too. This finds them by name, and in places no theorem depends on.
if grep -rnwE 'sorry|admit|native_decide|axiom|unsafe|partial|implemented_by|extern' Freshet Freshet.lean; then
    echo "The lines above must not be in a proof." >&2
    exit 1
fi

lake env lean Axioms.lean

lake env leanchecker Freshet
echo "The kernel accepts every declaration."
