#!/system/bin/sh
# LeaUnlock · KSU/Magisk 管理器里点「执行」时运行
# 也欢迎手动：sh /data/adb/modules/leaunlock/action.sh
#
# 做四件事：
#   1) 跑一次自动合并（幂等）
#   2) 【自动诊断】把同一副耳机的两条记录摊开，直接给结论（是否需要恢复出厂）
#   3) 打印当前 LE Audio 组状态
#   4) 提示下一步

MODDIR=${0%/*}
CFG=/data/misc/bluedroid/bt_config.conf
LOG=/data/misc/bluedroid/leaunlock_automerge.log

echo "======================================"
echo " LeaUnlock · 执行"
echo "======================================"

[ -f /data/misc/bluedroid/leaunlock_no_automerge ] && echo "! 自动合并已被 leaunlock_no_automerge 关闭"

if [ -x "$MODDIR/post-fs-data.sh" ]; then
    "$MODDIR/post-fs-data.sh"
    echo "-> 合并脚本已运行"
    tail -4 "$LOG" 2>/dev/null | sed 's/^/     /'
else
    echo "! post-fs-data.sh 不存在"
fi

echo
echo "-> 自动诊断（不需要 nRF Connect，SIRK 从协议栈已读到的值里取）"
if [ ! -f "$CFG" ]; then
    echo "   (bt_config.conf 不存在)"
else
awk '
    function flush() {
        if (addr != "") { n++; A[n]=addr; N[n]=name; C[n]=csis; G[n]=grp }
        addr=""; name=""; csis=""; grp=""
    }
    /^\[/ { flush(); addr=$0; gsub(/[][]/,"",addr); next }
    /^Name[ \t]*=/ { name=$0; sub(/^Name[ \t]*=[ \t]*/,"",name); next }
    /^CsisSetInfoBin[ \t]*=/ { csis=$0; sub(/^CsisSetInfoBin[ \t]*=[ \t]*/,"",csis); gsub(/[ \t]/,"",csis); next }
    /^DeviceGroupBin[ \t]*=/ { grp=$0; sub(/^DeviceGroupBin[ \t]*=[ \t]*/,"",grp); next }
    END {
        flush()
        for (i = 1; i <= n; i++) if (N[i] != "") M[tolower(N[i])] = M[tolower(N[i])] " " i
        for (k in M) {
            mcnt = split(M[k], idx, " ")
            if (mcnt < 2) {
                printf "  [%s]\n", k
                printf "    只有 1 条记录 —— 另一只耳可能没配对/没连过（戴上两只再试一次）\n\n"
                continue
            }
            printf "  [%s] 共 %d 条记录\n", k, mcnt
            sirk0 = ""; sameSirk = 1; diffList = ""
            for (j = 1; j <= mcnt; j++) {
                i = idx[j]
                s = (length(C[i]) >= 44) ? substr(C[i], 11, 32) : ""
                g = (length(C[i]) >= 44) ? substr(C[i], 5, 2) : "--"
                r = (length(C[i]) >= 44) ? substr(C[i], 9, 2) : "--"
                printf "    %s  组号=%s rank=%s SIRK=%s\n", A[i], g, r, (s == "" ? "(未读到)" : s)
                if (s == "") { sameSirk = 0; continue }
                if (sirk0 == "") sirk0 = s
                else if (s != sirk0) { sameSirk = 0; diffList = diffList " " s }
            }
            if (sirk0 == "") {
                printf "    >> 结论：两条都还没读到 SIRK。让两只耳各连一次（或开一次 LE Audio）再点执行。\n\n"
            } else if (sameSirk) {
                printf "    >> 结论：两只 SIRK **相同**（确认是一套耳机）。\n"
                printf "       已自动统一组号/rank。请【重启蓝牙】让分组生效。\n\n"
            } else {
                printf "    >> 结论：两只 SIRK **不同** —— 耳机侧各自成了一套。\n"
                printf "       软件无法合并，请把耳机【恢复出厂设置】，然后一次性配对两只。\n\n"
            }
        }
    }
' "$CFG"
fi

echo "-> 当前 LE Audio 组"
dumpsys bluetooth_manager 2>/dev/null | awk '/^LeAudio Manager:/{f=1} f&&!/^LeAudio Manager:/&&/^[A-Za-z].*:$/{exit} f{print}' \
    | grep -aE "Active group|Group .gID.|Num of devices|Current Codec|Active config|Audio Locations" | head -12 | sed 's/^/   /'

echo
echo "提示：改动只写配置文件，需要【重启蓝牙】或重启手机才生效。"
echo "      出诊断报告：sh $MODDIR/report.sh"
echo "======================================"
