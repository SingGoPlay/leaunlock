#!/system/bin/sh
ui_print " "
ui_print "LeaUnlock · LE Audio 全解锁"
ui_print " "

abi="$(getprop ro.product.cpu.abi 2>/dev/null)"
case "$abi" in
  arm64-v8a) ui_print "- ABI 检查通过" ;;
  *) ui_print "! 警告: 非 arm64 设备 ($abi)，native 层将不生效" ;;
esac

# 安装/更新 LSPosed 核心 APK
if [ -f "$MODPATH/payload/LeaUnlock.apk" ] && command -v pm >/dev/null 2>&1; then
  # 只装给机主（user 0）—— 模块是 LSPosed 作用域用，分身/多用户里没必要存在
  out="$(pm install -r --user 0 "$MODPATH/payload/LeaUnlock.apk" 2>&1)"
  # 兜底：旧版本可能装到了分身用户（如 MultiApp 999），清掉
  for u in $(pm list users 2>/dev/null | grep -o "UserInfo{[0-9]*" | tr -d "UserInfo{"); do
    [ "$u" = "0" ] && continue
    pm uninstall --user "$u" com.moyi.leaunlock >/dev/null 2>&1
  done
  case "$out" in
    *Success*) ui_print "- LSPosed 核心 (com.moyi.leaunlock) 已安装/更新" ;;
    *) ui_print "! LSPosed 核心安装失败，请手动安装 payload/LeaUnlock.apk: $(echo "$out" | tail -n1)" ;;
  esac
else
  ui_print "! payload 缺失或 pm 不可用，请手动安装 LSPosed 核心"
fi

# v45：追踪脚本
chmod 0755 "$MODPATH/service.sh" "$MODPATH/report.sh" "$MODPATH/csis_merge.sh" "$MODPATH/post-fs-data.sh" "$MODPATH/action.sh" "$MODPATH/check.sh" 2>/dev/null
if [ -f "$MODPATH/service.sh" ]; then
  ui_print "- 开机自动抓 logcat 已启用（关掉: touch /data/adb/leaunlock/no_logcat）"
  ui_print "- 一键出报告: sh /data/adb/modules/leaunlock/report.sh"
  ui_print "- 自动合并左右耳(开机 + 每次新配对, 日志: /data/misc/bluedroid/leaunlock_automerge.log)"
  ui_print "- 管理器里点「执行」可立刻重跑合并并查看状态"
  ui_print "- 装完可跑自检: sh /data/adb/modules/leaunlock/check.sh"
fi

ui_print "- 完成后请在 LSPosed 管理器确认 com.moyi.leaunlock 已启用，作用域: com.android.bluetooth"
ui_print " "
