#!/usr/bin/env bash
# Fault-injection correctness suite. Usage: chaos-suite.sh [rounds=20] [seed=1]
#
# Each round: fire a short burst of real orders at the Order service while a fault is injected
# (a service is SIGKILLed mid-saga and restarted, or the mock bank misbehaves), wait for the
# system to settle by itself (recovery job), then check the safety invariants from the databases.
# The invariants are checked CUMULATIVELY over everything since the suite started, so a leak in
# any round shows up and stays visible.
#
# Invariants (the claims we want to be able to make):
#   1. no order is charged twice
#   2. an order is CONFIRMED  <=>  its payment is kept (exact id-by-id match, both directions)
#      i.e. nobody is charged for a failed order, nobody gets goods without paying
#   3. no order is left in PENDING / COMPENSATION_PENDING after the system settles
#   4. stock never negative
#   5. stock exact: available + units still on hold == initial - units sold
#
# The seed makes the SEQUENCE OF FAULTS reproducible (timings inside a round still vary).
# Results: load-tests/results/chaos-suite-seed<seed>-<rounds>r.csv  (+ .log)
# Not exercised: the gateway (load goes to the Order service directly), Kafka/Postgres/Redis crashes.
set -uo pipefail
cd "$(dirname "$0")/.."
ROUNDS=${1:-20}; SEED=${2:-1}; RANDOM=$SEED
RATE=${RATE:-30}; BURST=${BURST:-10}          # orders/s offered, seconds per burst
SETTLE_TIMEOUT=${SETTLE_TIMEOUT:-240}
NET=$(docker inspect "$(docker compose ps -q postgres)" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')   # the stack's network, whatever the project is called
PRODUCT=p-1; INITIAL=1000000
OUT="load-tests/results/chaos-suite-seed${SEED}-${ROUNDS}r"
export LC_ALL=C

FAULTS=(control kill-payment kill-inventory kill-order bank-flaky kill-payment-then-order)

q()    { docker compose exec -T postgres psql -U platform -d "$1" -tA -c "$2" | tr -d '[:space:]'; }
ids()  { docker compose exec -T postgres psql -U platform -d "$1" -tA -c "$2" | tr -d '\r' | sort; }
bank() { curl -s -o /dev/null -X POST localhost:8082/admin/chaos -H 'Content-Type: application/json' -d "$1"; }
log()  { printf '%s\n' "$*" | tee -a "$OUT.log"; }

up_inventory() { curl -sf localhost:8081/actuator/health >/dev/null 2>&1; }
up_payment()   { curl -sf localhost:8082/actuator/health >/dev/null 2>&1; }
up_order()     { docker compose exec -T order-service bash -c \
  'exec 3<>/dev/tcp/localhost/8080; printf "GET /actuator/health HTTP/1.0\r\n\r\n" >&3; cat <&3' 2>/dev/null | grep -q '"UP"'; }
wait_all_up() {
  for _ in $(seq 1 90); do up_inventory && up_payment && up_order && return 0; sleep 2; done
  return 1
}
restore() {
  docker compose start payment-service inventory-service order-service >/dev/null 2>&1
  wait_all_up; bank '{"latencyMs":50,"declineRate":0.05}'
}
trap restore EXIT

inject() {
  case "$1" in
    control) ;;
    kill-payment)
      sleep $((3 + RANDOM % 4)); docker compose kill payment-service >/dev/null 2>&1
      sleep $((2 + RANDOM % 6)); docker compose start payment-service >/dev/null 2>&1 ;;
    kill-inventory)
      sleep $((3 + RANDOM % 4)); docker compose kill inventory-service >/dev/null 2>&1
      sleep $((2 + RANDOM % 6)); docker compose start inventory-service >/dev/null 2>&1 ;;
    kill-order)    # the orchestrator itself dies mid-saga
      sleep $((3 + RANDOM % 4)); docker compose kill order-service >/dev/null 2>&1
      sleep $((2 + RANDOM % 4)); docker compose start order-service >/dev/null 2>&1 ;;
    bank-flaky)    # handled before the burst starts (see below)
      sleep $BURST ;;
    kill-payment-then-order)   # two failures overlapping: money may have moved, then the coordinator dies
      sleep $((3 + RANDOM % 3)); docker compose kill payment-service >/dev/null 2>&1
      sleep $((1 + RANDOM % 3)); docker compose kill order-service >/dev/null 2>&1
      sleep $((2 + RANDOM % 4)); docker compose start payment-service order-service >/dev/null 2>&1 ;;
  esac
}

# Returns 0 if all invariants hold since $SUITE_START; prints one line per failed invariant.
check() {
  local bad=0 t=$SUITE_START
  local stuck rows distinct confirmed_units stock held expected
  stuck=$(q orders "select count(*) from orders where created_at >= to_timestamp($t) and status in ('PENDING','COMPENSATION_PENDING')")
  [ "$stuck" = 0 ] || { echo "  FAIL $stuck orders unresolved"; bad=1; }

  rows=$(q payments "select count(*) from payment where created_at >= to_timestamp($t)")
  distinct=$(q payments "select count(distinct order_id) from payment where created_at >= to_timestamp($t)")
  [ "$rows" = "$distinct" ] || { echo "  FAIL double charge: $rows payments for $distinct orders"; bad=1; }

  ids orders "select id from orders where created_at >= to_timestamp($t) and status='CONFIRMED'" > "$OUT.confirmed"
  ids payments "select order_id from payment where created_at >= to_timestamp($t) and refunded_amount = 0" > "$OUT.kept"
  local charged_not_confirmed confirmed_not_charged
  charged_not_confirmed=$(comm -13 "$OUT.confirmed" "$OUT.kept" | grep -c .)
  confirmed_not_charged=$(comm -23 "$OUT.confirmed" "$OUT.kept" | grep -c .)
  [ "$charged_not_confirmed" = 0 ] || { echo "  FAIL $charged_not_confirmed customers charged and kept for an order that is NOT confirmed"; bad=1; }
  [ "$confirmed_not_charged" = 0 ] || { echo "  FAIL $confirmed_not_charged CONFIRMED orders with no kept payment"; bad=1; }

  confirmed_units=$(q orders "select coalesce(sum(i.quantity),0) from order_item i join orders o on o.id=i.order_id where o.created_at >= to_timestamp($t) and o.status='CONFIRMED' and i.product_id='$PRODUCT'")
  stock=$(q inventory "select available from stock where product_id='$PRODUCT'")
  held=$(q inventory "select coalesce(sum(quantity),0) from reservation where product_id='$PRODUCT' and status='RESERVED'")
  expected=$((INITIAL - confirmed_units))
  [ "$stock" -ge 0 ] || { echo "  FAIL negative stock $stock"; bad=1; }
  [ $((stock + held)) = "$expected" ] || { echo "  FAIL stock drift: $stock available + $held held != $INITIAL - $confirmed_units sold"; bad=1; }
  return $bad
}

# ---- preconditions -------------------------------------------------------------------------
mkdir -p load-tests/results; : > "$OUT.log"
wait_all_up || { log "stack is not up; run docker compose up -d first"; exit 2; }
INV=$(docker compose exec -T inventory-service printenv INVENTORY_STRATEGY | tr -d '\r')
log "suite: $ROUNDS rounds, seed $SEED, $RATE orders/s x ${BURST}s per round, inventory strategy $INV"
# Holds left by earlier runs would return stock after we reset it and look like drift; wait them out.
for _ in $(seq 1 80); do
  H=$(q inventory "select count(*) from reservation where product_id='$PRODUCT' and status='RESERVED'")
  [ "$H" = 0 ] && break; log "waiting for $H old stock holds to expire..."; sleep 5
done
[ "$H" = 0 ] || { log "old holds never cleared; aborting"; exit 2; }
curl -s -o /dev/null -X PUT localhost:8081/inventory/stock/$PRODUCT -H 'Content-Type: application/json' -d "{\"available\":$INITIAL}"
SUITE_START=$(date +%s)
echo "round,fault,orders,confirmed,failed,seconds,result" > "$OUT.csv"
FAILED_ROUNDS=0

# ---- rounds ---------------------------------------------------------------------------------
for r in $(seq 1 "$ROUNDS"); do
  FAULT=${FAULTS[$((RANDOM % ${#FAULTS[@]}))]}
  T0=$(date +%s)
  if [ "$FAULT" = bank-flaky ]; then bank '{"latencyMs":50,"declineRate":0.05,"errorRate":0.2,"timeoutRate":0.1,"timeoutMs":3000}'
  else bank '{"latencyMs":50,"declineRate":0.05}'; fi

  docker run --rm --network "$NET" -v "$PWD/load-tests":/s:ro -e RATE=$RATE -e DURATION=${BURST}s -e USERS=10 -e PRODUCT=$PRODUCT \
    grafana/k6 run --quiet /s/place-orders.js > "$OUT.k6.log" 2>&1 &
  K6=$!
  sleep 2     # let k6 sign its users up so the burst is already flowing when the fault hits
  inject "$FAULT"
  wait $K6

  wait_all_up || log "round $r: a service did not come back within 3 minutes"
  bank '{"latencyMs":50,"declineRate":0.05}'
  # settle: the recovery job (15s sweep, orphans after 60s) must finish everything by itself
  for _ in $(seq 1 $((SETTLE_TIMEOUT / 3))); do
    S=$(q orders "select count(*) from orders where created_at >= to_timestamp($SUITE_START) and status in ('PENDING','COMPENSATION_PENDING')")
    [ "$S" = 0 ] && break; sleep 3
  done

  N=$(q orders "select count(*) from orders where created_at >= to_timestamp($T0)")
  C=$(q orders "select count(*) from orders where created_at >= to_timestamp($T0) and status='CONFIRMED'")
  F=$(q orders "select count(*) from orders where created_at >= to_timestamp($T0) and status='FAILED'")
  MSG=$(check); RES=$?
  if [ $RES = 0 ]; then RESULT=PASS; else RESULT=FAIL; FAILED_ROUNDS=$((FAILED_ROUNDS + 1)); fi
  SECS=$(( $(date +%s) - T0 ))
  echo "$r,$FAULT,$N,$C,$F,$SECS,$RESULT" >> "$OUT.csv"
  log "round $r/$ROUNDS  $(printf '%-24s' "$FAULT") orders=$N confirmed=$C failed=$F  ${SECS}s  $RESULT"
  [ -n "$MSG" ] && log "$MSG"
done

# ---- summary --------------------------------------------------------------------------------
TOTAL=$(q orders "select count(*) from orders where created_at >= to_timestamp($SUITE_START)")
log ""; log "== summary =="
log "rounds: $ROUNDS   failed rounds: $FAILED_ROUNDS   total orders: $TOTAL"
awk -F, 'NR>1 {n[$2]++; o[$2]+=$3; if($7=="FAIL") f[$2]++} END {for(k in n) printf "  %-26s rounds %-4d orders %-6d failed rounds %d\n", k, n[k], o[k], f[k]+0}' "$OUT.csv" | sort | tee -a "$OUT.log"
[ "$FAILED_ROUNDS" = 0 ] && log "RESULT: all invariants held in every round" || log "RESULT: $FAILED_ROUNDS round(s) broke an invariant, see the log"
rm -f "$OUT.confirmed" "$OUT.kept"
[ "$FAILED_ROUNDS" = 0 ]
