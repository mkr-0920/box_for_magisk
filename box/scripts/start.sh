#!/system/bin/sh

scripts_dir="${0%/*}"
file_settings="/data/adb/box/settings.ini"
moddir="/data/adb/modules/box_for_root"
mkdir -p /data/adb/box/run/ || exit 1
. "${scripts_dir}/box.policy" || exit 1

busybox="/data/adb/magisk/busybox"
[ -f "/data/adb/ksu/bin/busybox" ] && busybox="/data/adb/ksu/bin/busybox"
[ -f "/data/adb/ap/bin/busybox" ] && busybox="/data/adb/ap/bin/busybox"

start_network_watchers() {
  if [ -e /data/misc/net/rt_tables ]; then
    "$busybox" inotifyd "${scripts_dir}/ctr.inotify" /data/misc/net/rt_tables >/dev/null 2>&1 &
  fi
  if [ -d /data/misc/net ]; then
    "$busybox" inotifyd "${scripts_dir}/net.inotify" /data/misc/net >/dev/null 2>&1 &
  fi
}

# Listeners remain available for subsequent manual starts even when autostart is off.
boot_start() {
  local value
  if ! box_policy_module_enabled "$moddir"; then
    echo "Module disabled or pending removal; boot startup skipped"
    return 0
  fi
  # auto_start controls the proxy, never the control plane or its scheduler.
  "$scripts_dir/box.api" daemon-start || return 1
  # Recover an interrupted start even when the user has disabled autostart.
  if [ -f /data/adb/box/run/preparing.json ] && ! box_policy_running; then
    "$scripts_dir/box.tool" service stop || return 1
  fi
  value=$(box_policy_get auto_start) || return 1
  if [ "$value" != true ]; then
    echo "auto_start=false; boot startup skipped"
    return 0
  fi
  /system/bin/sh -n "$file_settings" 2>/data/adb/box/run/settings_err.log || return 1
  while [ ! -f /data/system/packages.xml ]; do sleep 1; done
  box_policy_can_start "$moddir" || { echo "Startup preference changed; boot startup skipped"; return 0; }
  if box_policy_running; then
    echo "Service already running; boot startup skipped"
    return 0
  fi
  "$scripts_dir/box.tool" service start
}

box_policy_detach_launcher || exit 1
box_policy_stop_watchers "$busybox" "$scripts_dir"
"$busybox" inotifyd "${scripts_dir}/box.inotify" "${moddir}" >/dev/null 2>&1 &
# Observe disable/removal during startup, but don't race a second start
# from a network event while the boot request is still being processed.
boot_start
boot_result=$?
start_network_watchers
exit "$boot_result"
