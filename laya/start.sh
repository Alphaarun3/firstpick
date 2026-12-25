#!/usr/bin/env bash
# Build (first time) and start Laya on http://127.0.0.1:8900/v1/systemone.
# Bound to localhost only. A random API key is made once and kept in ~/.config/firstpick/laya.env;
# paste it into FirstPick settings -> "Laya API key".
set -euo pipefail
cd "$(dirname "$0")"
ENV_FILE="$HOME/.config/firstpick/laya.env"
if [ ! -f "$ENV_FILE" ]; then
  mkdir -p "$(dirname "$ENV_FILE")"
  umask 077
  echo "LAYA_API_KEY=$(head -c 24 /dev/urandom | base64 | tr -d '/+=')" > "$ENV_FILE"
fi
docker image inspect firstpick-laya >/dev/null 2>&1 || docker build -t firstpick-laya .
docker rm -f firstpick-laya >/dev/null 2>&1 || true
docker run -d --name firstpick-laya --restart unless-stopped \
  -p 127.0.0.1:8900:8900 --env-file "$ENV_FILE" \
  -v firstpick-laya-cache:/home/laya/.cache/huggingface firstpick-laya >/dev/null
echo "Laya starting on http://127.0.0.1:8900/v1/systemone (first start downloads the weights)."
echo "API key is in $ENV_FILE"
