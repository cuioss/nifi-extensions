#!/bin/bash

# Script to build the NAR file and run the NiFi and Keycloak test containers

# Exit on error
set -e

# Define paths
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/../../../.." && pwd)"

# Single definition site for the test credentials this script reports.
# shellcheck source=test-credentials.env disable=SC1091
. "${SCRIPT_DIR}/test-credentials.env"

# Call the copy-deployment.sh script to build and copy the NAR file
echo "Calling copy-deployment.sh to build and copy the NAR file..."
"${SCRIPT_DIR}/copy-deployment.sh"

# Use the new start script
echo "Starting NiFi environment..."
"${SCRIPT_DIR}/start-nifi.sh"
echo ""
echo "Keycloak realm: oauth_integration_tests"
echo "Test user: ${TEST_USER_NAME}, password: ${TEST_USER_PASSWORD}"
echo "Test client: test_client (public client, no secret)"
