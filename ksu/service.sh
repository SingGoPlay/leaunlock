#!/system/bin/sh
# LeaUnlock · 开机自动抓协议栈 logcat（binder 层 / SMP / L2CAP / LE Audio 的原始证据）
#
# v0.13 修正：**只抓蓝牙进程自己的日志**（logcat --pid）。
#   原因：v0.12 抓全量 main/system，被某个无关 App 的崩溃循环（com.oplus.remotecontrol
#   每秒刷 SecurityException）瞬间灌满 12MB，把协议栈日志全挤掉了 —— 等于白抓。
#
# 关掉：    touch /data/adb/leaunlock/no_logcat
# 输出：    /data/adb/leaunlock/logcat.txt（+ .1，各 4MB 自动轮转）

D=/data/adb/leaunlock
mkdir -p "$D" 2>/dev/null
chmod 0771 "$D" 2>/dev/null

[ -f "$D/no_logcat" ] && exit 0

i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 180 ]; do
    sleep 2
    i=$((i + 1))
done
sleep 8

# 兜底：post-fs-data 阶段 /data 可能还没解密，这里再跑一次（幂等；改完下次重启生效）
[ -x "$MODDIR/post-fs-data.sh" ] && "$MODDIR/post-fs-data.sh"

# ★ 合并结果生效：Java 侧改了 bt_config 后会写 leaunlock_need_btrestart，
#   这里（root）负责重启蓝牙，让新配置被协议栈读进去。全程自动，用户无需操作。
(
    while true; do
        sleep 5
        [ -f /data/misc/bluedroid/leaunlock_need_btrestart ] || continue
        # 等 3 秒，尽量避开正在连的一瞬间
        sleep 3
        [ -f /data/misc/bluedroid/leaunlock_need_btrestart ] || continue
        rm -f /data/misc/bluedroid/leaunlock_need_btrestart
        echo "$(date) 重启蓝牙以应用合并结果" >> /data/misc/bluedroid/leaunlock_automerge.log
        /system/bin/cmd bluetooth_manager disable >/dev/null 2>&1
        sleep 3
        /system/bin/cmd bluetooth_manager enable >/dev/null 2>&1
    done
) &

# 蓝牙进程重启后要重新挂 --pid，这里循环跟随
while true; do
    pid=$(pidof com.android.bluetooth)
    if [ -z "$pid" ]; then
        sleep 2
        continue
    fi

    # ★ v0.55 修复：logcat 必须放后台（原来的写法没有 & → $! 为空，
    #   且 logcat 跟着死 pid 不会退出 → 整个循环卡死 → 文件从那一刻起就不再更新）
    logcat -b main,system,crash --pid="$pid" -v threadtime -r 4096 -n 2 -f "$D/logcat.txt" &
    lc=$!

    # 看门狗：进程变了 / logcat 挂了 / 文件 60 秒没更新 → 重开
    last=0
    while kill -0 $lc 2>/dev/null; do
        sleep 2
        now=$(pidof com.android.bluetooth)
        [ "$now" != "$pid" ] && break
        cur=$(date +%s)
        sz=$(stat -c %s "$D/logcat.txt" 2>/dev/null || echo 0)
        if [ "$sz" != "$last" ]; then last=$sz; last_ts=$cur; fi
        if [ -n "$last_ts" ] && [ $((cur - last_ts)) -gt 60 ]; then
            echo "$(date) logcat 60 秒无输出，重挂" >> "$D/logcat_restart.log"
            break
        fi
    done
    kill "$lc" 2>/dev/null
    wait "$lc" 2>/dev/null
    sleep 1
done
