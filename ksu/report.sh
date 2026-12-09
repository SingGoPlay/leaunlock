#!/system/bin/sh
# LeaUnlock · 一键打包诊断报告（自带摘要，换台手机也能直接读）
#
# 用法（root）： sh /data/adb/modules/leaunlock/report.sh
# 产物：        /sdcard/Download/leaunlock_report_<时间>.tar.gz   ← 直接发出去

MODDIR=${0%/*}
TS=$(date +%Y%m%d_%H%M%S)
OUT=/sdcard/Download
TMP=/data/local/tmp/lea_report_$TS
TR=/data/misc/bluedroid/leaunlock_trace.log

mkdir -p "$TMP" 2>/dev/null || exit 1
mkdir -p "$OUT" 2>/dev/null

# ---------- 原始日志 ----------
for f in "$TR" "$TR.1" "$TR.2" \
         /data/misc/bluedroid/leaunlock_native.log \
         /data/misc/bluedroid/leaunlock_dump.txt \
         /data/misc/bluedroid/leaunlock_config.txt \
         /data/misc/bluedroid/leaunlock_targets.txt \
         /data/misc/bluedroid/leaunlock_outputonly.txt; do
    [ -f "$f" ] && cp -f "$f" "$TMP/" 2>/dev/null
done
for f in /data/adb/leaunlock/logcat.txt /data/adb/leaunlock/logcat.txt.1 /data/adb/leaunlock/logcat.txt.2; do
    [ -f "$f" ] && cp -f "$f" "$TMP/" 2>/dev/null
done

# ---------- 当前 logcat 快照 ----------
# ★ 服务脚本用的是 logcat --pid 持续写文件，进程刚重启那几十秒常常还没落盘；
#   这里用 -d 直接把环形缓冲里"现在"的内容抓一份，保证重启窗口不丢。
logcat -d -b main,system,crash -v threadtime -t 30000 > "$TMP/logcat_now.txt" 2>/dev/null

# ---------- 状态快照 ----------
dumpsys bluetooth_manager > "$TMP/dumpsys_bluetooth_manager.txt" 2>&1
dumpsys audio | head -400    > "$TMP/dumpsys_audio.txt" 2>&1
getprop | grep -iE 'bluetooth|bt\.|oplus\.bt|persist\.sys\.oplus|ro.build|ro.product' > "$TMP/props.txt" 2>&1
uname -a                     > "$TMP/uname.txt" 2>&1
cat /proc/uptime             > "$TMP/uptime.txt" 2>&1

# ---------- 摘要（省得人肉翻 4MB logcat） ----------
SUM=$TMP/summary.txt
{
    echo "==== LeaUnlock 报告摘要 $TS ===="
    echo
    echo "-- 设备 --"
    grep -E "ro.product.(model|device)|ro.build.version.(release|display)|ro.build.version.oplusrom" "$TMP/props.txt" 2>/dev/null | head -6
    echo "uptime: $(cat /data/local/tmp/lea_report_$TS/uptime.txt 2>/dev/null)"
    echo
    echo "-- 模块版本 --"
    # 模块版本：用绝对路径（MODDIR 在 sh 直调时可能取错，导致这一段为空）
    MP=/data/adb/modules/leaunlock/module.prop
    if [ -f "$MP" ]; then
        grep -E "^version=|^versionCode=" "$MP" 2>/dev/null
    else
        grep -E "^version=|^versionCode=" "${MODDIR}/module.prop" 2>/dev/null
        echo "  (module.prop 未找到: $MP)"
    fi
    grep -m1 "TRACE 会话开始" "$TR" 2>/dev/null
    echo
    echo "-- hook 安装结果（FAIL/MISS 就是这台机器上不存在的 API）--"
    grep -E "hook FAIL|hook MISS|hooks installed" "$TR" 2>/dev/null | tail -12
    echo
    echo "-- 配对表（每个地址取最后一条，即报告时的最新状态）--"
    grep -E "S1\.BONDED   \[" "$TR" 2>/dev/null | awk '
        { for (i = 1; i <= NF; i++) if ($i ~ /^\[[0-9A-Fa-f:]{17}\]$/) { a = $i; break } }
        a != "" { line[a] = $0 }
        END { for (k in line) print line[k] }
    ' 2>/dev/null | sort -t'[' -k2 | tail -14
    echo "  -- 最近设备事件 --"
    grep -aE "S1\.EVENT|deviceConnected|deviceDisconnected|setActiveDevice|onGroupStreamStatus" "$TR" 2>/dev/null | tail -6
    echo
    echo "-- CSIS 组映射（组号 => CSIS 服务 UUID；为空=这台设备还没建组）--"
    grep -E "CSIS组UUID|S6\.CSIS" "$TR" 2>/dev/null | tail -12
    echo
    echo "-- 每台设备的 CSIS 套装信息（SIRK 在 CsisSetInfoBin 里；同一副耳机的两条必须完全一致）--"
    awk '
        function flush() {
            if (addr != "" && (grp != "" || csis != "")) {
                printf "%s  name=%s  %s  %s  %s\n", addr, (name==""?"?":name), grp,
                    (csis==""?"CsisSetInfo=(无)":csis), loc
                n++
            }
            addr=""; name=""; grp=""; csis=""; loc=""
        }
        BEGIN { n=0 }
        /^\[/ { flush(); addr=$0; gsub(/[][]/,"",addr); next }
        /^Name[ \t]*=/ { name=$0; sub(/^Name[ \t]*=[ \t]*/,"",name); next }
        /^DeviceGroupBin[ \t]*=/ { grp=$0; next }
        /^CsisSetInfoBin[ \t]*=/ { csis=$0; next }
        /^SinkAudioLocation[ \t]*=/ { loc=$0; next }
        END { flush(); if (n == 0) print "(没有任何设备带 CSIS/组信息 —— 说明这台机器上还没有 LE Audio 设备成组)" }
    ' /data/misc/bluedroid/bt_config.conf 2>/dev/null
    echo
    echo "-- 实时组状态（报告生成这一刻，来自 dumpsys）--"
    awk '
        /^LeAudio Manager:/ { on = 1 }
        on && !/^LeAudio Manager:/ && /^[A-Za-z].*:$/ { exit }
        on { print }
    ' "$TMP/dumpsys_bluetooth_manager.txt" 2>/dev/null \
        | grep -aE "Active group|Current scenario|Group .gID.|Num of devices|Num of sinks|Num of sources|Current Codec|Active config|Stream config|CISes|CONNECTED|DISCONNECTED|Audio Locations|Current state|Configuration context|Codec location" \
        | head -24
    echo
    echo "-- 自动诊断结论（SIRK 相同=一套耳机，不同=两套；与 nRF Connect 无关）--"
    if [ -f /data/misc/bluedroid/bt_config.conf ]; then
        awk '
            function flush() { if (addr != "") { n++; A[n]=addr; N[n]=name; C[n]=csis } addr=""; name=""; csis="" }
            /^\[/ { flush(); addr=$0; gsub(/[][]/,"",addr); next }
            /^Name[ \t]*=/ { name=$0; sub(/^Name[ \t]*=[ \t]*/,"",name); next }
            /^CsisSetInfoBin[ \t]*=/ { csis=$0; sub(/^CsisSetInfoBin[ \t]*=[ \t]*/,"",csis); gsub(/[ \t]/,"",csis); next }
            END {
                flush()
                for (i = 1; i <= n; i++) if (N[i] != "") M[tolower(N[i])] = M[tolower(N[i])] " " i
                for (k in M) {
                    mcnt = split(M[k], idx, " ")
                    if (mcnt < 2) { printf "  [%s] 只有 1 条记录（另一只耳未配对/未连过）\n", k; continue }
                    sirk0 = ""; same = 1; shown = ""
                    for (j = 1; j <= mcnt; j++) {
                        i = idx[j]
                        s = (length(C[i]) >= 44) ? substr(C[i], 11, 32) : ""
                        g = (length(C[i]) >= 44) ? substr(C[i], 5, 2) : "--"
                        r2 = (length(C[i]) >= 44) ? substr(C[i], 9, 2) : "--"
                        shown = shown sprintf("     %s 组号=%s rank=%s SIRK=%s\n", A[i], g, r2, (s == "" ? "(未读到)" : s))
                        if (s == "") { same = 0; continue }
                        if (sirk0 == "") sirk0 = s; else if (s != sirk0) same = 0
                    }
                    printf "  [%s] %d 条\n%s", k, mcnt, shown
                    if (sirk0 == "") printf "     >> 结论: 都还没读到 SIRK，让两只各连一次\n"
                    else if (same)   printf "     >> 结论: SIRK 相同 = 同一套耳机（合并已写入，重启蓝牙生效）\n"
                    else             printf "     >> 结论: SIRK 不同 = 耳机侧是两套，需恢复出厂后一次性配对\n"
                }
            }
        ' /data/misc/bluedroid/bt_config.conf
    else
        echo "  (bt_config.conf 不存在)"
    fi

    echo
    echo "-- 结论行 VERDICT --"
    grep -E "VERDICT" "$TR" 2>/dev/null | tail -12
    echo
    echo "-- 连接/组/编解码/音频（最近 40 行）--"
    grep -E "S5\.CONN|S6\.GROUP|S7\.CODEC|S8\.AUDIO" "$TR" 2>/dev/null | tail -40
    echo
    echo "-- 第三方耳机通道（影响 ColorOS 是否强控 LE-only）--"
    echo "  persist.bluetooth.3rd_earbuds_vendor = [$(getprop persist.bluetooth.3rd_earbuds_vendor)]"
    echo "  persist.bluetooth.3rd_brand          = [$(getprop persist.bluetooth.3rd_brand)]"
    echo "  persist.bluetooth.3rd_device_type    = [$(getprop persist.bluetooth.3rd_device_type)]"
    echo
    echo "-- 音量控制（VCS）相关 --"
    grep -ah "vcp_controller\|VolumeControl\|VOLUME_CONTROL\|SetVolume" /data/adb/leaunlock/logcat.txt* 2>/dev/null | tail -15
    echo
    echo "-- 协议栈关键日志（logcat 里 smp/csis/le_audio 的报错）--"
    grep -ahE " (E|W) (Bluetooth|LeAudioService|CsipSetCoordinator|BluetoothLeAudioServiceJni)" \
        /data/adb/leaunlock/logcat.txt* 2>/dev/null | tail -30
    echo
    echo "-- CSIS 分组日志（SIRK 在这里）--"
    grep -ahE "csis_client.*(AssignCsisGroup|OnGroupAddedCb|SetSirk)|Sirk" /data/adb/leaunlock/logcat.txt* 2>/dev/null | tail -20
} > "$SUM" 2>&1

cd /data/local/tmp || exit 1
tar czf "$OUT/leaunlock_report_$TS.tar.gz" "lea_report_$TS" 2>/dev/null
if [ -f "$OUT/leaunlock_report_$TS.tar.gz" ]; then
    rm -rf "$TMP"
    echo "OK $OUT/leaunlock_report_$TS.tar.gz"
    ls -l "$OUT/leaunlock_report_$TS.tar.gz"
else
    echo "FAIL 打包失败，原始文件保留在 $TMP"
fi
