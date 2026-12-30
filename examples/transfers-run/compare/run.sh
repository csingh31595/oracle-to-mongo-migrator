#!/usr/bin/env bash
# Runs the PL/SQL on Oracle and the Java on MongoDB with the same data, and
# compares the results. Both databases are temporary Docker containers.
# Usage: ./run.sh [directory holding ProcessStockTransfers.java]
set -euo pipefail
JOB_SRC="${1:+$(cd "$1" && pwd)}"
cd "$(dirname "$0")"

MONGO="plsql-compare-mongo-$$"
ORACLE="plsql-compare-oracle-$$"
MONGO_PORT="${MONGO_PORT:-27098}"
ORACLE_PORT="${ORACLE_PORT:-15219}"
PASSWORD="Tmp$(openssl rand -hex 8)"

cleanup() { docker stop "$MONGO" "$ORACLE" >/dev/null 2>&1 || true; }
trap cleanup EXIT

docker run -d --rm --name "$MONGO" -p "127.0.0.1:$MONGO_PORT:27017" mongo:7 --replSet rs0 --bind_ip_all >/dev/null
docker run -d --rm --name "$ORACLE" -p "127.0.0.1:$ORACLE_PORT:1521" \
  -e ORACLE_PASSWORD="$PASSWORD" -e APP_USER=compare -e APP_USER_PASSWORD="$PASSWORD" \
  gvenzl/oracle-free:23-slim-faststart >/dev/null

mongo_eval() { docker exec "$MONGO" mongosh --quiet --eval "$1"; }
wait_for() {
  for _ in $(seq 1 180); do
    if "$@" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  echo "Timed out waiting for: $*" >&2
  return 1
}
mongo_up() { [ "$(mongo_eval 'db.adminCommand("ping").ok === 1')" = "true" ]; }
mongo_primary() { [ "$(mongo_eval 'db.hello().isWritablePrimary')" = "true" ]; }
oracle_up() { docker logs "$ORACLE" 2>&1 | grep -q "DATABASE IS READY TO USE"; }

wait_for mongo_up
mongo_eval 'rs.initiate({_id: "rs0", members: [{_id: 0, host: "localhost:27017"}]})' >/dev/null
wait_for mongo_primary
wait_for oracle_up

MONGODB_URI="mongodb://localhost:$MONGO_PORT/?directConnection=true" \
ORACLE_URL="jdbc:oracle:thin:@//localhost:$ORACLE_PORT/FREEPDB1" \
ORACLE_PASSWORD="$PASSWORD" \
  mvn -B -q clean test ${JOB_SRC:+-Djob.src="$JOB_SRC"}
