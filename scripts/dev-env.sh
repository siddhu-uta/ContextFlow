#!/usr/bin/env bash
# Creates .env with a random signing secret. In an existing .env it only replaces
# a JWT_SECRET that the services would refuse; everything else stays as it is.
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077

usable() { # same rules as JwtSecretPolicy in the services
  case "$1" in
    "contextflow-dev-secret-key-must-be-at-least-32-chars-long!!" | \
    "replace-me-with-a-strong-random-secret-at-least-32-chars") return 1 ;;
  esac
  [[ ${#1} -ge 32 ]]
}

created=""
if [[ ! -e .env ]]; then
  cp .env.example .env
  created=yes
fi

current="$(sed -n 's/^JWT_SECRET=//p' .env | tail -n 1 | tr -d "\"'\r")"
if usable "$current"; then
  echo ".env already has a usable JWT_SECRET, leaving it alone."
  exit 0
fi

rest="$(grep -v '^JWT_SECRET=' .env || true)"
printf 'JWT_SECRET=%s\n%s\n' "$(openssl rand -hex 32)" "$rest" > .env
if [[ -n "$created" ]]; then
  echo "Created .env with a new JWT_SECRET."
else
  echo "Replaced the missing or unsafe JWT_SECRET in .env. Nothing else was changed."
fi
