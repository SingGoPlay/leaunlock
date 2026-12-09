#!/system/bin/sh
# LeaUnlock · 环境自检（新设备装完后先跑这个）
# 用法: sh /data/adb/modules/leaunlock/check.sh

M=${0%/*}
echo "================ LeaUnlock 自检 ================"
echo "时间: $(date)"

echo
echo "[1] 模块目录"
ls -la "$M" 2>/dev/null | head -20

echo
echo "[2] 模块版本"
grep -E "^version|^versionCode" "$M/module.prop" 2>/dev/null

echo
echo "[3] APK 安装情况（按用户）"
for u in $(pm list users 2>/dev/null | grep -o "UserInfo{[0-9]*" | tr -d "UserInfo{"); do
    printf "  user %-4s: " "$u"
    pm list packages --user "$u" 2>/dev/null | grep -q com.moyi.leaunlock && echo "已安装" || echo "未安装"
done

echo
echo "[4] LSPosed 目录"
ls /data/adb/lspd/ 2>/dev/null || echo "  (没有 /data/adb/lspd —— 可能不是 LSPosed，或未初始化)"

echo
echo "[5] LSPosed 是否登记了本模块"
if [ -f /data/adb/lspd/config/modules_config.db ]; then
    strings /data/adb/lspd/config/modules_config.db 2>/dev/null | grep -i "moyi\|leaunlock" | head -10 || echo "  (未找到 leaunlock 记录 —— 模块没被 LSPosed 识别)"
else
    echo "  (modules_config.db 不存在)"
fi

echo
echo "[6] 蓝牙进程 / Java 侧是否在工作"
pid=$(pidof com.android.bluetooth)
echo "  bluetooth pid: ${pid:-未运行}"
if [ -n "$pid" ]; then
    echo "  进程 uid: $(stat -c %u /proc/$pid 2>/dev/null)"
    echo "  能否读 bt_config: $(su -c 'test -r /data/misc/bluedroid/bt_config.conf && echo yes || echo no' 2>/dev/null)"
fi
echo "  trace 文件:"
ls -la /data/misc/bluedroid/leaunlock_trace.log 2>/dev/null || echo "    (不存在)"
echo "  trace 里 Java 行数（S0/S1/S5 开头）:"
grep -acE "S[0-9]\.(INIT|BONDED|CONN)" /data/misc/bluedroid/leaunlock_trace.log 2>/dev/null || echo "    0"

echo
echo "[7] 最近一次 hook 安装结果"
grep -aE "hooks installed|hook FAIL" /data/misc/bluedroid/leaunlock_trace.log 2>/dev/null | tail -5 || echo "  (无)"

echo
echo "[8] logcat 里的模块痕迹"
logcat -d -t 2000 2>/dev/null | grep -aiE "LeaProbe|leaunlock" | tail -8 || echo "  (无)"

echo
echo "[9] 自动合并日志"
tail -8 /data/misc/bluedroid/leaunlock_automerge.log 2>/dev/null || echo "  (无)"

echo "==============================================="
