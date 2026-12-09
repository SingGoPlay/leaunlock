#!/system/bin/sh
# LeaUnlock · 蓝牙 LE Audio 取证脚本（需要 root / KernelSU）
# 用法：在设备上 `sh capture_bt.sh` → 输出到 /sdcard/lea_capture_<时间>.txt
# 目的：抓"配对表 / LeAudio 组 / CIS / uuid / bt_config" —— 用来判断 Sony 那种
#       "经典与 LC3 分成两个设备条目"到底长什么样。
OUT="/sdcard/lea_capture_$(date +%m%d_%H%M%S).txt"

{
  echo "### $(date)"
  echo "### model=$(getprop ro.product.model)  build=$(getprop ro.build.display.id)"
  echo "### bt_addr=$(settings get secure bluetooth_address 2>/dev/null)"

  echo
  echo "======== 1) Bonded devices（配对表：含 BR/EDR + LE uuid、class、DUAL/LE）========"
  dumpsys bluetooth_manager | sed -n '/Bonded devices/,/^$/p'

  echo
  echo "======== 2) LeAudio Manager（组/CIS/ASE/Codec/成员地址/左右耳）========"
  dumpsys bluetooth_manager | sed -n '/LeAudio Manager/,/^ *$/p'

  echo
  echo "======== 3) LE Audio 计数 ========"
  dumpsys bluetooth_manager | grep -n -A3 '^  LE Audio:'

  echo
  echo "======== 4) bt_config.conf（能力字段/名称/分组）========"
  grep -nE '^\[|Name|Pacs|Ases|LeAudio|Csis|ServiceLe|ContextType|Group|DevClass|Class|Bond|LinkKey' \
      /data/misc/bluedroid/bt_config.conf 2>/dev/null

  echo
  echo "======== 5) LeaProbe 模块日志 tail ========"
  cat /data/adb/lspd/log/modules_*.log 2>/dev/null | grep -a LeaProbe | tail -80

  echo
  echo "======== 6) 模块自 dump（若装了 v41）========"
  cat /data/misc/bluedroid/leaunlock_dump.txt 2>/dev/null
} > "$OUT" 2>&1

echo "saved -> $OUT"
