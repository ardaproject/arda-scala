#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
VAIRE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$VAIRE_DIR/.." && pwd)"
COMPOSE_DIR="$REPO_ROOT/vaire/docker/spark-cluster"

echo "--- Stopping Spark cluster ---"
docker compose -f "$COMPOSE_DIR/docker-compose.yml" down

echo "--- Spark cluster stopped ---"
