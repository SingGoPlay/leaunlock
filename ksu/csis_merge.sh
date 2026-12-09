#!/system/bin/sh
# LeaUnlock · 实验性：把两只"分开的"耳机强行并成一个 CSIS 套装
#
# 背景：ColorOS 靠 CSIS 的 SIRK 判断"这两只是不是一套"。
#   · OPPO 自己的耳机：SIRK 是用地址拼出来的（见 bt_config 的 CsisSetInfoBin），必然一致
#   · 非 OPPO 耳机：SIRK 由耳机自己给；如果手机没读到/两只不一致 → 各建一个组 → 一次只能连一只
#
# 用法（root）：
#   sh /data/adb/modules/leaunlock/csis_merge.sh <地址1> <地址2> [SIRK十六进制32位]
# 例：
#   sh /data/adb/modules/leaunlock/csis_merge.sh AA:BB:CC:00:00:04 AA:BB:CC:00:00:02
#
# 恢复：  cp /data/misc/bluedroid/bt_config.conf.leaunlock.bak /data/misc/bluedroid/bt_config.conf
#        然后重启蓝牙
#
# ★ 会改 bt_config.conf（已自动备份）。改完必须重启手机（协议栈只在启动时读它）。

A1=$(echo "$1" | tr 'A-Z' 'a-z')
A2=$(echo "$2" | tr 'A-Z' 'a-z')
SIRK="$3"
CFG=/data/misc/bluedroid/bt_config.conf
BAK=$CFG.leaunlock.bak

if [ -z "$A1" ] || [ -z "$A2" ]; then
    echo "用法: sh $0 <地址1> <地址2> [SIRK32hex]"
    exit 1
fi
if [ -z "$SIRK" ]; then
    # 没给 SIRK 就自己造一个（取自地址1，保证两只一致）
    SIRK=$(echo "$A1" | tr -d ':' | cut -c1-12)
    SIRK="${SIRK}${SIRK}$(echo "$SIRK" | cut -c1-4)"
fi
[ ${#SIRK} -ne 32 ] && { echo "SIRK 必须是 32 位十六进制"; exit 1; }

# CsisSetInfoBin 布局（按实测样本反推）：1101 <size=02> <rank?> 01 <SIRK 16B> 00
BIN="1101020201${SIRK}00"

echo "== 停止蓝牙 =="
cmd bluetooth_manager disable >/dev/null 2>&1
sleep 3
pkill -f com.android.bluetooth 2>/dev/null
sleep 2

[ -f "$BAK" ] || cp -f "$CFG" "$BAK" || { echo "备份失败"; exit 1; }

echo "== 写入 CsisSetInfoBin=$BIN =="
awk -v a1="[$A1]" -v a2="[$A2]" -v bin="$BIN" '
    /^\[/ { cur=$0; print; next }
    cur==a1 || cur==a2 { if ($0 ~ /^CsisSetInfoBin/) next }
    { print }
    cur==a1 && /^AddrType/ { print "CsisSetInfoBin = " bin }
    cur==a2 && /^AddrType/ { print "CsisSetInfoBin = " bin }
' "$CFG" > "$CFG.new" && mv -f "$CFG.new" "$CFG"
chown bluetooth:bluetooth "$CFG" 2>/dev/null
chmod 0660 "$CFG" 2>/dev/null

echo "== 结果 =="
grep -A2 -E "^\[$A1\]|^\[$A2\]" "$CFG" | grep -E "^\[|CsisSetInfo" 
echo "== 启动蓝牙（SIRK 要重启手机才彻底生效，先试试）=="
cmd bluetooth_manager enable >/dev/null 2>&1
echo "done. 若没效果请重启手机后再看。"
