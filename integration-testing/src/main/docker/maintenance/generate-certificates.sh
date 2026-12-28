#!/bin/bash

# Makes a new self-signed TLS certificate for the test environment and replaces the
# files in docker/certificates/:
#
#   keystore.p12    certificate and private key, for NiFi
#   truststore.p12  certificate, for NiFi and the Java integration tests
#   localhost.crt   certificate (PEM), for Keycloak and the browser tests
#   localhost.key   private key (PEM), for Keycloak
#   localhost.cer   certificate (DER)
#
# The new files are made and checked in a temporary directory and moved at the end.
# If a step fails, the present files stay as they are.
#
# Needs keytool (part of the JDK) and openssl.
#
# Environment variables:
#   VALIDITY_DAYS — number of days the certificate is valid for (defaults to 825)

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
CERT_DIR="$(cd "${SCRIPT_DIR}/../certificates" && pwd)"

# macOS refuses a certificate that is valid for more than 825 days, and one that is not
# marked as made for servers (extended key usage), even when it is trusted.
VALIDITY_DAYS="${VALIDITY_DAYS:-825}"

# NiFi reads the same password from nifi/conf/nifi.properties, nifi/conf/bootstrap.conf
# and the flow. verify-certificates.sh and the integration tests use it as well.
PASSWORD="password"

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "${WORK_DIR}"' EXIT
cd "${WORK_DIR}"

echo "Making a self-signed certificate that is valid for ${VALIDITY_DAYS} days..."
keytool -genkeypair -alias localhost -keyalg RSA -keysize 2048 -validity "${VALIDITY_DAYS}" \
    -dname "CN=localhost, OU=Integration Testing, O=CUI, L=Berlin, ST=Berlin, C=DE" \
    -ext "san=dns:localhost,dns:keycloak,dns:nifi,ip:127.0.0.1,ip:0.0.0.0" \
    -ext "eku=serverAuth" \
    -storetype PKCS12 -keystore keystore.p12 -storepass "${PASSWORD}"

keytool -exportcert -alias localhost -keystore keystore.p12 -storepass "${PASSWORD}" -file localhost.cer
keytool -importcert -noprompt -alias localhost -file localhost.cer \
    -storetype PKCS12 -keystore truststore.p12 -storepass "${PASSWORD}"

openssl x509 -inform DER -in localhost.cer -out localhost.crt
openssl pkcs12 -in keystore.p12 -passin "pass:${PASSWORD}" -nocerts -nodes -out localhost.key
# openssl lets only the owner read the key, but Keycloak runs as another user in its container.
chmod 644 localhost.key

"${SCRIPT_DIR}/verify-certificates.sh" "${WORK_DIR}"

mv keystore.p12 truststore.p12 localhost.crt localhost.cer localhost.key "${CERT_DIR}/"

echo "The new files are in ${CERT_DIR}."
echo "Commit them, and run run-and-deploy.sh to use them in containers that are already running."
