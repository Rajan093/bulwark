#!/usr/bin/env bash
# One load-test run + invariant check. Usage: run-load-test.sh <atomic|optimistic> <orders_per_sec> <seconds> <healthy|flaky>
#   healthy = bank answers in ~50ms, 5% of cards declined
#   flaky   = same, plus 5% bank errors and 3% bank hangs (3s)
# Results are written to load-tests/results/<label>.txt
set -euo pipefail
cd "$(dirname "$0")/.."
NET=$(docker inspect "$(docker compose ps -q postgres)" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')   # the stack's network, whatever the project is called
STRATEGY=${1:-atomic}; RATE=${2:-30}; DURATION=${3:-30}; BANK=${4:-healthy}
LABEL="${STRATEGY}-${RATE}rps-${BANK}"
OUT="load-tests/results/$LABEL.txt"; JSON="load-tests/results/$LABEL.json"
PRODUCT=p-1; INITIAL=1000000

CUR=$(docker compose exec -T inventory-service printenv INVENTORY_STRATEGY 2>/dev/null | tr -d '\r' || true)
if [ "$CUR" != "$STRATEGY" ]; then
  echo ">> switching inventory strategy: ${CUR:-?} -> $STRATEGY"
  INVENTORY_STRATEGY=$STRATEGY docker compose up -d inventory-service >/dev/null 2>&1
  for _ in $(seq 1 40); do curl -sf localhost:8081/actuator/health >/dev/null && break; sleep 2; done
fi
if [ "$BANK" = healthy ]; then CH='{"latencyMs":50,"declineRate":0.05}'
else CH='{"latencyMs":50,"declineRate":0.05,"errorRate":0.05,"timeoutRate":0.03,"timeoutMs":3000}'; fi
curl -s -o /dev/null -X POST localhost:8082/admin/chaos -H 'Content-Type: application/json' -d "$CH"
curl -s -o /dev/null -X PUT localhost:8081/inventory/stock/$PRODUCT -H 'Content-Type: application/json' -d "{\"available\":$INITIAL}"
sleep 2   # let any previous run's stragglers finish before we timestamp

START=$(date +%s)
echo ">> $LABEL: $RATE orders/s for ${DURATION}s"
docker run --rm --network "$NET" -v "$PWD/load-tests":/s \
  -e RATE=$RATE -e DURATION=${DURATION}s -e PRODUCT=$PRODUCT \
  grafana/k6 run /s/place-orders.js --summary-export=/s/results/$LABEL.json > "$OUT.k6.log" 2>&1 || true

python3 - "$JSON" "$LABEL" "$RATE" > "$OUT" <<'PY'
import json,sys
m=json.load(open(sys.argv[1]))['metrics']; d=m['http_req_duration']
c=lambda k: int(m.get(k,{}).get('count',0))
print(f"run: {sys.argv[2]}  (offered {sys.argv[3]} orders/s)")
print(f"latency of POST /orders (full saga: reserve -> charge -> commit -> confirm), ms:")
print(f"  avg {d['avg']:.0f}   median {d['med']:.0f}   p90 {d['p(90)']:.0f}   p95 {d['p(95)']:.0f}   p99 {d['p(99)']:.0f}   max {d['max']:.0f}")
print(f"requests: {c('http_reqs')}   achieved {m['http_reqs']['rate']:.1f} req/s   dropped (load generator could not keep up): {c('dropped_iterations')}")
print(f"outcomes: confirmed {c('orders_confirmed')}   clean failures (declined) {c('orders_failed_clean')}   still settling {c('orders_in_progress')}   unexpected {c('unexpected_responses')}")
PY
cat "$OUT"
echo; ./scripts/verify-invariants.sh "$START" $PRODUCT $INITIAL 2>&1 | tee -a "$OUT"
