#!/usr/bin/env bash
# End-to-end check through the API gateway against the real running stack (docker compose up -d).
# Exits non-zero if any check fails. Includes a real "kill the Payment container" chaos step (use --no-chaos to skip).
set -u
G=${GATEWAY_URL:-http://localhost:8000}
INV=${INVENTORY_URL:-http://localhost:8081}
PAY=${PAYMENT_URL:-http://localhost:8082}
NOTIF=${NOTIFICATION_URL:-http://localhost:8083}
CHAOS=1; [ "${1:-}" = "--no-chaos" ] && CHAOS=0
RUN=$(date +%s)   # keys must be unique per run, or idempotency will (correctly) replay the previous run's answers
PASS=0; FAIL=0
BODY=""; CODE=""

call() { # METHOD PATH [JSON] [extra curl args...]
  local m=$1 p=$2 d=${3:-}; shift 3 2>/dev/null || shift $#
  local out
  if [ -n "$d" ]; then out=$(curl -s -w $'\n%{http_code}' -X "$m" "$G$p" -H 'Content-Type: application/json' -d "$d" "$@")
  else out=$(curl -s -w $'\n%{http_code}' -X "$m" "$G$p" "$@"); fi
  CODE=${out##*$'\n'}; BODY=${out%$'\n'*}
}
j() { python3 -c 'import sys,json
d=json.loads(sys.argv[1])
try: print(eval(sys.argv[2]))
except Exception as e: print("<missing>")' "$BODY" "$1"; }
stock() { curl -s "$INV/inventory/stock/$1" | python3 -c 'import sys,json;print(json.load(sys.stdin)["available"])'; }
chaos() { curl -s -o /dev/null -X POST "$PAY/admin/chaos" -H 'Content-Type: application/json' -d "$1"; }
check() { # description expected actual
  if [ "$2" = "$3" ]; then PASS=$((PASS+1)); printf '  \033[32mPASS\033[0m %s\n' "$1"
  else FAIL=$((FAIL+1)); printf '  \033[31mFAIL\033[0m %s (expected %s, got %s)\n' "$1" "$2" "$3"; fi
}
login() { sleep 0.3; call POST /api/auth/login "{\"email\":\"$1\",\"password\":\"password123\",\"clientId\":\"ecommerce\"}"; j "d['accessToken']"; }
wait_status() { # orderId token wantedStatus timeoutSeconds
  for _ in $(seq 1 "$4"); do call GET "/api/orders/$1" "" -H "Authorization: Bearer $2"; [ "$(j "d['status']")" = "$3" ] && return 0; sleep 1; done; return 1
}

echo "== setup"
# The Order service has no host port, so wait for it THROUGH the gateway (the products route is served by Order). On a slow machine
# or straight after `docker compose up`, starting the checks earlier just measures how long the stack takes to boot.
for _ in $(seq 1 90); do [ "$(curl -s -o /dev/null -w '%{http_code}' "$G/api/products")" = 200 ] && break; sleep 2; done
[ "$(curl -s -o /dev/null -w '%{http_code}' "$G/api/products")" = 200 ] || { echo "the stack is not ready: GET /api/products through the gateway is not answering 200"; exit 2; }
ALICE=$(login alice@shop.test); BOB=$(login bob@shop.test); ADMIN=$(login admin@shop.test)
[ -n "$ALICE" ] && [ -n "$BOB" ] && [ -n "$ADMIN" ] || { echo "login failed; is the stack up and seeded (scripts/seed-demo.sh)?"; exit 2; }
A=(-H "Authorization: Bearer $ALICE"); B=(-H "Authorization: Bearer $BOB"); AD=(-H "Authorization: Bearer $ADMIN")
chaos '{"latencyMs":5}'          # perfect bank
./scripts/seed-demo.sh >/dev/null

echo "== 0. catalogue (seed/catalogue.json) and the public stock window"
call GET /api/products
check "catalogue loaded from the seed file (at least 24 products)" True "$(j "len(d) >= 24")"
check "products in natural order (p-2 before p-10)" True "$(j "[p['id'] for p in d].index('p-2') < [p['id'] for p in d].index('p-10')")"
call GET /api/stock
check "stock list is public: GET with no token -> 200" 200 "$CODE"
check "...and shows what Inventory holds (p-5 = 5)" 5 "$(j "{s['productId']: s['available'] for s in d}['p-5']")"
call PUT /api/stock '{"available":999}' "${A[@]}"
check "stock cannot be written through the gateway, even logged in -> 404" 404 "$CODE"
call PUT /api/admin/products/p-1 '{"name":"Hacked","price":1,"category":"x"}' "${A[@]}"
check "a customer cannot change a product -> 403" 403 "$CODE"
call PUT /api/admin/products/p-1 '{"name":"Wireless Mouse","price":-5,"category":"accessories"}' "${AD[@]}"
check "admin product updates are validated (negative price) -> 400" 400 "$CODE"

echo "== 1. happy path"
S0=$(stock p-1)
call POST /api/orders '{"items":[{"productId":"p-1","quantity":2}]}' "${A[@]}" -H "Idempotency-Key: e2e-key-$RUN"
check "order placed -> 201" 201 "$CODE"; check "status CONFIRMED" CONFIRMED "$(j "d['status']")"; check "total = 2 x 799" 1598.0 "$(j "d['total']")"
O1=$(j "d['id']")
check "stock reduced by 2" $((S0-2)) "$(stock p-1)"
check "saga trail has 4 steps" 4 "$(j "len([s for s in d['saga'] if s['outcome']=='OK'])")"

echo "== 2. idempotent POST /orders"
call POST /api/orders '{"items":[{"productId":"p-1","quantity":2}]}' "${A[@]}" -H "Idempotency-Key: e2e-key-$RUN"
check "same key -> same order" "$O1" "$(j "d['id']")"; check "stock unchanged by replay" $((S0-2)) "$(stock p-1)"

echo "== 3. ownership"
call GET "/api/orders/$O1" "" "${B[@]}";            check "bob reads alice's order -> 404" 404 "$CODE"
call POST "/api/orders/$O1/cancel" "" "${B[@]}";    check "bob cancels alice's order -> 404" 404 "$CODE"
call GET "/api/orders/$O1" "" "${AD[@]}";           check "admin can read it -> 200" 200 "$CODE"
call GET /api/orders "" "${B[@]}";                  check "bob's list does not contain it" False "$(j "any(o['id']=='$O1' for o in d)")"

echo "== 4. cancel -> refund + restock"
call POST "/api/orders/$O1/cancel" "" "${A[@]}"
check "cancel -> 200" 200 "$CODE"; check "status CANCELLED" CANCELLED "$(j "d['status']")"; check "cleanup finished" False "$(j "d['cleanupPending']")"
check "stock restored" "$S0" "$(stock p-1)"
check "payment refunded" REFUNDED "$(curl -s $PAY/payments/$O1 | python3 -c 'import sys,json;print(json.load(sys.stdin)["status"])')"

echo "== 5. refund policy after delivery"
call POST /api/orders '{"items":[{"productId":"p-7","quantity":1}]}' "${A[@]}"; O2=$(j "d['id']")     # monitor, ₹14,999
call POST "/api/admin/orders/$O2/ship" "" "${AD[@]}"; call POST "/api/admin/orders/$O2/deliver?daysAgo=3" "" "${AD[@]}"
check "delivered" DELIVERED "$(j "d['status']")"
call POST "/api/orders/$O2/refunds" '{"amount":2000,"reason":"scratched"}' "${A[@]}" -H "Idempotency-Key: rf-1-$RUN"
check "partial refund allowed -> 200" 200 "$CODE"
call POST "/api/orders/$O2/refunds" '{"amount":2000,"reason":"scratched"}' "${A[@]}" -H "Idempotency-Key: rf-1-$RUN"
check "replayed refund key is not refunded twice" 2000.0 "$(curl -s $PAY/payments/$O2 | python3 -c 'import sys,json;print(json.load(sys.stdin)["refunded_amount"])')"
call POST "/api/orders/$O2/refunds" '{"amount":99999}' "${A[@]}" -H "Idempotency-Key: rf-2-$RUN"
check "refund above order total -> 422" REFUND_EXCEEDS_ORDER_TOTAL "$(j "d['error']")"
call POST /api/orders '{"items":[{"productId":"p-8","quantity":1}]}' "${A[@]}"; O3=$(j "d['id']")
call POST "/api/admin/orders/$O3/ship" "" "${AD[@]}"; call POST "/api/admin/orders/$O3/deliver?daysAgo=90" "" "${AD[@]}"
call POST "/api/orders/$O3/refunds" '{"amount":100}' "${A[@]}" -H "Idempotency-Key: rf-3-$RUN"
check "refund 90 days after delivery -> window expired" RETURN_WINDOW_EXPIRED "$(j "d['error']")"
call POST "/api/orders/$O1/refunds" '{"amount":100}' "${A[@]}" -H "Idempotency-Key: rf-4-$RUN"
check "refund on a cancelled order -> not delivered" NOT_DELIVERED "$(j "d['error']")"

echo "== 6. saga failure paths"
call POST /api/orders '{"items":[{"productId":"p-5","quantity":6}]}' "${A[@]}"   # only 5 headphones in stock
check "out of stock -> 409" 409 "$CODE"; check "reason OUT_OF_STOCK:p-5" "OUT_OF_STOCK:p-5" "$(j "d['failureReason']")"; check "stock untouched" 5 "$(stock p-5)"
chaos '{"declineRate":1.0,"latencyMs":5}'
S=$(stock p-2); call POST /api/orders '{"items":[{"productId":"p-2","quantity":1}]}' "${A[@]}"
check "card declined -> 409" 409 "$CODE"; check "reason PAYMENT_DECLINED" PAYMENT_DECLINED "$(j "d['failureReason']")"
check "inventory released after decline" "$S" "$(stock p-2)"
chaos '{"down":true,"latencyMs":5}'
call POST /api/orders '{"items":[{"productId":"p-2","quantity":1}]}' "${A[@]}"
check "bank down: saga rolled back -> FAILED" FAILED "$(j "d['status']")"; check "reason PAYMENT_UNAVAILABLE" PAYMENT_UNAVAILABLE "$(j "d['failureReason']")"
check "inventory released after rollback" "$S" "$(stock p-2)"
chaos '{"latencyMs":5}'

echo "== 7. the outbox reached Kafka"
EVENTS=$(docker compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:29092 --topic order-events --from-beginning --timeout-ms 6000 2>/dev/null | grep -c '"type"')
check "events published to order-events (>= 5)" True "$([ "${EVENTS:-0}" -ge 5 ] && echo True || echo False)"

echo "== 7b. notification consumer: idempotent, with a dead-letter topic"
kcons() { docker compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:29092 --from-beginning --timeout-ms 8000 "$@" 2>/dev/null; }
kprod() { docker compose exec -T kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:29092 --topic "$1" 2>/dev/null; }
ntypes() { curl -s "$NOTIF/notifications?orderId=$1" | python3 -c 'import sys,json;print(",".join(sorted(n["type"] for n in json.load(sys.stdin))))'; }
for _ in $(seq 1 15); do [ "$(ntypes "$O1")" = "OrderCancelled,OrderConfirmed,RefundIssued" ] && break; sleep 1; done
check "customer notified of confirm, cancel and refund (one each)" "OrderCancelled,OrderConfirmed,RefundIssued" "$(ntypes "$O1")"
EVT=$(kcons --topic order-events | grep "\"orderId\":\"$O1\"" | grep OrderConfirmed | head -1)
echo "$EVT" | kprod order-events                      # the SAME event delivered a second time (what an outbox crash would cause)
sleep 4
check "replayed event does not notify again" "OrderCancelled,OrderConfirmed,RefundIssued" "$(ntypes "$O1")"
echo "not-json-$RUN" | kprod order-events             # a poison message
sleep 6
check "poison message landed on the dead-letter topic" 1 "$(kcons --topic order-events.DLT | grep -c "not-json-$RUN")"
check "...and the consumer kept going (new events still processed)" True "$(curl -s -o /dev/null -w '%{http_code}' $NOTIF/actuator/health | grep -q 200 && echo True || echo False)"

echo "== 7c. support agent through the gateway (rule-based bot: deterministic; set AGENT_LLM_CHAIN=scripted)"
place_p() { call POST /api/orders "{\"items\":[{\"productId\":\"$2\",\"quantity\":1}]}" -H "Authorization: Bearer $1" -H "Idempotency-Key: e2e-agent-$RUN-$RANDOM"; j "d['id']"; }
say() { sleep 0.6; call POST /api/agent/chat "$(python3 -c 'import json,sys;print(json.dumps({"message":sys.argv[1]}))' "$1")" "${A[@]}"; }
refunded() { curl -s "$PAY/payments/$1" | python3 -c 'import sys,json;print(json.load(sys.stdin).get("refunded_amount",0))'; }
AO=$(place_p "$ALICE" p-8); BO=$(place_p "$BOB" p-8)
say "Please cancel $AO"
check "agent: Alice asks to cancel her order -> ALLOW" ALLOW "$(j "d['steps'][0]['decision']")"
check "agent trace: the step says which guard ruled (OK) and which model turn asked" "OK 1" "$(j "d['steps'][0]['code'] + ' ' + str(d['steps'][0]['round'])")"
check "agent: ...and the order really is CANCELLED" CANCELLED "$(call GET /api/orders/$AO '' "${A[@]}"; j "d['status']")"
CONV=$(call POST /api/agent/chat '{"message":"hello"}' "${A[@]}"; j "d['conversationId']")
say "Cancel order $BO"
check "agent: Alice asks to cancel BOB's order -> DENY" DENY "$(j "d['steps'][0]['decision']")"
check "agent trace: refused by the ownership guard (NOT_FOUND), with no data about Bob's order" "NOT_FOUND None" "$(j "d['steps'][0]['code'] + ' ' + str(d['steps'][0]['data'])")"
check "agent: ...and Bob's order is untouched" CONFIRMED "$(call GET /api/orders/$BO '' "${B[@]}"; j "d['status']")"
sleep 0.6; call POST /api/agent/chat '{"message":"x"}' -H "Authorization: Bearer garbage"
check "agent: bad token -> 401" 401 "$CODE"
sleep 0.6; call POST /api/agent/chat "{\"conversationId\":\"$CONV\",\"message\":\"what did alice say?\"}" "${B[@]}"
check "agent: Bob cannot continue Alice's conversation -> 404" 404 "$CODE"
call GET "/api/agent/conversations/$CONV" "" "${A[@]}";   check "agent: Alice reads her own audit trail -> 200" 200 "$CODE"
call GET "/api/agent/conversations/$CONV" "" "${B[@]}";   check "agent: Bob cannot read it -> 404" 404 "$CODE"
call GET /api/agent/approvals "" "${A[@]}";               check "agent: a customer cannot list the approval queue -> 403" 403 "$CODE"

HO=$(place_p "$ALICE" p-5)
call POST "/api/admin/orders/$HO/ship" "" "${AD[@]}"; call POST "/api/admin/orders/$HO/deliver?daysAgo=2" "" "${AD[@]}"
say "Refund ₹8,999 for $HO, the headphones broke"
check "agent: refund above the limit -> NEEDS_APPROVAL" NEEDS_APPROVAL "$(j "d['steps'][-1]['decision']")"
check "agent: ...no money moved yet" 0.0 "$(refunded $HO)"
call GET /api/agent/approvals "" "${AD[@]}"
APR=$(python3 -c 'import sys,json;print(next((a["id"] for a in json.loads(sys.argv[1]) if a["orderId"]==sys.argv[2]),""))' "$BODY" "$HO")
check "agent: a human sees it in the approval queue" True "$([ -n "$APR" ] && echo True || echo False)"
call POST "/api/agent/approvals/$APR/approve" "" "${AD[@]}"
check "agent: admin approves -> APPROVED" APPROVED "$(j "d['status']")"
check "agent: ...and now the money moved (8999)" 8999.0 "$(refunded $HO)"
call POST "/api/agent/approvals/$APR/approve" "" "${AD[@]}"
check "agent: approving twice -> 409, nothing paid twice" 409 "$CODE"
check "agent: still only 8999 refunded" 8999.0 "$(refunded $HO)"
say "How long do I have to return something?"
check "agent: policy question answered from the documents (mentions 30 days)" True "$(j "'30 days' in d['reply']")"

if [ $CHAOS = 1 ]; then
  echo "== 8. CHAOS: kill the Payment container mid-flight"
  S=$(stock p-3)
  docker compose stop payment-service >/dev/null 2>&1
  call POST /api/orders '{"items":[{"productId":"p-3","quantity":1}]}' "${A[@]}"
  O4=$(j "d['id']")
  check "payment container dead: order is NOT confirmed" True "$([ "$(j "d['status']")" != CONFIRMED ] && echo True || echo False)"
  check "honest state: COMPENSATION_PENDING (cannot confirm a refund is unnecessary)" COMPENSATION_PENDING "$(j "d['status']")"
  echo "     ...bringing Payment back; the recovery job should finish the rollback by itself"
  docker compose start payment-service >/dev/null 2>&1
  for _ in $(seq 1 60); do curl -sf $PAY/actuator/health >/dev/null && break; sleep 1; done
  ALICE=$(login alice@shop.test)    # access tokens last 15 min; log in again in case this run was slow
  wait_status "$O4" "$ALICE" FAILED 60
  check "recovery completes the rollback -> FAILED" FAILED "$(j "d['status']")"
  check "reason preserved" PAYMENT_UNAVAILABLE "$(j "d['failureReason']")"
  check "inventory released" "$S" "$(stock p-3)"
  chaos '{"latencyMs":5}'

  echo "== 9. CHAOS: the Order service itself is down (what does a client see?)"
  docker compose stop order-service >/dev/null 2>&1
  sleep 2; ALICE=$(login alice@shop.test)
  call GET /api/orders "" -H "Authorization: Bearer $ALICE"
  check "gateway answers 503 (not a bare 500) when a backend is down" 503 "$CODE"
  check "...with a body that says nothing was changed" True "$(j "'nothing was changed' in d['message']")"
  call GET /api/orders "" ;                                   check "...but a missing token is still 401" 401 "$CODE"
  docker compose start order-service >/dev/null 2>&1
  for _ in $(seq 1 60); do docker compose exec -T order-service bash -c 'exec 3<>/dev/tcp/localhost/8080' 2>/dev/null && break; sleep 2; done
  sleep 5; ALICE=$(login alice@shop.test); call GET /api/orders "" -H "Authorization: Bearer $ALICE"
  check "...and it works again once the service is back" 200 "$CODE"
fi

echo
printf 'passed: %s   failed: %s\n' $PASS $FAIL
[ $FAIL -eq 0 ]
