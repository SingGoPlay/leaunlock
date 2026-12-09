# 逆向要点（PJZ110 / ColorOS 17 的 `libbluetooth_jni.so`）

> 目标库：`/system/lib64/libbluetooth_jni.so`（工作区副本 `reverse/libbluetooth_jni.so`，17.8MB，符号已剥离）
> **vaddr == 文件偏移**（`.text` 从 `0x3a8000` 开始），我们模块里用的都是"基址 + 偏移"。

## 1. 已挂钩的 6 个目标（native v0.11）

| # | 偏移 | 身份 | 行为 |
|---|---|---|---|
| A | `0xaeae04` | EIR/广播上报主函数 | 解析 EIR，若含 `0x184E` 则把地址写进 120 秒旁路缓存 |
| B | `0xdf6f6c` | Oplus ADV filter | 命中缓存 → 强制放行 |
| C | `0x701008` | 可发现性闸门 | 传入的 EIR 含 `0x184E` → 直接 `return 1`（GAP Flags 不再抑制 LE 配对条目） |
| D | `0x653988` | BTA LE Audio 白名单（`oplus_bta_dm_check_lea_whitelist`） | 命中缓存 → 清掉 suppress 标志 |
| E | `0x6372c0` | GATT uuid 过滤（`oplus_handle_filter_uuid(RawAddress const&, Uuid const&)`） | 命中缓存 → `return 1` |
| F | `0xfd1f98` | **OPPO 白名单统一查询** `bool f(const char *名单名, const void *设备)` | 名字 ∈ {`OplusAutoPairingWhiteList`,`OplusLeAudioWhiteList`} → `return 1` |

> ⚠️ **A–E 的偏移是针对本 ROM 的**；OTA 后必须重新定位（方法见 §3）。
> ⚠️ detour 里**必须转发全部 8 个寄存器参数**（少传必崩，见 PITFALLS A6）。

## 1.1 挂钩时的参数布局（重新定位后必须重新核对！）

| hook | 参数 |
|---|---|
| A `0xaeae04` | `(w0,w1, x2=bdaddr*, w3..w7, 栈: [sp]=u16, [sp+8]=指向 {begin,end} 的 EIR span 指针)` |
| C `0x701008` | `(x0, x1=指向 {begin,end} 的 EIR span 指针)` |
| E `0x6372c0` | `(x0=RawAddress*, x1=Uuid*)` ← **两个参数，只传一个会 SIGSEGV** |
| F `0xfd1f98` | `(x0=白名单名字符串, x1=设备指针)` |

实测属性（本机）：`persist.bluetooth.leaudio.bypass_allow_list=true`、
`persist.sys.oplus.bt.le_audio_white_list_enable=0`、`persist.sys.oplus.bt.use_origin`（空）。

实测 ColorOS 会查询的白名单（`OplusAutoPairingWhiteList` **不在其中**）：
`OplusHfpForceSwbSupport`、`OplusSkipDumoInfo`、`OplusGapRoleSwitch`、`OplusGapSetHpm`、
`OplusDisableSniff`、`OplusLeDeviceTypeAdjust`、`OplusLeDisableMtuFixed`、`OplusDisableRobustCaching`、
`OplusRoleSwitchPolicyBlacklist`、`OplusL2capAcceptConnAsSlave`、`OplusDisableAutoConnect` 等。

## 2. 周边关键地址（备用）

| 偏移 | 说明 |
|---|---|
| `0x6372c0` | 函数符号（tombstone 里显示）：`oplus_handle_filter_uuid(RawAddress const&, bluetooth::Uuid const&)` |
| `0x653988` | `oplus_bta_dm_check_lea_whitelist`（字符串 `0x1666a`） |
| `0x4bdaa4` | `bta_dm_eir_update_cust_uuid` |
| `0x701008` | 内含 `Device matched non-discoverable whitelist`（`0x1fcbe`） |
| `0xaeae04` | 唯一调用可发现性闸门 `0x701008` 的函数 |
| `0x706e98` | ⚠️ **只读属性** `persist.sys.oplus.bt.use_origin == "true"`（与设备无关！） |
| `0x636a04` | OPPO 自动配对：`0x706e98` → 白名单 `0xfd1f98` → `0x55931c` 发起配对（当前场景未走到） |
| `0x54ce5c` | 内含 `CSIS server is unsafe on device: {}, skip connecting`（`0xb4412`）**待查** |
| `0x557da8` | 内含 `Device {}, verified successfully by SIRK`（`0x1188ab`） |
| `0x550cb8` | 内含 `Found set member {}`（`0x5202f`） |
| `0xfea53` | 字符串 `tablet`（**不是**白名单属性名，早期误判） |

## 3. 怎么重新定位目标（OTA 后照做）

1. 拉库：`cp /system/lib64/libbluetooth_jni.so` 到工作区（root）。
2. 找字符串文件偏移：`strings -a -t x lib | grep <关键字>`；**.rodata 的 vaddr == 文件偏移**。
3. 找 **adrp+add** 组合（AArch64）定位引用该字符串的代码地址 —— 现成脚本模式见 `tools/`：
   扫描 `.text`（`0x3a8000` 起），把 `ADRP` 的页基址 + 紧随的 `ADD #imm` 相加，等于目标 vaddr 即命中；
   判断指令：`ADRP: (w & 0x9F000000) == 0x90000000`；`ADD imm: (w & 0x7F000000) == 0x11000000`。
4. 函数起点：从命中点向上找 `paciasp`（`0xd503233f`）即函数开头。
5. 用 `qemu-x86_64-static <NDK>/bin/llvm-objdump -d --start-address=0x… --stop-address=0x… lib` 反汇编。
6. 新偏移写进 `native/main.c` 的 `OFF_*`，并在 `install_hooks()` 里保留"首条 `paciasp` 校验"。

> 本机另有 `tools/dexparse.py`+`dis.py`（dex 分析）与 `scratch/*.py`（hookcheck/vendorcheck/d2 等核对脚本）。

## 4. Flyfish `lea-native-filter` 的机制（参考实现，`reverse/lea_native_filter_z.so`）

- 它用 **DobbyHook** + 结构化掩码模式扫库定位目标（模式表在它自己 rodata 的 `0xaf40` 起），
  模式**只对它的 ROM 有效**（用在本机库上 0 命中）⇒ 别照抄它的字节模式。
- 机制：120 秒 TTL 地址缓存 + EIR 解析（`0x153b4`）、缓存注册（`0x155b4`，含 `0x184E` 才登记）、
  缓存查询（`0x15e30`）、uuid 合并（`0x1578c`）；成功日志
  `source-backed ASCS discovery restored; GAP Flags do not suppress LE pairing entries`。
- **它只"松绑"不"造能力"** ⇒ QCC3095 这种不广播 `0x184E` 的耳机它救不了（要 Java 层注入）。

## 5. Zygisk 模块 ABI（从 Flyfish entry 反汇编 + 本机实测确认）

```text
entry(api, env) 调用后：
  api[+0x08] = registerModule(api, abi) -> bool
  abi 布局（无 onLoad 槽位！）：
    0x00 api_version(=2)      0x08 impl 指针
    0x10 preAppSpecialize     0x18 postAppSpecialize
    0x20 preServerSpecialize  0x28 postServerSpecialize
  onLoad 由模块自己的 entry 通过 vtable[0] 调用
```
时序：`entry → (自调 onLoad) → preAppSpecialize → setuid/setgid/setcon → postAppSpecialize
→ (回到 Java) setArgV0`。**所以 postAppSpecialize 里 cmdline 仍是 `zygote64`，只能用 uid 判定。**

## 6. 待查闸门（下一步方向）

1. `CSIS server is unsafe on device → skip connecting`（`0x54ce5c`）：什么条件算 unsafe？
   若是白名单/机型判定，可考虑放行 → 集合成员才发现得了。
2. `0x636a04` 自动配对入口：它当前的**调用前置条件**未知（本机从未走到）——
   上游调用者 `0x807b28`（函数 `0x805afc`），调用前有几处 `0x800d60` / `0x5da338` / `0x5da4f4` 判定，
   若这些判定把非 OPPO 名册设备挡掉，需要在那里放行。
3. SIRK/集合相关日志：`Found set member {}`、`verified successfully by SIRK`、
   `this group is already full: current_size == desired size`、`invalid SIRK, device is size 1`
   —— 可用来判断"副耳到底有没有被识别为集合成员"。

---

## 7. Java 侧关键 API（2026-11-15 运行时 dump 出来的，比反编译可靠）

> 获取方式：模块里一次性反射打印 `getDeclaredMethods()`（见 `HookEntry` 的 v0.63 诊断块）。
> 需要重新 dump 时把那段代码打开即可。

### `com.android.bluetooth.le_audio.LeAudioService`

```text
connect(BluetoothDevice)                 connectSet(BluetoothDevice)
deviceConnected(BluetoothDevice)         deviceDisconnected(BluetoothDevice, boolean)
disconnect(BluetoothDevice)
getActiveDevices()  getActiveGroupId()  getAudioDeviceGroupVolume(int)
getConnectedDevices()  getConnectedGroupLeadDevice(int)  getConnectedPeerDevices(int)
getGroupId(BluetoothDevice)              getGroupDevices(int)   getGroupDevices(BluetoothDevice)
getGroupDescriptor(int)                  getDeviceDescriptor(BluetoothDevice)
getLeadDevice(BluetoothDevice)  getLeadDeviceForTheGroup(Integer)
getGroupStatus()  isGroupAvailableForStream(int)  isPrimaryGroup(int)  isValidDeviceGroup(int)
★ groupAddNode(int, BluetoothDevice)     ★ groupRemoveNode(int, BluetoothDevice)
handleGroupNodeAdded(BluetoothDevice, int)  handleGroupNodeRemoved(BluetoothDevice, int)
handleGroupTransitToActive(int)  handleGroupTransitToInactive(int)
handleAudioDeviceAdded(BluetoothDevice, int, boolean, boolean)
setCodecConfigPreference(int, BluetoothLeAudioCodecConfig, BluetoothLeAudioCodecConfig)  ← 待用
```

### `com.android.bluetooth.csip.CsipSetCoordinatorService`

```text
connect(BluetoothDevice)   disconnect(BluetoothDevice)
getGroupId(BluetoothDevice, ParcelUuid)    getGroupUuidMapByDevice(BluetoothDevice)
getGroupDevicesOrdered(int)  getGroupDevicesOrdered(BluetoothDevice, ParcelUuid)
getDesiredGroupSize(int)  isGroupLocked(int)  lockGroup(int, cb)  unlockGroup(UUID)
setConnectionPolicy(BluetoothDevice, int)  updateLocalCacheForConnectedDevice(BluetoothDevice, int)
```
