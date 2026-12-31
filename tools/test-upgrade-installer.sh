#!/bin/sh
# Exercise the installer's quiesce/rollback branch without a phone.
set -eu
tmp=$(mktemp -d "${TMPDIR:-/tmp}/box-upgrade-installer.XXXXXXXX")
trap 'case "$tmp" in /*/box-upgrade-installer.????????) rm -rf -- "$tmp";; esac' EXIT
sed -n '/^pause_box_for_upgrade() {/,/^}/p' "$(dirname "$0")/../customize.sh" | sed 's/\r$//' > "$tmp/pause"
export trace="$tmp/trace" marker="$tmp/box/run/manager-suspended.json"
mkdir -p "$tmp/box/run" "$tmp/box/scripts"
cat > "$tmp/box/scripts/box.api" <<'EOF'
#!/bin/sh
echo "$1" >> "$trace"
case "$1" in
  quiesce)
    if [ "$mode" = concurrent ]; then
      echo '{"reason":"module-upgrade","protocol":2}' > "$marker"
      echo '{"ok":false,"error":{"code":"BUSY"}}'
      exit 1
    fi
    echo '{"reason":"module-upgrade"}' > "$marker"
    if [ "$mode" = normal ] || [ -e "$marker.recovered" ]; then
      echo '{"ok":true}'
    else
      echo '{"ok":false,"error":{"code":"BUSY"}}'
      exit 1
    fi
    ;;
  resume) rm -f "$marker" ;;
  *) exit 9 ;;
esac
EOF
chmod +x "$tmp/box/scripts/box.api"
ui_print() { echo "$*"; }
abort() { echo "$*"; exit 1; }
timeout() {
  shift
  if [ "$1" = /system/bin/app_process ]; then
    echo "attempt-compatible-recovery" >> "$trace"
    [ "$mode" = legacy ] || return 1
    touch "$marker.recovered"
  else
    "$@"
  fi
}
. "$tmp/pause"

expect() {
  printf '%s\n' "$@" > "$tmp/expected"
  diff -u "$tmp/expected" "$trace"
  : > "$trace"
}
export mode=normal
pause_box_for_upgrade "$tmp/box" unused.dex > "$tmp/output"
expect quiesce
[ -s "$marker" ]
rm -f "$marker"

mode=legacy
pause_box_for_upgrade "$tmp/box" unused.dex > "$tmp/output"
expect quiesce attempt-compatible-recovery quiesce
[ -s "$marker" ]
rm -f "$marker" "$marker.recovered"

mode=busy
if (pause_box_for_upgrade "$tmp/box" unused.dex) > "$tmp/output"; then
  echo 'Upgrade proceeded while worker could not be recovered' >&2
  exit 1
fi
expect quiesce attempt-compatible-recovery resume
[ ! -e "$marker" ]
grep -q '配置未迁移' "$tmp/output"
! grep -q '"error"' "$tmp/output"

mode=concurrent
if (pause_box_for_upgrade "$tmp/box" unused.dex) > "$tmp/output"; then
  echo 'Upgrade proceeded while another installer held the pause' >&2
  exit 1
fi
expect quiesce
grep -q '"protocol":2' "$marker"
echo 'Upgrade installer quiesce and legacy retry branches passed.'
