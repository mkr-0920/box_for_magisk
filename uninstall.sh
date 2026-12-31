#!/system/bin/sh

box_data_dir="/data/adb/box"
scripts_dir="$box_data_dir/scripts"

if [ -f "$scripts_dir/box.policy" ]; then
  export PATH="/data/adb/magisk:/data/adb/ksu/bin:/data/adb/ap/bin:$PATH:/system/bin"
  . "$scripts_dir/box.policy" || exit 1
  box_policy_stop_watchers busybox "$scripts_dir"
  # Don't delete a running backend's locks or queue. Quiesce also waits for
  # in-flight workers to stop before any files are removed.
  "$scripts_dir/box.api" quiesce || exit 1
  "$scripts_dir/box.tool" service stop || exit 1
fi

rm_data() {
  if [ ! -d "${box_data_dir}" ]; then
    exit 1
  else
    rm -rf "${box_data_dir}"
  fi
  
  if [ -f "/data/adb/ksu/service.d/box_service.sh" ]; then
    rm -rf "/data/adb/ksu/service.d/box_service.sh"
  fi

  if [ -f "/data/adb/service.d/box_service.sh" ]; then
    rm -rf "/data/adb/service.d/box_service.sh"
  fi

}

rm_data
