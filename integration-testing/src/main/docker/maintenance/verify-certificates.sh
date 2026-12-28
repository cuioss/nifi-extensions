#!/bin/bash

# Checks the TLS certificate of the test environment. Fails when
#   - a file is missing or cannot be read,
#   - the files do not belong together, or
#   - the certificate ends within the next 30 days.
#
# start-keycloak.sh and scripts/deploy-and-start.sh call this before they start anything.
# Without this check, an expired certificate stops only the browser tests, with the message
# "fetch failed": Node refuses an expired certificate, Java accepts it.
#
# Usage: verify-certificates.sh [directory]
#   directory   the directory with the files (defaults to docker/certificates)
#
# Needs openssl.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
CERT_DIR="${1:-${SCRIPT_DIR}/../certificates}"
MINIMUM_DAYS=30
PASSWORD="password"

fail() {
    echo "❌ The TLS certificate of the test environment cannot be used:" >&2
    echo "   $1" >&2
    echo "   Make a new one with ${SCRIPT_DIR}/generate-certificates.sh and commit the changed files." >&2
    exit 1
}

# Print the fingerprint of a certificate. The arguments tell openssl what to read.
fingerprint() {
    openssl x509 "$@" -noout -fingerprint -sha256
}

# Print the fingerprint of the certificate in a PKCS12 file.
fingerprint_of_store() {
    openssl pkcs12 -in "$1" -passin "pass:${PASSWORD}" -nokeys 2>/dev/null | fingerprint
}

cd "${CERT_DIR}"

for file in keystore.p12 truststore.p12 localhost.crt localhost.cer localhost.key; do
    [ -f "${file}" ] || fail "${file} is missing."
done

end_date="$(openssl x509 -in localhost.crt -noout -enddate | cut -d= -f2)" \
    || fail "localhost.crt cannot be read."
openssl x509 -in localhost.crt -noout -checkend $((MINIMUM_DAYS * 24 * 60 * 60)) > /dev/null \
    || fail "It ends on ${end_date}, and it has to be valid for at least ${MINIMUM_DAYS} more days."

certificate="$(fingerprint -in localhost.crt)"
[ "$(fingerprint -inform DER -in localhost.cer)" = "${certificate}" ] \
    || fail "localhost.cer does not contain the certificate of localhost.crt."
for store in keystore.p12 truststore.p12; do
    [ "$(fingerprint_of_store "${store}")" = "${certificate}" ] \
        || fail "${store} does not contain the certificate of localhost.crt."
done
[ "$(openssl pkey -in localhost.key -pubout)" = "$(openssl x509 -in localhost.crt -noout -pubkey)" ] \
    || fail "localhost.key does not belong to localhost.crt."

echo "✅ The TLS certificate of the test environment is valid until ${end_date}."
