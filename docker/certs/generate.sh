#!/bin/sh
# Generates a development certificate authority, one TLS certificate per service, a truststore
# and the RS256 key pair user-service signs JWTs with. Runs once; delete the volume to start over:
#   docker compose down -v
# Development only: the CA key is kept next to the certificates.
set -eu

OUT=/certs
PASS="${CERT_PASSWORD:?CERT_PASSWORD is not set}"
SERVICES="api-gateway user-service product-service order-service payment-service"

if [ -f "$OUT/.complete" ]; then
    echo "Certificates already exist in the volume; nothing to do."
    exit 0
fi

cd "$OUT"

openssl req -x509 -newkey rsa:2048 -nodes -days 825 \
    -keyout ca.key -out ca.pem -subj "/CN=Ecom Development CA" \
    -addext "basicConstraints=critical,CA:TRUE" \
    -addext "keyUsage=critical,keyCertSign,cRLSign"

for svc in $SERVICES; do
    # CN is the service identity the internal endpoints check (order-service -> ROLE_SERVICE_ORDER).
    # The SAN is the container name, so hostname verification passes inside the compose network.
    openssl req -newkey rsa:2048 -nodes -keyout "$svc.key" -out "$svc.csr" -subj "/CN=$svc"
    printf 'basicConstraints=CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth,clientAuth\nsubjectAltName=DNS:%s,DNS:localhost,IP:127.0.0.1\n' "$svc" > "$svc.ext"
    openssl x509 -req -days 825 -in "$svc.csr" -CA ca.pem -CAkey ca.key -CAcreateserial \
        -out "$svc.crt" -extfile "$svc.ext"
    # Alias "1", as mkcert writes it and as the services' server.ssl.key-alias expects.
    openssl pkcs12 -export -name 1 -inkey "$svc.key" -in "$svc.crt" -certfile ca.pem \
        -out "$svc.p12" -passout "pass:$PASS"
    rm -f "$svc.csr" "$svc.ext"
done

keytool -importcert -noprompt -alias ecom-dev-ca -file ca.pem \
    -keystore truststore.p12 -storetype PKCS12 -storepass "$PASS"

# PKCS#8 private key ("BEGIN PRIVATE KEY") and X.509 public key ("BEGIN PUBLIC KEY"), as JwtKeyConfig reads them.
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out jwt-private.pem
openssl pkey -in jwt-private.pem -pubout -out jwt-public.pem

chmod 644 ./*
touch .complete
echo "Generated: CA, certificates for $SERVICES, truststore.p12, JWT key pair."
