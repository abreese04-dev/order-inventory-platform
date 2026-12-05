#!/usr/bin/env bash
# End-to-end smoke test against a running stack (`docker compose up --build`), used locally and in CI.
# Walks the main path through every component: readiness (PostgreSQL), admin login (bootstrap admin + JWT),
# product creation, customer registration, order placement (stock reserved in the same transaction), and
# asynchronous confirmation (outbox -> Kafka -> fulfillment consumer).
#
# Usage: scripts/smoke-test.sh [base-url]      (default http://localhost:8080). Needs curl and python3.
set -euo pipefail

BASE="${1:-http://localhost:8080}"
ADMIN_EMAIL="${APP_BOOTSTRAP_ADMIN_EMAIL:-admin@example.test}"
ADMIN_PASSWORD="${APP_BOOTSTRAP_ADMIN_PASSWORD:-admin-dev-only-password}"
RUN_ID="$(date +%s)-$RANDOM"

# Reads one top-level field from the JSON on stdin.
field() { python3 -c 'import json, sys; print(json.load(sys.stdin)[sys.argv[1]])' "$1"; }

# POST JSON; any extra arguments are passed to curl (e.g. headers). -f makes HTTP errors fail the script.
post() {
  local path="$1" body="$2"
  shift 2
  curl -fsS -X POST "$BASE$path" -H 'Content-Type: application/json' "$@" -d "$body"
}

fail() { echo "FAIL: $*" >&2; exit 1; }

echo "1/6 readiness"
readiness=$(curl -fsS "$BASE/actuator/health/readiness" | field status)
[ "$readiness" = "UP" ] || fail "app readiness is $readiness"

echo "2/6 admin login"
admin_token=$(post /api/auth/login "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"$ADMIN_PASSWORD\"}" | field accessToken)

echo "3/6 create product with 5 units"
product_id=$(post /api/products \
  "{\"sku\":\"SMOKE-$RUN_ID\",\"name\":\"Smoke test product\",\"priceCents\":1999,\"initialQuantity\":5}" \
  -H "Authorization: Bearer $admin_token" | field id)

echo "4/6 register and log in a customer"
email="smoke-$RUN_ID@example.test"
post /api/auth/register "{\"email\":\"$email\",\"password\":\"smoke-password-1\"}" > /dev/null
token=$(post /api/auth/login "{\"email\":\"$email\",\"password\":\"smoke-password-1\"}" | field accessToken)

echo "5/6 place an order for 2 units"
order_id=$(post /api/orders "{\"items\":[{\"productId\":$product_id,\"quantity\":2}]}" \
  -H "Authorization: Bearer $token" -H "Idempotency-Key: smoke-$RUN_ID" | field id)
stock=$(curl -fsS "$BASE/api/products/$product_id/inventory" | field availableQuantity)
[ "$stock" = "3" ] || fail "expected 3 units left, got $stock"

echo "6/6 wait for the order to be confirmed via Kafka (up to 30 s)"
status=""
for _ in $(seq 1 30); do
  status=$(curl -fsS "$BASE/api/orders/$order_id" -H "Authorization: Bearer $token" | field status)
  [ "$status" = "CONFIRMED" ] && break
  sleep 1
done
[ "$status" = "CONFIRMED" ] || fail "order $order_id still $status after 30 s"

echo "PASS: order $order_id placed and confirmed; stock 5 -> 3"
