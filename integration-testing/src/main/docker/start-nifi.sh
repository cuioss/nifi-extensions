#!/bin/bash

# Start NiFi HTTPS instance for testing and MCP Playwright
set -e

echo "Starting NiFi HTTPS instance on port 9095..."

# Define script directory
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

# Change to the script directory to ensure docker-compose finds the yaml file
cd "$SCRIPT_DIR"

# First ensure Keycloak is ready
if ! "${SCRIPT_DIR}/start-keycloak.sh"; then
    echo "Failed to start Keycloak. Aborting NiFi startup."
    exit 1
fi

# Now start NiFi, always in a new container.
# The NiFi version, the flow, the settings in nifi/conf and the certificate are part of the
# image, so the image is built first. What has not changed comes from Docker's cache.
# The old container is removed together with its volumes. Otherwise Compose gives them to
# the new container, which then still has the old flow and the old settings.
echo ""
echo "Building the NiFi image..."
docker compose build nifi
echo "Starting a new NiFi container with the flow and the settings of this checkout..."
docker compose rm --stop --force --volumes nifi
docker compose up -d nifi

echo "NiFi will be available at: https://localhost:9095/nifi"
echo "Keycloak HTTPS will be available at: https://localhost:9085"

# Wait for NiFi health + start all processors
if ! "${SCRIPT_DIR}/wait-and-start-processors.sh"; then
    echo "NiFi failed to start"
    echo "=== Container Status ==="
    docker compose ps
    echo "=== NiFi Logs ==="
    docker compose logs --tail=50 nifi
    exit 1
fi

echo ""
echo "Access NiFi at: https://localhost:9095/nifi"
echo "Keycloak HTTPS: https://localhost:9085"
