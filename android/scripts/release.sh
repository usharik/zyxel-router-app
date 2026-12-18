#!/usr/bin/env bash
# Все релизные операции: секреты из Infisical (mobile-secrets/msec) → bundle exec fastlane.
#   android/scripts/release.sh android deploy track:internal dry_run:true
set -euo pipefail
cd "$(dirname "$0")/.."
MSEC=${MSEC:-$(command -v msec || echo "$HOME/dev/mobile-secrets/bin/msec")}
[ -x "$MSEC" ] || { echo "нет msec: git clone … ~/dev/mobile-secrets (см. AGENTS.md)" >&2; exit 1; }
# повтор dry_run:… fastlane молча схлопывает до последнего значения → запрещаем
n=0; for a in "$@"; do case "$a" in dry_run:*|dry_run=*) n=$((n+1));; esac; done
[ "$n" -le 1 ] || { echo "dry_run указан $n раз — оставьте один" >&2; exit 2; }
exec "$MSEC" run routermanager -- bundle exec fastlane "$@"
