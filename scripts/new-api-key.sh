#!/usr/bin/env bash
# Prints a new random API key (sg_ + 64 hex chars). Put it in your git-ignored .env as DEV_API_KEY;
# the app stores only its SHA-256. Never commit or paste the key anywhere public.
set -euo pipefail
echo "sg_$(openssl rand -hex 32)"
