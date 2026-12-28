#!/bin/bash

# Script to start and wait for Keycloak to be ready
# Based on cui-jwt project's reliable Keycloak startup approach

set -e

# Define script and project directories
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

# Single definition site for the test credentials this script reports.
# shellcheck source=test-credentials.env disable=SC1091
. "${SCRIPT_DIR}/test-credentials.env"

# Change to the script directory to ensure docker-compose finds the yaml file
cd "$SCRIPT_DIR"

# Function to check if Keycloak is healthy
check_keycloak_health() {
    # Check the health/ready endpoint on the management port (HTTPS, self-signed cert)
    curl -k -f -s https://localhost:9086/health/ready > /dev/null 2>&1
}

# Function to check if Keycloak uses the certificate of this checkout.
# Keycloak reads the file when it starts. After a renewal, a running Keycloak still has the
# old certificate, which a new NiFi container and the tests do not trust.
uses_current_certificate() {
    curl -s -o /dev/null --cacert certificates/localhost.crt https://localhost:9085/
}

# Function to wait for Keycloak with improved instrumentation
wait_for_keycloak() {
    local max_attempts=60
    local attempt=1
    
    echo "⏳ Waiting for Keycloak to be ready..."
    echo "  Checking: https://localhost:9086/health/ready"
    
    while [ $attempt -le $max_attempts ]; do
        if check_keycloak_health; then
            echo "✅ Keycloak is ready! (took $attempt seconds)"
            return 0
        fi
        
        # Provide feedback every 5 attempts
        if [ $((attempt % 5)) -eq 0 ]; then
            echo "⏳ Still waiting for Keycloak... (attempt $attempt/$max_attempts)"
            
            # Check if container is running
            if ! docker compose ps keycloak | grep -q "Up"; then
                echo "⚠️  Keycloak container is not running!"
                docker compose ps keycloak
                return 1
            fi
        fi
        
        sleep 1
        attempt=$((attempt + 1))
    done
    
    # Timeout reached
    echo "❌ Keycloak failed to start within $max_attempts seconds"
    echo ""
    echo "=== Container Status ==="
    docker compose ps keycloak
    echo ""
    echo "=== Recent Keycloak Logs ==="
    docker compose logs --tail=50 keycloak
    echo ""
    echo "=== System Resources ==="
    docker stats --no-stream || true
    
    return 1
}

# Main execution
main() {
    ./maintenance/verify-certificates.sh

    echo "🔑 Starting Keycloak..."
    echo "  HTTPS: https://localhost:9085"
    echo "  Health: https://localhost:9086/health"
    
    # Check if Keycloak is already running
    if check_keycloak_health; then
        if uses_current_certificate; then
            echo "✅ Keycloak is already running and healthy!"
            return 0
        fi
        echo "🔁 Keycloak still uses an old certificate, replacing the container..."
        docker compose up -d --force-recreate keycloak
    # Start Keycloak if not running
    elif ! docker compose ps keycloak 2>/dev/null | grep -q "Up"; then
        echo "🐳 Starting Keycloak container..."
        docker compose up -d keycloak
    else
        echo "ℹ️  Keycloak container is running but not healthy yet"
    fi
    
    # Wait for Keycloak to be ready
    if wait_for_keycloak; then
        echo ""
        echo "🎉 Keycloak is ready for use!"
        echo "  Realm: oauth_integration_tests"
        echo "  Admin: ${KC_BOOTSTRAP_ADMIN_USERNAME}/${KC_BOOTSTRAP_ADMIN_PASSWORD}"
        echo "  Test user: ${TEST_USER_NAME}/${TEST_USER_PASSWORD}"
        echo "  Test client: test_client (public client, no secret)"
        return 0
    else
        echo ""
        echo "💡 Troubleshooting tips:"
        echo "  1. Check if ports 9085, 9086 are already in use"
        echo "  2. Ensure sufficient memory is available (Keycloak needs ~512MB)"
        echo "  3. Try: docker compose down keycloak && docker compose up -d keycloak"
        echo "  4. Check full logs: docker compose logs keycloak"
        return 1
    fi
}

# Run main function
main "$@"