#!/usr/bin/env bash
#
# End-to-end smoke test for the Online Shopping Application.
#
# Exercises the full path: Keycloak token -> API gateway -> Eureka-resolved
# service -> database, plus the order -> inventory -> Kafka -> notification flow,
# input validation, atomic stock reservation, and circuit-breaker fallback.
#
# Usage:
#   ./scripts/smoke-test.sh              # full suite (~2 min)
#   ./scripts/smoke-test.sh --quick      # skip the resilience section
#
# Assumes: docker compose up -d   (and that all services are healthy)

set -uo pipefail

GATEWAY="${GATEWAY:-http://localhost:8181}"
KEYCLOAK="${KEYCLOAK:-http://localhost:8080}"
REALM="${REALM:-spring-boot-microservices-realm}"
CLIENT_ID="${CLIENT_ID:-spring-cloud-client}"
CLIENT_SECRET="${CLIENT_SECRET:-SEcTLPFvtLLnZfSSNlIiFNJhSDPGXeSU}"

QUICK=false
[[ "${1:-}" == "--quick" ]] && QUICK=true

PASS=0
FAIL=0

green() { printf '\033[32m%s\033[0m\n' "$1"; }
red()   { printf '\033[31m%s\033[0m\n' "$1"; }
info()  { printf '\n\033[36m==> %s\033[0m\n' "$1"; }

check() {
  local label="$1" expected="$2" actual="$3"
  if [[ "$actual" == "$expected" ]]; then
    green "  PASS  $label (got $actual)"
    PASS=$((PASS + 1))
  else
    red   "  FAIL  $label (expected $expected, got $actual)"
    FAIL=$((FAIL + 1))
  fi
}

pass() { green "  PASS  $1"; PASS=$((PASS + 1)); }
fail() { red   "  FAIL  $1"; FAIL=$((FAIL + 1)); }

stock_of() {
  docker exec postgres-inventory psql -U ptechie -d inventory-service -t -A \
    -c "SELECT quantity FROM t_inventory WHERE sku_code='$1';" 2>/dev/null | tr -d '[:space:]'
}

cb_state() {
  docker exec order-service sh -c 'wget -qO- http://localhost:8080/actuator/health 2>/dev/null' 2>/dev/null \
    | python3 -c "
import json,sys
try:
    d=json.load(sys.stdin)
    print(d['components']['circuitBreakers']['details']['inventory']['details']['state'])
except Exception:
    print('UNKNOWN')
" 2>/dev/null
}

# A HALF_OPEN breaker rejects most calls outright, which would make the
# concurrency assertions below measure the breaker rather than the locking.
# Only *successful* calls close it: rejections raise OutOfStockException, which
# is in ignoreExceptions and is therefore recorded as neither success nor failure.
wait_for_closed_breaker() {
  for _ in $(seq 1 15); do
    [[ "$(cb_state)" == "CLOSED" ]] && return 0
    reset_stock iphone_13 100
    curl -s -o /dev/null -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
      -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":1}]}'
    sleep 2
  done
  return 1
}

reset_stock() {
  docker exec postgres-inventory psql -U ptechie -d inventory-service -q \
    -c "UPDATE t_inventory SET quantity=$2 WHERE sku_code='$1';" >/dev/null 2>&1
}

# ── 1. Infrastructure reachability ──────────────────────────────────────
info "Infrastructure"
check "Eureka is up"     "200" "$(curl -s -o /dev/null -w '%{http_code}' -u eureka:password http://localhost:8761/actuator/health)"
check "Keycloak is up"   "200" "$(curl -s -o /dev/null -w '%{http_code}' "$KEYCLOAK/realms/$REALM")"
check "Zipkin is up"     "200" "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:9411/health)"
check "Prometheus is up" "200" "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:9090/-/healthy)"

# ── 2. Gateway rejects unauthenticated traffic ──────────────────────────
info "Gateway authentication"
check "GET /api/product without a token is rejected" "401" \
  "$(curl -s -o /dev/null -w '%{http_code}' "$GATEWAY/api/product")"

# ── 3. Obtain a token ───────────────────────────────────────────────────
info "Keycloak token"
TOKEN=$(curl -s -X POST \
  "$KEYCLOAK/realms/$REALM/protocol/openid-connect/token" \
  -d 'grant_type=client_credentials' \
  -d "client_id=$CLIENT_ID" \
  -d "client_secret=$CLIENT_SECRET" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')

if [[ -z "$TOKEN" ]]; then
  red "  FAIL  could not obtain an access token - aborting"
  exit 1
fi
pass "obtained access token (${#TOKEN} chars)"

AUTH=(-H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json')

# ── 4. Product service ──────────────────────────────────────────────────
info "Product catalogue"
check "POST /api/product" "201" \
  "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/product" "${AUTH[@]}" \
      -d '{"name":"iPhone 13","description":"iPhone 13","price":140000}')"

check "GET /api/product" "200" \
  "$(curl -s -o /dev/null -w '%{http_code}' "$GATEWAY/api/product" -H "Authorization: Bearer $TOKEN")"

if curl -s "$GATEWAY/api/product" -H "Authorization: Bearer $TOKEN" | grep -q 'iPhone 13'; then
  pass "created product is returned by the catalogue"
else
  fail "created product missing from catalogue response"
fi

# ── 5. Input validation ─────────────────────────────────────────────────
info "Input validation"
check "product with blank name / negative price is rejected" "400" \
  "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/product" "${AUTH[@]}" \
      -d '{"name":"","description":"","price":-500}')"

check "order with an empty item list is rejected" "400" \
  "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
      -d '{"orderLineItemsDtoList":[]}')"

check "order with a bare {} body is rejected" "400" \
  "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
      -d '{}')"

check "order with quantity 0 is rejected" "400" \
  "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
      -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":1,"quantity":0}]}')"

# ── 6. Order happy path + stock decrement ───────────────────────────────
info "Order placement and stock reservation"
reset_stock iphone_13 100
BEFORE=$(stock_of iphone_13)

ORDER_RESPONSE=$(curl -s -w '\n%{http_code}' -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
  -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":4}]}')
check "POST /api/order (in stock)" "201" "$(tail -n1 <<<"$ORDER_RESPONSE")"

if grep -q 'Order Placed Successfully' <<<"$(sed '$d' <<<"$ORDER_RESPONSE")"; then
  pass "order confirmed"
else
  fail "unexpected order response: $(sed '$d' <<<"$ORDER_RESPONSE")"
fi

AFTER=$(stock_of iphone_13)
check "stock decremented by the ordered quantity" "$((BEFORE - 4))" "$AFTER"

# ── 7. Rejections ───────────────────────────────────────────────────────
info "Order rejections"
check "out-of-stock SKU returns 409" "409" \
  "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
      -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_14","price":140000,"quantity":1}]}')"

check "unknown SKU returns 409" "409" \
  "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
      -d '{"orderLineItemsDtoList":[{"skuCode":"does_not_exist","price":1,"quantity":1}]}')"

check "ordering more than available returns 409" "409" \
  "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
      -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":100000}]}')"

BEFORE_REJECT=$(stock_of iphone_13)
curl -s -o /dev/null -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
  -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":100000}]}'
check "a rejected order does not consume stock" "$BEFORE_REJECT" "$(stock_of iphone_13)"

# ── 8. Concurrency: no overselling ──────────────────────────────────────
info "Concurrent ordering (20 x 10 units against 100 in stock)"
if wait_for_closed_breaker; then
  pass "circuit breaker is CLOSED before the burst"
else
  fail "circuit breaker never closed (state=$(cb_state)); burst results below are unreliable"
fi
reset_stock iphone_13 100
RESULTS=$(seq 1 20 | xargs -P 20 -I{} curl -s -o /dev/null -w '%{http_code}\n' \
  -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
  -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":10}]}')

SUCCEEDED=$(grep -c '^201$' <<<"$RESULTS")
REJECTED=$(grep -c '^409$' <<<"$RESULTS")
REMAINING=$(stock_of iphone_13)

check "exactly 10 orders succeeded"      "10" "$SUCCEEDED"
check "exactly 10 orders were rejected"  "10" "$REJECTED"
check "final stock is exactly 0"          "0" "$REMAINING"

if [[ "$REMAINING" -lt 0 ]]; then
  fail "stock went NEGATIVE - overselling occurred"
else
  pass "stock never went negative"
fi

# ── 8b. Idempotency: a replayed key must not take stock twice ───────────
info "Idempotent retries (same Idempotency-Key)"
wait_for_closed_breaker >/dev/null
reset_stock iphone_13 100
IDEM_KEY="smoke-$(date +%s)-$$"
IDEM_BODY='{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":10}]}'

SEQ_CODES=""
for _ in 1 2 3 4 5; do
  SEQ_CODES+="$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
    -H "Idempotency-Key: $IDEM_KEY" -d "$IDEM_BODY")"$'\n'
done
check "5 sequential replays all return 201" "5" "$(grep -c '^201$' <<<"$SEQ_CODES")"
check "stock moved only once (100 -> 90)" "90" "$(stock_of iphone_13)"
check "exactly one order row was written" "1" \
  "$(docker exec postgres-order psql -U ptechie -d order-service -t -A \
      -c "SELECT count(*) FROM t_orders WHERE order_number='$IDEM_KEY';" 2>/dev/null | tr -d '[:space:]')"

# The harder case: concurrent replays race the reservation's unique constraint.
reset_stock iphone_13 100
RACE_KEY="smoke-race-$(date +%s)-$$"
RACE_CODES=$(seq 1 10 | xargs -P 10 -I{} curl -s -o /dev/null -w '%{http_code}\n' \
  -X POST "$GATEWAY/api/order" "${AUTH[@]}" -H "Idempotency-Key: $RACE_KEY" -d "$IDEM_BODY")
check "10 concurrent replays all return 201" "10" "$(grep -c '^201$' <<<"$RACE_CODES")"
check "concurrent replays moved stock only once" "90" "$(stock_of iphone_13)"

# ── 9. Kafka -> notification-service ────────────────────────────────────
info "Event-driven notification"
sleep 3
# Captured into a variable rather than piped straight into "grep -q": grep exits
# on first match, the resulting SIGPIPE makes "docker compose logs" exit non-zero,
# and with "set -o pipefail" that would fail the check even on a match.
NOTIFICATION_LOGS=$(docker compose logs --no-log-prefix --tail=500 notification-service 2>/dev/null)
if grep -q 'Received Notification for order' <<<"$NOTIFICATION_LOGS"; then
  pass "notification-service logged the OrderPlacedEvent"
else
  fail "no OrderPlacedEvent seen in notification-service logs"
fi

# ── 10. Observability ───────────────────────────────────────────────────
info "Metrics and tracing"
check "Prometheus scraped order-service" "200" \
  "$(curl -s -o /dev/null -w '%{http_code}' 'http://localhost:9090/api/v1/query?query=up%7Bjob%3D%22order_service%22%7D')"

UP_TARGETS=$(curl -s http://localhost:9090/api/v1/targets \
  | grep -o '"health":"up"' | wc -l | tr -d '[:space:]')
check "all 6 Prometheus targets are up" "6" "$UP_TARGETS"

if curl -s "http://localhost:9411/api/v2/services" | grep -q 'order-service'; then
  pass "Zipkin has traces from order-service"
else
  fail "no order-service traces in Zipkin"
fi

if curl -s "http://localhost:9411/api/v2/services" | grep -q 'inventory-service'; then
  pass "Zipkin has traces from inventory-service (cross-service propagation)"
else
  fail "no inventory-service traces in Zipkin"
fi

# ── 11. Resilience: fallback when inventory-service is down ─────────────
if [[ "$QUICK" == "false" ]]; then
  info "Circuit breaker (stopping inventory-service)"
  docker compose stop inventory-service >/dev/null 2>&1
  sleep 3

  check "order returns 503 while inventory is down" "503" \
    "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
        -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":1}]}')"

  # A few more calls to push the breaker over its failure threshold.
  for _ in 1 2 3 4; do
    curl -s -o /dev/null -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
      -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":1}]}'
  done

  STATE=$(cb_state)
  if [[ "$STATE" == "OPEN" || "$STATE" == "HALF_OPEN" ]]; then
    pass "circuit breaker opened (state=$STATE)"
  else
    fail "circuit breaker did not open (state=${STATE:-unknown})"
  fi

  docker compose start inventory-service >/dev/null 2>&1
  printf '  waiting for inventory-service to recover'
  for _ in $(seq 1 30); do
    sleep 3; printf '.'
    CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY/api/order" "${AUTH[@]}" \
      -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_14","price":1,"quantity":1}]}')
    [[ "$CODE" == "409" ]] && break
  done
  echo
  check "orders work again after recovery" "409" "$CODE"
fi

# ── Summary ─────────────────────────────────────────────────────────────
echo
echo "─────────────────────────────────────"
green "  passed: $PASS"
[[ $FAIL -gt 0 ]] && red "  failed: $FAIL" || echo "  failed: 0"
echo "─────────────────────────────────────"
exit $(( FAIL > 0 ? 1 : 0 ))
