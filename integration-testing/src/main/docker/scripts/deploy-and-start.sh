#!/bin/bash

# Single entry-point for all pre-integration-test work:
#   0. Check the TLS certificate
#   1. Create deploy directory
#   2. Build + copy NAR via copy-deployment.sh
#   3. Start containers with docker compose
#   4. Wait for readiness via wait-for-containers.sh
#
# Environment variables:
#   PROJECT_ROOT — root of the multi-module Maven project
#                  (defaults to DOCKER_DIR/../../../../)

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DOCKER_DIR="${SCRIPT_DIR}/.."
PROJECT_ROOT="${PROJECT_ROOT:-$(cd "${DOCKER_DIR}/../../../.." && pwd)}"

cd "${DOCKER_DIR}"

# Step 0: Check the TLS certificate, before the build that takes minutes
bash "${DOCKER_DIR}/maintenance/verify-certificates.sh"

# Step 1: Create deploy directory
echo "Creating deploy directory..."
mkdir -p "${PROJECT_ROOT}/target/nifi-deploy"

# Step 1b: Stop any existing containers (idempotent — safe if nothing is running)
echo "Stopping any existing containers..."
docker compose down -v 2>/dev/null || true

# Step 2: Build and copy NAR
# --skip-build skips the nested Maven build only when both NAR files already
# exist. The integration-test lanes do not build the NAR modules in their
# reactor, so on a clean checkout the nested build runs here.
echo "Building and deploying NAR files..."
bash "${DOCKER_DIR}/copy-deployment.sh" --skip-build

# Step 3: Start containers
# NOTE: flow.json uses CUIOSS_PLACEHOLDER_VERSION for cuioss bundle versions.
# NiFi 2.x resolves bundles by processor type — when only one version of a NAR
# is installed, it is automatically selected regardless of the version in flow.json.
echo "Starting Docker containers..."
docker compose up -d --build

# Step 4: Wait for readiness
echo "Waiting for containers to become healthy..."
bash "${SCRIPT_DIR}/wait-for-containers.sh"
