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

echo "Waiting for the gateway at ${GATEWAY} (the first start takes a few minutes) ..."
for attempt in $(seq 1 90); do
    status="$(curl -k -s -o /dev/null -w '%{http_code}' "${GATEWAY}/api/v1/products" || true)"
    if [[ "$status" == "200" ]]; then
        break
    fi
    if [[ "$attempt" == "90" ]]; then
        echo "The gateway did not answer 200 (last status: ${status}). See: docker compose logs api-gateway" >&2
        exit 1
    fi
    sleep 5
done
echo "Gateway is up."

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
