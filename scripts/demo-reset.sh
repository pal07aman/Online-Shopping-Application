#!/usr/bin/env bash
#
# Pre-flight for a live demo. Run this immediately before presenting, and again
# between runs of any destructive step.
#
# It repairs Eureka registrations, restores stock, and drives the circuit breaker
# back to CLOSED. A breaker left OPEN or HALF_OPEN by an earlier resilience demo rejects
# most calls outright, which makes the concurrency demo appear broken when the
# system is in fact behaving correctly.
#
# Usage: ./scripts/demo-reset.sh

set -uo pipefail

GATEWAY="${GATEWAY:-http://localhost:8181}"
KEYCLOAK="${KEYCLOAK:-http://localhost:8080}"
REALM="${REALM:-spring-boot-microservices-realm}"
CLIENT_ID="${CLIENT_ID:-spring-cloud-client}"
CLIENT_SECRET="${CLIENT_SECRET:-SEcTLPFvtLLnZfSSNlIiFNJhSDPGXeSU}"

green() { printf '\033[32m%s\033[0m\n' "$1"; }
red()   { printf '\033[31m%s\033[0m\n' "$1"; }
info()  { printf '\033[36m%s\033[0m\n' "$1"; }

cb_state() {
  docker exec order-service sh -c 'wget -qO- http://localhost:8080/actuator/health 2>/dev/null' 2>/dev/null \
    | python3 -c "
import json,sys
try:
    print(json.load(sys.stdin)['components']['circuitBreakers']['details']['inventory']['details']['state'])
except Exception:
    print('UNKNOWN')
" 2>/dev/null
}

reset_stock() {
  docker exec postgres-inventory psql -U ptechie -d inventory-service -q \
    -c "UPDATE t_inventory SET quantity=100 WHERE sku_code='iphone_13';" >/dev/null 2>&1
  docker exec postgres-inventory psql -U ptechie -d inventory-service -q \
    -c "UPDATE t_inventory SET quantity=0 WHERE sku_code='iphone_14';" >/dev/null 2>&1
}

info "1/6  Checking every container is up"
DOWN=$(docker compose ps --format '{{.Name}} {{.Status}}' | grep -cv 'Up')
if [[ "$DOWN" -gt 0 ]]; then
  red "     $DOWN container(s) not running:"
  docker compose ps --format '  {{.Name}}  {{.Status}}' | grep -v 'Up'
  red "     run: docker compose up -d"
  exit 1
fi
green "     all containers up"

info "2/6  Verifying Eureka registrations"
# A long-running instance can be evicted from the registry, and the Eureka client
# does not always recover: it keeps renewing a lease the server has forgotten
# ("Not Found (Renew)") because it cannot parse the 404 body. The service then
# looks healthy while every call through the gateway returns 503. Restarting the
# affected container re-registers it.
EXPECTED="API-GATEWAY ORDER-SERVICE INVENTORY-SERVICE PRODUCT-SERVICE NOTIFICATION-SERVICE"
registered() {
  curl -s -u "${EUREKA_USERNAME:-eureka}:${EUREKA_PASSWORD:-password}" \
    -H "Accept: application/json" http://localhost:8761/eureka/apps 2>/dev/null \
    | python3 -c "
import json,sys
try:
    apps=json.load(sys.stdin).get('applications',{}).get('application',[])
    if isinstance(apps,dict): apps=[apps]
    print(' '.join(sorted(a['name'] for a in apps)))
except Exception:
    print('')
" 2>/dev/null
}

MISSING=""
CURRENT="$(registered)"
for svc in $EXPECTED; do
  grep -qw "$svc" <<<"$CURRENT" || MISSING+="$(tr 'A-Z' 'a-z' <<<"$svc") "
done

if [[ -n "$MISSING" ]]; then
  red "     missing from registry: $MISSING"
  info "     restarting them"
  # shellcheck disable=SC2086
  docker compose restart $MISSING >/dev/null 2>&1
  for _ in $(seq 1 30); do
    sleep 4
    CURRENT="$(registered)"
    STILL=""
    for svc in $EXPECTED; do
      grep -qw "$svc" <<<"$CURRENT" || STILL+="$svc "
    done
    [[ -z "$STILL" ]] && break
  done
fi

CURRENT="$(registered)"
COUNT=$(wc -w <<<"$CURRENT" | tr -d '[:space:]')
if [[ "$COUNT" -ge 5 ]]; then
  green "     all 5 services registered"
else
  red   "     only $COUNT registered: $CURRENT"
  red   "     try: docker compose restart discovery-server && sleep 60"
  exit 1
fi

info "3/6  Resetting stock"
reset_stock
docker exec postgres-inventory psql -U ptechie -d inventory-service -t -A \
  -c "SELECT '     '||sku_code||' = '||quantity FROM t_inventory ORDER BY id;" 2>/dev/null

info "4/6  Checking Grafana login"
# GF_SECURITY_ADMIN_PASSWORD only seeds a *new* Grafana database. This repo
# bind-mounts ./grafana, which ships a committed grafana.db, so the password
# baked into that file wins and the environment variable is ignored.
GRAFANA_CODE=$(curl -s -o /dev/null -w '%{http_code}' \
  -u "${GRAFANA_USER:-admin}:${GRAFANA_PASSWORD:-password}" http://localhost:3000/api/user)
if [[ "$GRAFANA_CODE" == "200" ]]; then
  green "     grafana login OK"
else
  red "     grafana login failed ($GRAFANA_CODE) - resetting the admin password"
  docker exec grafana grafana cli --homepath /usr/share/grafana \
    admin reset-admin-password "${GRAFANA_PASSWORD:-password}" >/dev/null 2>&1 \
    || docker exec grafana grafana-cli --homepath /usr/share/grafana \
       admin reset-admin-password "${GRAFANA_PASSWORD:-password}" >/dev/null 2>&1
  GRAFANA_CODE=$(curl -s -o /dev/null -w '%{http_code}' \
    -u "${GRAFANA_USER:-admin}:${GRAFANA_PASSWORD:-password}" http://localhost:3000/api/user)
  [[ "$GRAFANA_CODE" == "200" ]] && green "     grafana login fixed" \
                                 || red "     grafana still failing ($GRAFANA_CODE)"
fi

info "5/6  Obtaining a token"
TOKEN=$(curl -s -X POST "$KEYCLOAK/realms/$REALM/protocol/openid-connect/token" \
  -d 'grant_type=client_credentials' -d "client_id=$CLIENT_ID" -d "client_secret=$CLIENT_SECRET" \
  | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')
if [[ -z "$TOKEN" ]]; then
  red "     could not obtain a token - is Keycloak up?"
  exit 1
fi
green "     token acquired (valid 30 minutes)"

info "6/6  Closing the circuit breaker"
STATE=$(cb_state)
for _ in $(seq 1 15); do
  [[ "$STATE" == "CLOSED" ]] && break
  reset_stock
  curl -s -o /dev/null -X POST "$GATEWAY/api/order" \
    -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":1}]}'
  sleep 2
  STATE=$(cb_state)
done
reset_stock

if [[ "$STATE" == "CLOSED" ]]; then
  green "     circuit breaker CLOSED"
else
  red   "     circuit breaker is $STATE - wait ~15s and re-run before the concurrency demo"
fi

echo
green "Ready. Export your token with:"
echo
echo "  export TOKEN=\$(curl -s -X POST '$KEYCLOAK/realms/$REALM/protocol/openid-connect/token' \\"
echo "    -d 'grant_type=client_credentials' -d 'client_id=$CLIENT_ID' \\"
echo "    -d 'client_secret=$CLIENT_SECRET' | jq -r .access_token)"
echo
