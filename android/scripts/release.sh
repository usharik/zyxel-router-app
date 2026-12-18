#!/usr/bin/env bash
# Все релизные операции: секреты из Infisical (mobile-secrets/msec) → bundle exec fastlane.
#   android/scripts/release.sh android deploy track:internal dry_run:true
set -euo pipefail
cd "$(dirname "$0")/.."
MSEC=${MSEC:-$(command -v msec || echo "$HOME/dev/mobile-secrets/bin/msec")}
[ -x "$MSEC" ] || { echo "нет msec: git clone … ~/dev/mobile-secrets (см. AGENTS.md)" >&2; exit 1; }
# fastlane понимает только key:value и МОЛЧА игнорирует прочие аргументы (dry_run=true, dry_run, --dry-run):
# такой "dry run" стал бы настоящей публикацией. Повтор dry_run:… он схлопывает до последнего значения.
n=0; i=0
for a in "$@"; do
  i=$((i+1))
  case "$a" in
    dry_run:*) n=$((n+1)) ;;
    *dry_run*|*dry-run*) echo "неверная запись '$a': только dry_run:true / dry_run:false" >&2; exit 2 ;;
  esac
  # первые два аргумента — платформа и lane (или одна lane/команда fastlane); дальше только key:value
  [ "$i" -le 2 ] || case "$a" in [a-z_]*:*) ;; *) echo "аргумент '$a' не в форме key:value — fastlane его проигнорирует" >&2; exit 2 ;; esac
done
[ "$n" -le 1 ] || { echo "dry_run указан $n раз — оставьте один" >&2; exit 2; }
exec "$MSEC" run routermanager -- bundle exec fastlane "$@"
