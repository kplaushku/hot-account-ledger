#!/bin/sh
set -eu
cd "$(dirname "$0")"
trap 'docker compose down --volumes' EXIT
docker compose run --build --rm bench
