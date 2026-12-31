#!/bin/sh
# Host-side routing test. Replace the Android root and capture the API boundary.
set -eu
tmp=$(mktemp -d "${TMPDIR:-/tmp}/box-lifecycle.XXXXXXXX")
trap 'case "$tmp" in /*/box-lifecycle.????????) rm -rf -- "$tmp";; esac' EXIT
src=$(dirname "$0")/../box/scripts
box="$tmp/data/adb/box"
scripts="$box/scripts"
module="$tmp/data/adb/modules/box_for_root"
mkdir -p "$scripts" "$module" "$tmp/data/system"
touch "$tmp/data/system/packages.xml"
for name in box.policy box.tool box.inotify start.sh; do
  sed -e 's/\r$//' -e 's|/system/bin/sh|/bin/bash|g' \
      -e 's|^busybox=.*|busybox=/bin/true|' \
      -e "s|/data/|$tmp/data/|g" "$src/$name" > "$scripts/$name"
done
# No real inotifyd, manager, or app group on the host.
echo 'box_policy_detach_launcher() { :; }' >> "$scripts/box.policy"
export trace="$tmp/requests"
cat > "$scripts/box.api" <<'EOF'
#!/bin/sh
if [ "$1" = service ]; then
  printf '%s' "$2" | base64 -d >> "$trace"
  echo >> "$trace"
else
  echo "$1" >> "$trace"
  if [ "$1" = "${fail:-}" ]; then exit 7; fi
fi
EOF
chmod +x "$scripts"/*

expect() {
  printf '%s\n' "$@" > "$tmp/expected"
  diff -u "$tmp/expected" "$trace"
  : > "$trace"
}
start='{"action":"start"}'
stop='{"action":"stop"}'
echo 'auto_start=false' > "$box/settings.ini"
"$scripts/start.sh"
expect daemon-start
echo 'auto_start=true' > "$box/settings.ini"
"$scripts/start.sh"
expect daemon-start "$start"
touch "$module/disable"
"$scripts/start.sh"
test ! -s "$trace"
"$scripts/box.inotify" n "$module" disable
expect daemon-stop "$stop"
if fail=daemon-stop "$scripts/box.inotify" n "$module" disable; then
  echo 'Daemon-stop failure was ignored' >&2
  exit 1
else
  test "$?" = 7
fi
expect daemon-stop "$stop"
rm "$module/disable"
printf 'auto_start=true\nmanager_service_control=false\n' > "$box/settings.ini"
"$scripts/box.inotify" d "$module" disable
expect daemon-start
printf 'auto_start=false\nmanager_service_control=true\n' > "$box/settings.ini"
"$scripts/box.inotify" d "$module" disable
expect daemon-start "$start"
echo 'broken=(' > "$box/settings.ini"
touch "$module/remove"
"$scripts/box.inotify" n "$module" remove
expect daemon-stop "$stop"
rm "$module/remove"
"$scripts/box.tool" service restart
expect '{"action":"restart"}'
echo 'Daemon lifecycle routing passed.'
