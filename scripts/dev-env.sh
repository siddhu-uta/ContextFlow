#!/usr/bin/env bash
# Creates .env with a random signing secret. Never overwrites an existing .env.
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ -e .env ]]; then
  echo ".env already exists, leaving it alone."
  exit 0
fi

secret="$(openssl rand -hex 32)"
umask 077
sed "s/^JWT_SECRET=.*/JWT_SECRET=${secret}/" .env.example > .env
echo "Created .env with a new JWT_SECRET."
