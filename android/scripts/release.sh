#!/usr/bin/env bash
# Все релизные операции: секреты из Infisical (mobile-secrets/msec) → bundle exec fastlane.
#   android/scripts/release.sh android deploy track:internal dry_run:true
set -euo pipefail
cd "$(dirname "$0")/.."
MSEC=${MSEC:-$(command -v msec || echo "$HOME/dev/mobile-secrets/bin/msec")}
[ -x "$MSEC" ] || { echo "нет msec: git clone … ~/dev/mobile-secrets (см. AGENTS.md)" >&2; exit 1; }
exec "$MSEC" run routermanager -- bundle exec fastlane "$@"
