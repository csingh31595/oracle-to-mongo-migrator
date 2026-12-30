#!/usr/bin/env bash
# Runs the tests against a throwaway single-node MongoDB replica set in Docker.
set -euo pipefail
cd "$(dirname "$0")"

NAME="plsql-verify-$$"
PORT="${MONGO_PORT:-27099}"

docker run -d --rm --name "$NAME" -p "127.0.0.1:$PORT:27017" mongo:7 --replSet rs0 --bind_ip_all --setParameter enableTestCommands=1 >/dev/null
trap 'docker stop "$NAME" >/dev/null' EXIT

mongo_eval() { docker exec "$NAME" mongosh --quiet --eval "$1"; }
wait_for() {
  for _ in $(seq 1 60); do
    if [ "$(mongo_eval "$1" 2>/dev/null)" = "true" ]; then return 0; fi
    sleep 1
  done
  echo "MongoDB did not become ready" >&2
  return 1
}

wait_for 'db.adminCommand("ping").ok === 1'
mongo_eval 'rs.initiate({_id: "rs0", members: [{_id: 0, host: "localhost:27017"}]})' >/dev/null
wait_for 'db.hello().isWritablePrimary'

MONGODB_URI="mongodb://localhost:$PORT/?directConnection=true" mvn -B -q test
