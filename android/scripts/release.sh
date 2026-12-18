#!/usr/bin/env bash
# Все релизные операции: секреты из Infisical (mobile-secrets/msec) → bundle exec fastlane.
#   android/scripts/release.sh android deploy track:internal dry_run:true
set -euo pipefail
cd "$(dirname "$0")/.."
MSEC=${MSEC:-$(command -v msec || echo "$HOME/dev/mobile-secrets/bin/msec")}
[ -x "$MSEC" ] || { echo "нет msec: git clone … ~/dev/mobile-secrets (см. AGENTS.md)" >&2; exit 1; }
# Белый список аргументов: [платформа] lane [key:value …] и больше ничего. Всё прочее fastlane понял бы не так,
# как написано, и "dry run" стал бы настоящей публикацией: dry_run=true, dry_run, foo он МОЛЧА игнорирует;
# --env dry_run:true съедает dry_run:true как значение своей опции; повтор ключа схлопывает до последнего значения;
# dryRun:true / dryrun:true передаёт в lane как посторонний ключ.
die() { echo "release.sh: $*" >&2; exit 2; }
check_args() {
  local LC_ALL=C a key norm i=0 seen=" "
  local word='^[a-z][a-z0-9_]*$' pair='^[a-z][a-z0-9_]*:'
  [ $# -ge 1 ] || die "укажите lane: scripts/release.sh [платформа] <lane> [key:value …]"
  # подкоманды fastlane, исполняющие действия в обход lanes (и их проверок dry_run), запрещены
  case "$1" in run|action|actions|init|new_action|new_plugin|add_plugin|install_plugins|update_plugins|update_fastlane|trigger|socket_server|env)
    die "подкоманда fastlane '$1' через release.sh недоступна: только [платформа] lane key:value" ;; esac
  # после платформы обязателен lane: иначе fastlane запустится с секретами и спросит lane интерактивно
  case "$1" in ios|android) [[ ${2:-} =~ $word ]] || die "после '$1' укажите lane: scripts/release.sh $1 <lane> [key:value …]" ;; esac
  for a in "$@"; do
    i=$((i+1))
    # опции fastlane (--env, --verbose, --troubleshoot …) через release.sh не передаются
    case "$a" in -*) die "опции ('$a') не поддерживаются: только [платформа] lane key:value" ;; esac
    # любое написание dry run, кроме точного dry_run:…  (dry_run=true, dry_run, dryrun:…, dryRun:…, dry-run:…)
    norm=$(printf '%s' "$a" | LC_ALL=C tr -cd 'A-Za-z0-9' | LC_ALL=C tr 'A-Z' 'a-z')
    case "$a" in
      dry_run:*) ;;
      *) case "$norm" in *dryrun*) die "неверная запись '$a': только dry_run:true / dry_run:false" ;; esac ;;
    esac
    if [[ $a =~ $pair ]]; then          # key:value: не первым аргументом, каждый ключ один раз
      [ "$i" -ge 2 ] || die "первым идёт платформа или lane, а не '$a'"
      key=${a%%:*}
      case "$seen" in *" $key "*) die "ключ '$key:' указан повторно: оставьте один" ;; esac
      seen="$seen$key "
    elif [[ $a =~ $word ]]; then        # слово: платформа / lane, только на местах 1–2
      [ "$i" -le 2 ] || die "аргумент '$a' не в форме key:value (fastlane его проигнорирует)"
    else
      die "недопустимый аргумент '$a': платформа и lane пишутся [a-z0-9_], опции как key:value"
    fi
  done
}
check_args "$@"
exec "$MSEC" run routermanager -- bundle exec fastlane "$@"
