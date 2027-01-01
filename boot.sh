#!/bin/sh
set -eu
umask 077
PATH=/usr/bin:/bin:/usr/sbin:/sbin
export PATH
base=/lge/app_rw/vw-comfort-boot
run=/run/vw-comfort-restore
hook=/data/lge/wlan/hook.sh
entry='  /bin/sh /lge/app_rw/vw-comfort-boot/boot.sh boot >/dev/null 2>&1 &'
anchor='  /bin/sh /lge/app_rw/smartlight-agl/boot-start.sh >/dev/null 2>&1 &'
hmi=/vw/hmi/jar/MIBHMI-STD-HCN1.1.134-bin.jar
expected=c27e37f93b9877c023487af8566e5cb33b9475835fcee6fe1b68f6c8affc7e17
java=/lge/hmi/jvm/bin/java

check_firmware() {
    test -x "$java" && test -f /lge/hmi/jvm/lib/tools.jar || return 1
    test "$(sha256sum "$hmi" | cut -d' ' -f1)" = "$expected"
}

register() {
    test -f "$hook" && test ! -L "$hook" && test "$(stat -c %u "$hook")" = 0 || return 2
    /bin/sh -n "$hook"
    before=$(sha256sum "$hook")
    count=$(grep -Fxc "$entry" "$hook" || true)
    if [ "$1" = enable ]; then
        check_firmware
        id=$(cat /proc/sys/kernel/random/boot_id)
        test -n "$id"
        printf '%s\n' "$id" > "$base/installed-this-boot"
        [ "$count" = 1 ] && return 0
        test "$count" = 0 && test "$(grep -Fxc "$anchor" "$hook")" = 1 || return 2
        test -f "$base/hook.before" || install -m 600 "$hook" "$base/hook.before"
    else
        rm -f "$run/armed"
        [ "$count" = 0 ] && return 0
        test "$count" = 1
    fi
    staged=$(mktemp /data/lge/wlan/.comfort.XXXXXX)
    trap 'rm -f "$staged"' EXIT
    cp -p "$hook" "$staged"
    if [ "$1" = enable ]; then
        awk -v anchor="$anchor" -v entry="$entry" '{print; if ($0 == anchor) print entry}' "$hook" > "$staged"
        grep -Fvx "$entry" "$staged" | cmp - "$hook"
        test "$(grep -Fxc "$entry" "$staged")" = 1
    else
        grep -Fvx "$entry" "$hook" > "$staged"
    fi
    /bin/sh -n "$staged"
    test "$(sha256sum "$hook")" = "$before"
    mv "$staged" "$hook"
    trap - EXIT
}

case "$1" in
    enable|disable)
        register "$1"
        echo "autostart=$1"
        ;;
    status)
        if grep -Fqx "$entry" "$hook"; then echo autostart=enabled; else echo autostart=disabled; fi
        echo trigger=driving-ready-on
        if [ -f "$run/status" ]; then cat "$run/status"; else echo no-run-this-boot; fi
        if [ -f "$base/ignition.log" ]; then tail -n 10 "$base/ignition.log"; fi
        if [ -f "$run/fallback.log" ]; then tail -n 10 "$run/fallback.log"; fi
        ;;
    boot|watch)
        # Record the script start before hashing files, locating the HMI or starting a JVM.
        read -r started rest < /proc/uptime
        cd "$base"
        test -s installed-this-boot
        id=$(cat /proc/sys/kernel/random/boot_id)
        test -n "$id"
        if [ "$1" = boot ] && [ "$(cat installed-this-boot)" = "$id" ]; then exit 0; fi
        # The directory survives service, WLAN and HMI restarts, but not a Linux reboot.
        mkdir -m 700 "$run" 2>/dev/null || exit 0
        exec >"$run/log" 2>&1
        printf '%s\n' "$started" > "$run/armed"
        echo checking > "$run/status"
        sha256sum -c package.sha256 && check_firmware || { echo check-failed > "$run/status"; exit 1; }
        install -m 600 comfort.jar "$run/comfort.jar"
        echo "waiting-for-hmi start_s=$started" > "$run/status"
        while [ -f "$run/armed" ]; do
            read -r now rest < /proc/uptime
            if [ "$((${now%.*} - ${started%.*}))" -gt 120 ]; then
                echo "hmi-timeout start_s=$started now_s=$now sent=false" > "$run/status"
                exit 0
            fi
            # The WLAN hook does not inherit the HMI's Weston runtime directory.
            pid=$(XDG_RUNTIME_DIR=/run/platform/weston LayerManagerControl get surface 16 2>/dev/null | sed -n 's/.*created by pid: *\([0-9][0-9]*\).*/\1/p' | head -n 1)
            if [ -n "$pid" ] && [ "$(readlink "/proc/$pid/exe")" = "$java" ]; then
                echo starting > "$run/status"
                "$java" -Xms8m -Xmx32m -XX:ActiveProcessorCount=1 -XX:+UseSerialGC \
                    -cp "$run/comfort.jar:/lge/hmi/jvm/lib/tools.jar" vw.comfort.restore.Start "$pid" "$1" ||
                    { echo attach-failed > "$run/status"; exit 1; }
                exit 0
            fi
            sleep 1
        done
        ;;
    *) exit 2 ;;
esac
