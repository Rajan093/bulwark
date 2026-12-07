#!/usr/bin/env bash
# Puts stock into the Inventory service for the demo catalogue (products themselves are seeded by the Order service migration).
set -euo pipefail
INV=${INVENTORY_URL:-http://localhost:8081}
for i in 1 2 3 4 6 8 9 10; do
  curl -sf -X PUT "$INV/inventory/stock/p-$i" -H 'Content-Type: application/json' -d '{"available": 100}' >/dev/null
done
curl -sf -X PUT "$INV/inventory/stock/p-5" -H 'Content-Type: application/json' -d '{"available": 5}'  >/dev/null   # scarce: headphones
curl -sf -X PUT "$INV/inventory/stock/p-7" -H 'Content-Type: application/json' -d '{"available": 20}' >/dev/null   # monitor
echo "stock seeded"
