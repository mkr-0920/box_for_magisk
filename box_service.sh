#!/system/bin/sh

(
    until [ "$(getprop init.svc.bootanim)" = "stopped" ]; do
        sleep 10
    done

    if [ -f "/data/adb/box/scripts/start.sh" ]; then
        mkdir -p /data/adb/box/run/ || exit 1
        chmod -R 755 /data/adb/box/scripts/
        /data/adb/box/scripts/start.sh > /data/adb/box/run/box_service.log 2>&1
    elif [ -d /data/adb/box/run ]; then
        echo "File /data/adb/box/scripts/start.sh not found" > "/data/adb/box/run/box_service.log"
    fi
) &
