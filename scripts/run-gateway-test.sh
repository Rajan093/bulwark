#!/usr/bin/env bash
# Gateway cost and rate-limit isolation. Usage: run-gateway-test.sh [duration=30s]
# Runs the same load straight at the Order service (baseline) and through the gateway, and prints both.
set -euo pipefail
cd "$(dirname "$0")/.."
NET=$(docker inspect "$(docker compose ps -q postgres)" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')   # the stack's network, whatever the project is called
DUR=${1:-30s}; OUT=load-tests/results/gateway.txt
run() { # mode
  docker run --rm --network "$NET" -v "$PWD/load-tests":/s -e MODE=$1 -e DURATION=$DUR \
    grafana/k6 run /s/gateway.js --summary-export=/s/results/gateway-$1.json > load-tests/results/gateway-$1.k6.log 2>&1 || true
}
echo ">> baseline: straight to the Order service ($DUR)"; run direct
sleep 5
echo ">> through the gateway ($DUR)"; run gateway
python3 - > "$OUT" <<'PY'
import json
def load(m): return json.load(open(f"load-tests/results/gateway-{m}.json"))["metrics"]
def c(m,k): return int(m.get(k,{}).get("count",0))
print("Gateway cost and rate-limit isolation (one laptop, everything on it)\n")
print("fair clients: 20 users x 5 req/s = 100 req/s, each well under the per-user limit (20/s, burst 40)")
print("abuser:       1 user at 100 req/s, far over it\n")
for mode,label in (("direct","straight to Order (no gateway, no limit)"),("gateway","through the gateway")):
    m=load(mode); d=m["http_req_duration{name:fair GET /orders}"]
    print(f"[{label}]")
    print(f"  fair clients latency ms: median {d['med']:.0f}  p95 {d['p(95)']:.0f}  p99 {d['p(99)']:.0f}  max {d['max']:.0f}")
    print(f"  fair clients: ok {c(m,'fair_ok')}  rate-limited {c(m,'fair_got_429')}  other {c(m,'fair_other')}")
    a=c(m,'abuser_ok'); b=c(m,'abuser_429'); o=c(m,'abuser_other')
    print(f"  abuser:       ok {a}  rate-limited {b}  other {o}   ({a/max(1,a+b+o)*100:.0f}% let through)\n")
PY
cat "$OUT"
