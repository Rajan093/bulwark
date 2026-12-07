#!/usr/bin/env bash
# CI helper: run a command; if it fails, publish the failing lines, the container states and the end of the output as GitHub
# annotations (which are visible without downloading logs), then exit with the command's own status.
# Usage: scripts/ci-step.sh <label> <command...>
set -u
LABEL=$1; shift
LOG=$(mktemp)
"$@" 2>&1 | tee "$LOG"
RC=${PIPESTATUS[0]}
if [ "$RC" -ne 0 ]; then
  strip() { sed 's/\x1b\[[0-9;]*m//g'; }
  grep -E "FAIL|login failed|Traceback|Error|WRONG ACTION|crashed" "$LOG" | strip | head -15 | while IFS= read -r line; do echo "::error title=$LABEL::${line:0:300}"; done
  echo "::error title=$LABEL containers::$(docker compose ps -a --format '{{.Service}}={{.Status}}' 2>/dev/null | tr '\n' ' ' | cut -c1-600)"
  echo "::error title=$LABEL tail of output::$(tail -n 12 "$LOG" | strip | tr '\n' '|' | cut -c1-900)"
  for svc in $(docker compose ps -a --format '{{.Service}} {{.Status}}' 2>/dev/null | grep -E "Exited|Restarting" | cut -d' ' -f1 | head -3); do
    echo "::error title=$LABEL log of $svc::$(docker compose logs --tail 8 "$svc" 2>&1 | strip | tr '\n' '|' | cut -c1-700)"
  done
fi
exit "$RC"
