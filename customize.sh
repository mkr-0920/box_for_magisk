#!/system/bin/sh

# Script configuration variables
SKIPUNZIP=1
SKIPMOUNT=false
PROPFILE=true
POSTFSDATA=false
LATESTARTSERVICE=true

# Check installation conditions
if [ "$BOOTMODE" != true ]; then
  abort "-----------------------------------------------------------"
  ui_print "! Please install in Magisk/KernelSU/APatch Manager"
  ui_print "! Install from recovery is NOT supported"
  abort "-----------------------------------------------------------"
elif [ "$KSU" = true ] && [ "$KSU_VER_CODE" -lt 10670 ]; then
  abort "-----------------------------------------------------------"
  ui_print "! Please update your KernelSU and KernelSU Manager"
  abort "-----------------------------------------------------------"
fi

service_dir="/data/adb/service.d"
if [ "$KSU" = "true" ]; then
  ui_print "— KernelSU version: $KSU_VER ($KSU_VER_CODE)"
  [ "$KSU_VER_CODE" -lt 10683 ] && service_dir="/data/adb/ksu/service.d"
elif [ "$APATCH" = "true" ]; then
  APATCH_VER=$(cat "/data/adb/ap/version")
  ui_print "— APatch version: $APATCH_VER"
else
  ui_print "— Magisk version: $MAGISK_VER ($MAGISK_VER_CODE)"
fi

# Set up service directory and clean old installations
mkdir -p "${service_dir}"
if [ -d "/data/adb/modules/box_for_magisk" ]; then
  rm -rf "/data/adb/modules/box_for_magisk"
  ui_print "— Old module deleted."
fi

# Extract files and configure directories
ui_print "— Installing Box for Magisk/KernelSU/APatch"
unzip -o "$ZIPFILE" -x 'META-INF/*' -x 'webroot/*' -d "$MODPATH" >&2 || abort "! Module extraction failed."
[ -s "$MODPATH/box/tools/box-manager.dex" ] && [ -s "$MODPATH/box/scripts/box.network" ] ||
  abort "! Missing Box configuration or network backend."
if [ -f /data/adb/box/settings.ini ]; then
  /system/bin/sh -n /data/adb/box/settings.ini || abort "! Existing settings.ini has a syntax error."
fi
pause_box_for_upgrade() {
  local old_api="$1/scripts/box.api" dex="$2" marker="$1/run/manager-suspended.json" result
  [ ! -e "$marker" ] ||
    abort "! Box 仍处于上一次升级的暂停状态，未改动配置。请先完成或解除上一次暂停，再重试。"
  if result=$(timeout 55 "$old_api" quiesce 2>/dev/null); then
    return 0
  fi
  # Only the old daemon can still be waiting on a finished worker. The
  # installer helper verifies ownership, terminal state and write locks.
  case "$result" in
    *'"code":"BUSY"'*)
      if [ -f "$marker" ] && ! grep -q '"protocol"' "$marker" &&
        CLASSPATH="$dex" BOX_ROOT="$1" timeout 5 /system/bin/app_process /system/bin BoxUpgrade >/dev/null 2>&1 &&
        timeout 5 "$old_api" quiesce >/dev/null 2>&1; then
        return 0
      fi
      ;;
  esac
  if grep -Eq '"reason"[[:space:]]*:[[:space:]]*"module-upgrade"' "$marker" 2>/dev/null &&
    ! grep -q '"protocol"' "$marker"; then
    # Modern quiesce owns its marker and undoes its own failed pause.
    timeout 5 "$old_api" resume >/dev/null 2>&1 ||
      ui_print "! 未能解除本次安装的暂停状态，请重启后再试。"
  fi
  abort "! 旧版 Box 后台未能退出，配置未迁移。请重启后先不要提交订阅任务，再重试覆盖安装。"
}

if [ -f /data/adb/box/tools/box-manager.dex ]; then
  pause_box_for_upgrade /data/adb/box "$MODPATH/box/tools/box-manager.dex"
fi
if [ -d "/data/adb/box" ]; then
  if ! temp_bak=$(mktemp -d "/data/adb/box_backup.XXXXXXXXXX"); then
    if [ -f /data/adb/box/tools/box-manager.dex ]; then
      timeout 5 /data/adb/box/scripts/box.api resume >/dev/null 2>&1 ||
        ui_print "! 未能解除本次安装的暂停状态，请重启后再试。"
    fi
    abort "! 无法创建升级备份目录，配置未迁移。"
  fi
  ui_print "— Backup existing box data"
  temp_dir="${temp_bak}"
  mv /data/adb/box/* "${temp_dir}/" || abort "! Cannot back up Box. Check ${temp_dir}"
  # Keep incoming UI and network requests out until all files are restored.
  mkdir -p /data/adb/box/run || abort "! Cannot create Box runtime directory."
  echo '{"reason":"module-upgrade"}' > /data/adb/box/run/manager-suspended.json ||
    abort "! Cannot suspend Box for migration."
  mv "$MODPATH/box/"* /data/adb/box/ || abort "! Cannot deploy Box. Backup: ${temp_dir}"
  backup_box="true"
else
  mv "$MODPATH/box" /data/adb/
fi

# Directory creation and file extraction
ui_print "— Create directories..."
mkdir -p /data/adb/box/ /data/adb/box/run/ /data/adb/box/bin/xclash/
mkdir -p $MODPATH/system/bin

ui_print "— Extracting..."
ui_print "     ↳  uninstall.sh → $MODPATH"
ui_print "     ↳  box_service.sh → ${service_dir}"
ui_print "     ↳  sbfr → $MODPATH/system/bin"
unzip -j -o "$ZIPFILE" 'uninstall.sh' -d "$MODPATH" >&2
unzip -j -o "$ZIPFILE" 'box_service.sh' -d "${service_dir}" >&2
unzip -j -o "$ZIPFILE" 'sbfr' -d "$MODPATH/system/bin" >&2

# Set permissions
ui_print "— Setting permissions..."
set_perm_recursive $MODPATH 0 0 0755 0644
set_perm_recursive /data/adb/box/ 0 3005 0755 0644
set_perm_recursive /data/adb/box/scripts/ 0 3005 0755 0700
set_perm ${service_dir}/box_service.sh 0 0 0755
set_perm $MODPATH/uninstall.sh 0 0 0755
set_perm $MODPATH/system/bin/sbfr 0 0 0755

chmod ugo+x ${service_dir}/box_service.sh $MODPATH/uninstall.sh /data/adb/box/scripts/*

# Startup preferences survive upgrades even when the user skips other settings.
if [ "${backup_box}" = "true" ]; then
  if [ -f "${temp_dir}/settings.ini" ]; then
    cp -p "${temp_dir}/settings.ini" /data/adb/box/settings.ini || abort "! Could not preserve existing settings."
  fi
  . /data/adb/box/scripts/box.policy
  box_policy_migrate "${temp_dir}/settings.ini" "${temp_dir}/manual" /data/adb/box/settings.ini ||
    abort "! Could not preserve startup preferences; installation stopped."
  ui_print "— Startup preferences preserved (legacy manual mode migrated if present)."
fi

# The module ZIP is installed offline. Keep installed binaries on upgrade;
# install or update cores and optional tools explicitly after the module loads.
ui_print "— Existing cores will be kept. No downloads during installation."

# Restore backup configurations if present
if [ "${backup_box}" = "true" ]; then
  ui_print "— Restoring configurations..."
  for state_file in subscriptions.json profiles.json ctwap-dns.conf; do
    [ -f "${temp_dir}/${state_file}" ] && cp -p "${temp_dir}/${state_file}" "/data/adb/box/${state_file}"
  done
  for state_dir in subscriptions profiles backup; do
    [ -d "${temp_dir}/${state_dir}" ] && cp -rp "${temp_dir}/${state_dir}" /data/adb/box/
  done
  ui_print "     ↳  xray"
  ui_print "     ↳  hysteria"
  ui_print "     ↳  clash"
  ui_print "     ↳  sing-box"
  ui_print "     ↳  v2fly"
  restore_config() {
    config_dir="$1"
    # Include the active .box-runtime.yaml until the next validated startup.
    [ ! -d "${temp_dir}/${config_dir}" ] ||
      cp -rp "${temp_dir}/${config_dir}/." "/data/adb/box/${config_dir}/" ||
      abort "! Cannot restore ${config_dir}. Backup: ${temp_dir}"
  }
  for dir in clash xray v2fly sing-box hysteria; do
    restore_config "$dir"
  done

  restore_kernel() {
    kernel_name="$1"
    if [ ! -f "/data/adb/box/bin/$kernel_name" ] && [ -f "${temp_dir}/bin/${kernel_name}" ]; then
      ui_print "— Restoring kernel ${kernel_name}..."
      cp -p "${temp_dir}/bin/${kernel_name}" "/data/adb/box/bin/${kernel_name}" ||
        abort "! Cannot restore ${kernel_name}. Backup: ${temp_dir}"
    fi
  }

  for kernel in curl yq xray sing-box v2fly hysteria xclash/mihomo xclash/premium; do
    restore_kernel "$kernel"
  done

  ui_print "— Restoring..."
  ui_print "     ↳  *.logs"
  ui_print "     ↳  box.pid"
  ui_print "     ↳  uid.list"
  cp -rf "${temp_dir}/run/"* "/data/adb/box/run/"

  ui_print "— Restoring..."
  ui_print "     ↳  ap.list.cfg"
  ui_print "     ↳  crontab.cfg"
  ui_print "     ↳  package.list.cfg"
  cp -rf "${temp_dir}/ap.list.cfg" "/data/adb/box/ap.list.cfg"
  cp -rf "${temp_dir}/crontab.cfg" "/data/adb/box/crontab.cfg"
  cp -rf "${temp_dir}/package.list.cfg" "/data/adb/box/package.list.cfg"
  [ ! -f "${temp_dir}/gid.list.cfg" ] || cp -p "${temp_dir}/gid.list.cfg" /data/adb/box/gid.list.cfg
fi

# create_resolv() {
  # # Check if the resolv.conf file exists
  # if [ ! -f /system/etc/resolv.conf ]; then
    # # Ensure the target directory exists before writing the file
    # mkdir -p "$MODPATH/system/etc/security/cacerts/"
    # # Create resolv.conf with the specified nameservers
    # cat > "$MODPATH/system/etc/resolv.conf" <<EOF
# # nameserver 8.8.8.8
# # nameserver 1.1.1.1
# # nameserver 114.114.114.114
# EOF
  # fi
  # ui_print "— create $MODPATH/system/etc/resolv.conf"
# }
# create_resolv

# Update module description if no kernel binaries are found
[ -z "$(find /data/adb/box/bin -type f)" ] && sed -Ei 's/^description=(\[.*][[:space:]]*)?/description=[ 😱 Module installed but manual Kernel download required ] /g' $MODPATH/module.prop

# Customize module name based on environment
if [ "$KSU" = "true" ]; then
  sed -i "s/name=.*/name=Box for KernelSU/g" $MODPATH/module.prop
elif [ "$APATCH" = "true" ]; then
  sed -i "s/name=.*/name=Box for APatch/g" $MODPATH/module.prop
else
  sed -i "s/name=.*/name=Box for Magisk/g" $MODPATH/module.prop
fi
unzip -o "$ZIPFILE" 'webroot/*' -d "$MODPATH" >&2
/data/adb/box/scripts/box.tool webroot >/dev/null 2>&1
if [ "${backup_box}" = true ]; then
  /data/adb/box/scripts/box.api resume >/dev/null 2>&1 ||
    abort "! Cannot resume Box after migration. Backup: ${temp_dir}"
  if box_policy_module_enabled; then
    /data/adb/box/scripts/box.api daemon-start >/dev/null 2>&1 ||
      ui_print "! Box Daemon did not start. Reboot to retry."
  fi
fi

# Clean up temporary files
ui_print "— Cleaning up leftover files"
rm -rf /data/adb/box/bin/.bin $MODPATH/box $MODPATH/sbfr $MODPATH/box_service.sh

ui_print ""
# Create a symbolic link to run /dev/sbfr as a shortcut to sbfr
ln -sf "$MODPATH/system/bin/sbfr" /dev/sbfr
ui_print "— Shortcut '/dev/sbfr' created."
ui_print "     ↳  You can now run: su -c /dev/sbfr"
ui_print ""
# Complete installation
ui_print "— Installation complete. Please reboot your device."
ui_print "— If no core is installed, open the Box overview or run: su -c 'sbfr t upkernel'"
ui_print "— Report issues to t.me.taamarin"
