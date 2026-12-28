#!/bin/bash

# Script to stop the NiFi and Keycloak test containers

# Define paths
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

# Navigate to the Docker directory
cd "${SCRIPT_DIR}"

# Stop the Docker containers and remove their volumes. A new container never uses the
# volumes of a removed one, so they would only take up space.
echo "Stopping NiFi and Keycloak test containers..."
docker compose down -v

echo "NiFi and Keycloak test containers stopped."
