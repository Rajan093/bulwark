#!/usr/bin/env bash
# Loads the demo catalogue from seed/catalogue.json (or the file given as $1):
#   - each product's name, price, category and description go to the Order service (PUT /api/admin/products/{id}, as the admin)
#   - each product's stock goes to the Inventory service (PUT /inventory/stock/{id}, its dev-only port)
# Safe to re-run: products are updated in place and stock is RESET to the file's numbers. Nothing is deleted.
set -euo pipefail
cd "$(dirname "$0")/.."
FILE=${1:-seed/catalogue.json}
G=${GATEWAY_URL:-http://localhost:8000}
INV=${INVENTORY_URL:-http://localhost:8081}
ADMIN_EMAIL=${SEED_ADMIN_EMAIL:-admin@shop.test}
ADMIN_PASSWORD=${SEED_ADMIN_PASSWORD:-password123}

# One admin login. The login route allows a burst of 10 per address, so retry briefly if a test just used it up.
TOKEN=""
for _ in $(seq 1 20); do
  TOKEN=$(curl -s -X POST "$G/api/auth/login" -H 'Content-Type: application/json' \
    -d "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"$ADMIN_PASSWORD\",\"clientId\":\"ecommerce\"}" \
    | python3 -c 'import sys,json
try: print(json.load(sys.stdin).get("accessToken",""))
except Exception: print("")')
  [ -n "$TOKEN" ] && break
  sleep 1
done
[ -n "$TOKEN" ] || { echo "seed: could not log in as $ADMIN_EMAIL through $G (is the stack up?)" >&2; exit 1; }

TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
# Python reads the JSON and prints one tab-separated line per product: id, product JSON body, stock.
python3 - "$FILE" <<'PY' > "$TMP/list"
import json, sys
data = json.load(open(sys.argv[1]))
seen = set()
for p in data["products"]:
    pid = p["id"]
    if pid in seen: sys.exit(f"seed: duplicate id {pid}")
    seen.add(pid)
    body = {k: p[k] for k in ("name", "price", "category") }
    if p.get("description"): body["description"] = p["description"]
    stock = int(p.get("stock", 0))
    if stock < 0: sys.exit(f"seed: negative stock for {pid}")
    print(pid, json.dumps(body), stock, sep="\t")
PY

N=0
while IFS=$'\t' read -r ID BODY STOCK; do
  CODE=$(curl -s -o "$TMP/resp" -w '%{http_code}' -X PUT "$G/api/admin/products/$ID" \
    -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d "$BODY")
  if [ "$CODE" != 200 ]; then echo "seed: product $ID rejected ($CODE): $(cat "$TMP/resp")" >&2; exit 1; fi
  curl -sf -X PUT "$INV/inventory/stock/$ID" -H 'Content-Type: application/json' -d "{\"available\": $STOCK}" >/dev/null \
    || { echo "seed: could not set stock for $ID at $INV" >&2; exit 1; }
  N=$((N+1))
done < "$TMP/list"
echo "seeded $N products and their stock from $FILE"
