#!/bin/sh
# 本地回归：替换系统包查询，直接执行生产包事件处理器。
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
. "$ROOT/ports/srx-r/assets/zygisk_module/service.d/config_events.sh"

test_dir=$(mktemp -d)
trap 'rm -rf "$test_dir"' EXIT
CONFIG_DIR="$test_dir/config"
LOGS_DIR="$test_dir/logs"
APPS_CONFIG_DIR="$CONFIG_DIR/apps"
AUTO_NEW_APPS_BASELINE_FILE="$CONFIG_DIR/auto_new_apps_baseline"
mkdir -p "$APPS_CONFIG_DIR" "$LOGS_DIR"

refresh_uid_map() { :; }
log() { :; }
log_hot_reload_packages_from_file() { cat "$1" >> "$LOGS_DIR/changed"; }
dumpsys() { printf '  firstInstallTime=fixture\n'; }
cmd() {
  [ "$1 $2 $3" = 'package list packages' ] || return 1
  shift 3
  [ "$1" = '--user' ] || return 1
  local test_user="$2"
  shift 2
  [ "$1" = '-3' ] || return 1
  shift
  local with_uid=0
  if [ "$1" = '-U' ]; then with_uid=1; shift; fi
  case "$1" in com.test.system) return 0 ;; esac
  printf 'package:%s' "$1"
  if [ "$with_uid" = 1 ]; then printf ' uid:%s' "$((test_user * 100000 + 10001))"; fi
  printf '\n'
}

added() { handle_package_event_line "srx-package-event-v1|added|$1|$2|$3|$4|123"; }

added 0 10001 0 com.test.disabled
[ ! -e "$APPS_CONFIG_DIR/com.test.disabled.json" ]
printf '%s\n' '{"unrelated":{"auto_enable_redirect_for_new_apps":true}}' > "$CONFIG_DIR/global.json"
added 0 10001 0 com.test.nested
[ ! -e "$APPS_CONFIG_DIR/com.test.nested.json" ]
printf '%s\n' '{"auto_enable_redirect_for_new_apps":true}' > "$CONFIG_DIR/global.json"
added 0 10001 0 com.test.disabled
[ ! -e "$APPS_CONFIG_DIR/com.test.disabled.json" ]

added 10 1010001 0 com.test.new
added 10 1010001 0 com.test.new
added 10 1010001 1 com.test.update
added 10 1010001 0 com.test.system
added 10 1010001 0 com.storage.redirect.x.debug
added 10 10001 0 com.test.wronguid
added '' 1010001 0 com.test.unknownuser

printf '%s\n' '{"users":{"0":{"enabled":true},"10":{"enabled":false}}}' > "$APPS_CONFIG_DIR/com.test.existing.json"
cp "$APPS_CONFIG_DIR/com.test.existing.json" "$test_dir/original"
touch "$APPS_CONFIG_DIR/com.test.existing.json.uninstall_disabled"
added 10 1010001 0 com.test.existing
cmp "$test_dir/original" "$APPS_CONFIG_DIR/com.test.existing.json"
printf '%s\n' '{"meta":{"unknown":[1,2]},"users":{"0":{"enabled":false,"allowed_real_paths":["/example"]}}}' \
  > "$APPS_CONFIG_DIR/com.test.otheruser.json"
added 10 1010001 0 com.test.otheruser
printf '%s\n' '{"users":{}}' > "$APPS_CONFIG_DIR/com.test.empty.json"
added 10 1010001 0 com.test.empty
printf '%s\n' '{"enabled":false}' > "$APPS_CONFIG_DIR/com.test.legacy.json"
added 10 1010001 0 com.test.legacy

printf '%s\n' '{"auto_enable_redirect_for_new_apps":true,"auto_enable_new_apps_template_id":"fixture"}' \
  > "$CONFIG_DIR/global.json"
printf '%s\n' '{"templates":[{"id":"fixture","config":{"users":{"0":{"enabled":false,"allowed_real_paths":["/template"]}}}}]}' \
  > "$CONFIG_DIR/templates.json"
added 10 1010001 0 com.test.template
printf '%s\n' '{"templates":[]}' > "$CONFIG_DIR/templates.json"
added 10 1010001 0 com.test.missingtemplate

python3 - "$APPS_CONFIG_DIR" "$LOGS_DIR/changed" <<'PY'
import json
from pathlib import Path
import sys

apps = Path(sys.argv[1])
configs = {p.stem: json.loads(p.read_text()) for p in apps.glob('*.json')}
enabled = {'enabled': True}
assert configs == {
    'com.test.new': {'users': {'10': enabled}},
    'com.test.existing': {'users': {'0': enabled, '10': {'enabled': False}}},
    'com.test.otheruser': {'meta': {'unknown': [1, 2]}, 'users': {
        '0': {'enabled': False, 'allowed_real_paths': ['/example']}, '10': enabled}},
    'com.test.empty': {'users': {'10': enabled}},
    'com.test.legacy': {'enabled': False},
    'com.test.template': {'users': {'10': {'enabled': True, 'allowed_real_paths': ['/template']}}},
}, configs
assert Path(sys.argv[2]).read_text().splitlines() == [
    'com.test.new', 'com.test.otheruser', 'com.test.empty', 'com.test.template']
PY
printf '%s\n' 'SRX-R auto redirect fixtures passed'
