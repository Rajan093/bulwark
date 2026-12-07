#!/usr/bin/env bash
# After a load test: prove the safety properties actually held. Usage: verify-invariants.sh <start_epoch_seconds> <productId> <initialStock>
set -u
START=$1; PRODUCT=$2; INITIAL=$3
q() { docker compose exec -T postgres psql -U platform -d "$1" -tA -c "$2" | tr -d '[:space:]'; }
ok() { printf '  \033[32mPASS\033[0m %s\n' "$1"; }
bad() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; RC=1; }
RC=0

echo "waiting for the recovery job to settle any in-flight orders..."
for _ in $(seq 1 40); do
  OPEN=$(q orders "select count(*) from orders where created_at >= to_timestamp($START) and status in ('PENDING','COMPENSATION_PENDING')")
  [ "$OPEN" = "0" ] && break; sleep 3
done
echo "orders since start, by status:"
docker compose exec -T postgres psql -U platform -d orders -c "select status, count(*) from orders where created_at >= to_timestamp($START) group by status order by 2 desc"

CONFIRMED=$(q orders "select count(*) from orders where created_at >= to_timestamp($START) and status = 'CONFIRMED'")
UNITS=$(q orders "select coalesce(sum(i.quantity),0) from order_item i join orders o on o.id=i.order_id where o.created_at >= to_timestamp($START) and o.status='CONFIRMED' and i.product_id='$PRODUCT'")
STOCK=$(q inventory "select available from stock where product_id='$PRODUCT'")
PAID_ROWS=$(q payments "select count(*) from payment where created_at >= to_timestamp($START)")
PAID_DISTINCT=$(q payments "select count(distinct order_id) from payment where created_at >= to_timestamp($START)")
REFUNDED_ROWS=$(q payments "select count(*) from payment where created_at >= to_timestamp($START) and refunded_amount > 0")
STUCK=$(q orders "select count(*) from orders where created_at >= to_timestamp($START) and status in ('PENDING','COMPENSATION_PENDING')")

echo; echo "invariants:"
[ "$STUCK" = "0" ] && ok "no order stuck in PENDING / COMPENSATION_PENDING" || bad "$STUCK orders still unresolved"
[ "$PAID_ROWS" = "$PAID_DISTINCT" ] && ok "no order charged twice ($PAID_ROWS payments, $PAID_DISTINCT distinct orders)" || bad "double charge: $PAID_ROWS payments for $PAID_DISTINCT orders"
NET=$((PAID_ROWS - REFUNDED_ROWS))
[ "$NET" = "$CONFIRMED" ] && ok "money matches orders: $NET charged-and-kept payments == $CONFIRMED CONFIRMED orders" || bad "money mismatch: $NET kept payments vs $CONFIRMED confirmed orders"
[ "$STOCK" -ge 0 ] && ok "stock never negative (now $STOCK)" || bad "NEGATIVE STOCK: $STOCK"
# Units can be legitimately "on hold": when Inventory was overloaded the saga deferred a release to the hold's 5-minute TTL.
# Those units are neither lost nor sold; they come back by themselves. So the exact-stock check is: available + on-hold == initial - sold.
HELD=$(q inventory "select coalesce(sum(quantity),0) from reservation where product_id='$PRODUCT' and status='RESERVED'")
EXPECTED=$((INITIAL - UNITS))
if [ "$STOCK" = "$EXPECTED" ]; then ok "stock exact: $INITIAL initial - $UNITS sold = $STOCK"
elif [ $((STOCK + HELD)) = "$EXPECTED" ]; then ok "stock exact: $STOCK available + $HELD still on hold (returned by TTL expiry) = $INITIAL - $UNITS sold"
else bad "stock drift: expected $EXPECTED, found $STOCK available + $HELD on hold (leaked or oversold)"; fi
exit $RC
