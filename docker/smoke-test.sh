#!/usr/bin/env bash
# Waits for the gateway, registers the normal test user (an existing one is fine), then runs the
# full end-to-end test through the gateway:  docker/smoke-test.sh
set -euo pipefail

cd "$(dirname "$0")/.."
if [[ ! -f .env ]]; then
    echo "No .env file: copy .env.example to .env first." >&2
    exit 1
fi
set -a
# shellcheck disable=SC1091
source .env
set +a

GATEWAY="${API_GATEWAY_URL:-https://localhost:8442}"
JAR="$(mktemp)"
trap 'rm -f "$JAR"' EXIT

EUREKA="${EUREKA_URL:-http://localhost:8761}"

# Polls until the command succeeds; gives up after about 7 minutes in total.
DEADLINE=$((SECONDS + 420))
wait_until() {
    local description="$1"; shift
    until "$@"; do
        if (( SECONDS >= DEADLINE )); then
            echo "Timed out waiting for ${description}. See: docker compose ps; docker compose logs" >&2
            exit 1
        fi
        sleep 3
    done
}
eureka_up() {
    # Read the whole reply first: with pipefail, curl | grep -q can fail after a match.
    local body
    body="$(curl -s "${EUREKA}/eureka/apps/$1" || true)"
    [[ "$body" == *'<status>UP</status>'* || "$body" == *'"status":"UP"'* ]]
}
gateway_ok() { [[ "$(curl -k -s -o /dev/null -w '%{http_code}' "${GATEWAY}$1" || true)" == "200" ]]; }

# The gateway answering is not enough: each request is routed through service discovery,
# and a service that is not registered yet makes the gateway (or order-service) return 503.
echo "Waiting for every service to register with Eureka (the first start takes a few minutes) ..."
for app in user-service product-service payment-service order-service api-gateway; do
    wait_until "${app} to be UP in Eureka" eureka_up "${app}"
    echo "  ${app} is UP"
done
wait_until "the gateway to reach product-service" gateway_ok /api/v1/products
wait_until "the gateway to reach user-service" gateway_ok /api/v1/auth/csrf
# Callers refresh their copy of the registry every 5 s and their load-balancer cache every 5 s
# (config-repo/application-dev.properties), so order-service may not see its peers yet.
sleep 10
echo "All services are up and routable."

# user-service protects POST requests with a CSRF token from a cookie, as the e2e script does.
curl -k -sS -b "$JAR" -c "$JAR" "${GATEWAY}/api/v1/auth/csrf" -o /dev/null
token="$(awk '$6 == "XSRF-TOKEN" {print $7}' "$JAR" | tail -n 1)"
status="$(curl -k -sS -b "$JAR" -c "$JAR" -o /dev/null -w '%{http_code}' \
    -X POST "${GATEWAY}/api/v1/auth/register" \
    -H 'Content-Type: application/json' -H "X-XSRF-TOKEN: ${token}" \
    -d "{\"firstName\":\"Duke\",\"lastName\":\"Tester\",\"email\":\"${USER_EMAIL}\",\"password\":\"${USER_PASSWORD}\"}")"
case "$status" in
    201) echo "Registered ${USER_EMAIL}." ;;
    409) echo "${USER_EMAIL} is already registered." ;;
    *) echo "Registering ${USER_EMAIL} failed with HTTP ${status}. See: docker compose logs user-service" >&2; exit 1 ;;
esac

API_GATEWAY_URL="$GATEWAY" bash ./test-full-system-e2e.sh
