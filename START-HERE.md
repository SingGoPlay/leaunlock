# START HERE · LeaUnlock 项目上手（人或 agent 都适用）

> 目标设备：OnePlus **PJZ110** / ColorOS 17（Android 17, `V17.0.0`）
> 当前版本：**APK v0.67 / native v0.11+7hooks / 包 v0.61-exp**（2026-11-16）
> 本文件是"第一天怎么跑起来"，**原理和坑在 `docs/` 里**，别在这里找细节。

---

## 0. 一句话

一个 **KernelSU 模块 + LSPosed 插件 + Zygisk native** 的组合，
让 ColorOS 在**非白名单的第三方耳机**上打开 **LE Audio / LC3**，
并修掉"左右耳被当成两副耳机"（单耳 / 底噪 / 单声道）。

**能力边界（先记住，能省你几天）**：
- 模块做的是「**解锁 ColorOS 的软件限制**」：白名单放行、UUID 注入、策略放行、CSIS 组队合并。
- 它**不能**让不支持 LE Audio 的耳机支持 LE Audio。开关出现 ≠ 能连上。
- 判定方法见 `docs/PITFALLS.md` §G（有一张 6 行判据表）。

---

## 1. 目录结构

```
LeaUnlock-src-20261023/
├── START-HERE.md            ← 你在这里
├── README.md                项目简介 + 文档索引
├── AGENTS.md                给 AI agent 的约定（人类也可以看）
├── docs/                    ★ 必读，5 份，都很短
│   ├── STATE.md             当前状态 / 构建部署 / 开关 / 下一步        ← 最先读
│   ├── HISTORY.md           版本演进 + 每晚的关键发现
│   ├── PITFALLS.md          踩坑清单（含"已验证行不通的假设"）        ← 第二读
│   ├── DECISIONS.md         决策记录 ADR-001~008
│   ├── REVERSE.md           native 逆向：6 个 hook 偏移 + OTA 后重新定位
│   └── TRACE.md             日志格式 / 一条命令出报告
├── module/                  LSPosed Java 源码（核心，约 2900 行）
│   ├── app/src/main/java/com/moyi/leaunlock/HookEntry.java   ★ 主逻辑
│   ├── app/src/main/java/com/moyi/leaunlock/Trace.java       日志落盘
│   ├── app/src/main/AndroidManifest.xml
│   ├── app/src/main/assets/xposed_init                       入口类名
│   └── build.sh                                              ★ 不用 Gradle，手工 aapt2/d8/javac
├── native/                  Zygisk native（C，724 行）
│   ├── main.c               ★ 6 个 inline hook + zygisk 入口
│   └── build.sh
├── ksu/                     KSU 模块目录（直接打 zip 刷）
│   ├── module.prop  customize.sh  post-fs-data.sh  service.sh
│   ├── report.sh  check.sh  action.sh  csis_merge.sh
│   ├── payload/LeaUnlock.apk      已构建好的 LSPosed APK
│   └── zygisk/arm64-v8a.so        已构建好的 native 模块
├── tools/capture_bt.sh      设备侧抓取辅助
├── reverse/lc/*.py          逆向时用的 py 小脚本
└── release/                 ★ 开箱可刷的成品包 LeaUnlock-ksu-v0.54-exp.zip
```

> `reverse/` 里的**大文件没打进来**（`libbluetooth_jni.so` 17MB、`Bluetooth.apk` 18MB、
> `oplus_bt.jar` 2.8MB）。需要时从目标机 `adb pull /system/lib64/libbluetooth_jni.so` 自取。
> 没有它们也能构建、能跑，只是没法重新做逆向。

---

## 2. 环境要求

| 项 | 要求 | 说明 |
|---|---|---|
| 构建机 | Linux **x86_64** | 本项目的 build.sh 用了 `qemu-x86_64-static` 跑 x86 版 Android 工具链，**aarch64 机器直接改脚本** |
| Android SDK | 解压在 `/workspace/sdkbuild` | 需要 `android-35/android.jar`、`android-14/{aapt2,zipalign,lib/d8.jar,lib/apksigner.jar}`、`api-82.jar`（Xposed API） |
| NDK | `/workspace/ndk/android-ndk-r27c` | 只取 sysroot / 头文件；**编译器必须用系统的 `/usr/bin/clang`** |
| JDK | 8+（`javac` / `java`） | `module/build.sh` 用 `-source 8 -target 8` |
| 测试机 | 已 root（KernelSU / Magisk）+ **LSPosed** | LSPosed 作用域必须勾 `com.android.bluetooth` 和 `com.oplus.wirelesssettings` |

**路径写死在脚本里**（`module/build.sh`、`native/build.sh`）。
换机器时二选一：把 SDK/NDK 放到同样路径，或改脚本顶部的变量。

---

## 3. 构建

```sh
# ① LSPosed APK  → module/build/LeaUnlock.apk
cd module && bash build.sh

# ② native .so   → native/leaunlock_native.so
cd ../native && bash build.sh

# ③ 打成 KSU 刷机包（module.prop 必须在 zip 根目录！）
cd .. && cp module/build/LeaUnlock.apk ksu/payload/LeaUnlock.apk
cp native/leaunlock_native.so ksu/zygisk/arm64-v8a.so
cd ksu && zip -q -r -X ../LeaUnlock-ksu-vX.zip \
    module.prop customize.sh post-fs-data.sh service.sh \
    report.sh csis_merge.sh action.sh check.sh payload zygisk
```

**构建坑（都会真实发生）**：

| 症状 | 原因 | 解法 |
|---|---|---|
| native 编译后一加载就 `Illegal instruction` | 用了 NDK 自带 clang（x86 版在 qemu 下跑不起来） | 用 `/usr/bin/clang`，见 `native/build.sh` |
| KSU 刷包报 `specified file not found in archive` | zip 里多套了一层目录 | `module.prop` 必须在 zip **根** |
| `aapt2`/`zipalign` 报 exec format | 忘了 `qemu-x86_64-static` 前缀 | 看 `module/build.sh` 里的 `AAPT2=` 定义 |

---

## 4. 安装到手机

**方式 A（推荐）**：把 `release/LeaUnlock-ksu-v0.54-exp.zip` 丢进手机，KSU/Magisk 里刷，重启。

**方式 B（只改 Java 时，快）**：

```sh
adb push module/build/LeaUnlock.apk /data/adb/modules/leaunlock/payload/LeaUnlock.apk
adb shell pm install -r --user 0 /data/adb/modules/leaunlock/payload/LeaUnlock.apk
adb shell 'cmd bluetooth_manager disable; sleep 2; cmd bluetooth_manager enable'
```

> ⚠️ **改 native `.so` 必须重启手机**（Zygisk 缓存模块代码，重启蓝牙进程没用）。
> ⚠️ 改 Java 只需重装 APK + 重启蓝牙进程。

**LSPosed 作用域**（手动勾，别忘了）：`com.android.bluetooth`、`com.oplus.wirelesssettings`。

---

## 5. 验证它真的装上了

```sh
# 手机上（root）
sh /data/adb/modules/leaunlock/check.sh      # 模块 / APK / LSPosed / 进程 / hook 数量
sh /data/adb/modules/leaunlock/action.sh     # 当前配对表 + 合并结论
sh /data/adb/modules/leaunlock/report.sh     # → /sdcard/Download/leaunlock_report_*.tar.gz
```

期望：`check.sh` 里 **hook 成功 62 条**（v0.67；含诊断 hook）。
日志里出现 `==== v67 hooks installed ==== 兼容报告: 成功 62 / 失败 7`。

日志在哪：

| 文件 | 内容 |
|---|---|
| `/data/misc/bluedroid/leaunlock_trace.log` | ★ 全链路（Java + native 同一文件按时间对齐），10MB 轮转保留 `.1/.2` |
| `/data/misc/bluedroid/leaunlock_dump.txt` | 配对表 + 每设备 uuid/策略/状态 + 整份 `bt_config.conf` |
| `/data/adb/leaunlock/logcat.txt` | 协议栈原始日志（SMP/L2CAP/LE Audio） |

日志阶段标签：`S0.INIT` `S1.BONDED` `S2.BOND/PAIR` `S4.ADV/UUID` `S5.CONN/POLICY`
`S6.GROUP/CSIS` `S7.CODEC` `S8.AUDIO` `S9.BATT` `VERDICT`。详见 `docs/TRACE.md`。

---

## 6. 代码地图（`module/.../HookEntry.java`，共 2905 行）

| 行号 | 位置 | 作用 |
|---|---|---|
| 204 | `loadConfig()` | 读 `/data/misc/bluedroid/leaunlock_config.txt`（`off` / `no_*` / `quiet`） |
| 299 | `isLea(addr)` | 是不是"要管的耳机"（targets / 见过音频 / SDP 判定） |
| 314 | `engaged(addr)` | `isLea && 已配对`，**bond 状态以事件表为准**（见 PITFALLS C0） |
| 369 | `bondStateOf(addr)` | 优先 `BOND_EVENT` → 缓存 → 实时查询 |
| 470 | `handleLoadPackage()` | 入口：守卫 → 装所有 hook |
| 1278 | `installTraceHooks()` | 全链路日志 hook（S1~S9） |
| 1966 | `runAutoMerge()` | 配对后自动合并（3 次重试 + 振荡保护 + 重启蓝牙） |
| 2054 | `mergeCsisInConfig()` | ★ 核心算法：按 Name 分组，统一组号/rank/SIRK，写回 `bt_config.conf` |
| 2264 | `anyCandidateUserOn()` | 同组里有没有被用户开过 LC3 |
| 2416 | `enforceClassic()` | 默认回经典（把 LE_AUDIO/VC 策略压回 0） |
| 2465 | `reconnectSoon()` | 掉线自动重连（3 次退避，需"曾连上过"） |
| 2501 | `connectLea()` | 用户开 LC3 后主动连（同组候选逐个试，只认 `state==2`） |
| 2585 | `dumpSelf()` | 自 dump（配对表 + bt_config），无 root 也能取证据 |
| 2754 | `rebuildGroups()` | 从 `bt_config.conf` 重建"同名组"表 |
| 2857 | `loadTargets()` | 读 `leaunlock_targets.txt`（`MAC` / `!MAC` / `*`） |

native 侧：`native/main.c` 的 6 个 hook 偏移在 §5 附近（`OFF_A`~`OFF_F`），
含义与"OTA 后怎么重新定位"见 `docs/REVERSE.md`。

---

## 7. 核心机制（30 秒版）

```
① 放行白名单     AdapterService#isLeAudioAllowed / isLeAudioDevice / setAllowlistFlag → true
② 注入 UUID      getRemoteUuids + BluetoothDevice#getUuids 加 184E/1844/180F
                 （不加 → 设置页不出开关 / 开了 LC3 名字消失、图标闪）
③ 策略闸门       setProfileConnectionPolicy：默认把 LEA/VC 压回 0；
                 用户在设置页打开（binder 调用）→ 记 userOn、放行 100、主动 connect
④ 双耳组队       ★ 改 bt_config.conf：按 Name 分组，统一 DeviceGroupBin 组号、
                 CsisSetInfoBin 的组号/rank/真 SIRK → 两只进同一 CSIS 组
                 （组号以 DeviceGroupBin 为准，否则 ColorOS 反复重置 → 蓝牙重启循环）
⑤ 保链路         拦 LeAudioService.disconnect（含低延迟调用链）、拦 setActiveDevice(null)
⑥ 保配对         拦 ColorOS 自动 removeBond（但用户手动解绑要放行，按 Binder uid 区分）
```

详细版：`docs/STATE.md` §2；算法细节：`mergeCsisInConfig()` 的注释。

---

## 8. 当前状态 / 不要做的事

**已验证可用**：QCC3095 / BX1（真 LC3、立体声）；REDMI Buds 6 Pro **单只**（真 LC3、有声）。
**卡住**：REDMI Buds 6 Pro **双耳** —— 组能建成 2 台（`groupAddNode` 生效），但组配置仍是
1-CIS（`One-OneChan`）→ `cig state: NONE`、`ASE cis id=255` → 两只全哑。
缺的是"让组按 2 台重新协商成 2 条 CIS"，见 `docs/STATE.md` §7。
**已排除**：GD 层 `isLEAudioDeviceInWhiteList`（hook 已生效但不是钥匙）。
**已放弃**：OPPO 自家耳机（ADR-008）。**硬件不支持**：REDMI Buds 4 Pro。

**铁律（违反会白干一天）**：

1. ❌ **不要自己造 SIRK**。假 SIRK ≠ 真 SIRK → 两只进不同组 → 单耳 + 底噪。
2. ❌ **不要给已配对设备再 `createBond`**。LE 重绑必失败，随后 bond 被清成 10 → 整组解绑。
3. ❌ **不要用开机早期的 `AdapterService#getBondState` 判断是否已配对**。它可能返回 10。
4. ❌ **不要把 Binder 进来的 `removeBond` 一律当用户操作**。`uid=1000` 是系统清理。
5. ❌ **不要为 OPPO 自家耳机改代码**（见 ADR-008），也不要从 git 历史里捡回那批 hook。
6. ❌ **hook 守卫必须用 `System.getProperties()`**（跨 ClassLoader，static/文件标记都无效）。
7. ❌ **不要停 `VOLUME_CONTROL` profile**（音量条能拖但声音不变）。
8. ❌ **连接成功只认 `state==2`**，`gid != -1` 不算。
9. ❌ **不要先 `delete` 再 `rename` 写 `bt_config.conf`**（rename 失败 = 全部配对丢失）。

---

## 9. 阅读顺序

1. 本文件（你已在读）
2. `docs/STATE.md` —— 当前状态、版本演进、构建部署、运行时开关（**唯一事实来源**）
3. `docs/PITFALLS.md` —— 踩过的坑，尤其 §C0 系列和 §G
4. `docs/DECISIONS.md` —— 为什么这么选（ADR）
5. `docs/REVERSE.md` —— 只在要动 native 时读
6. `docs/TRACE.md` —— 只在要读日志 / 加日志时读
7. 源码：`handleLoadPackage()`（看装了哪些 hook）→ `mergeCsisInConfig()`（看核心算法）

---

## 10. 故障速查

| 现象 | 先查什么 |
|---|---|
| 设置页根本没有 "LE Audio" 开关 | `S4.UUID` 有没有注入；`isLeAudioAllowed` 返回什么；LSPosed 作用域勾了没 |
| 开关能开但没声音 / 立刻掉 | `S5.CONN` 里 `state=` 与 `gid=`；`S6.GROUP` 的 `onGroupStatus`；是否 `Num of devices: 1` |
| 只有一只耳有声音 | `mergeCsisInConfig` 的"组 X 选定"行；两只的 `CsisSetInfoBin` 组号/rank 是否一致 |
| 底噪严重 | 是不是用了假 SIRK（对比两只的 SIRK 是否相同且非地址拼接） |
| 蓝牙反复自动关闭 | 合并是否在"改→重启→改"循环（`VERDICT 合并振荡`）；组号是否与 `DeviceGroupBin` 打架 |
| 设备名消失 / 图标闪 | `BluetoothDevice#getUuids` 注入是否生效（只注 `getRemoteUuids` 不够） |
| 配对被自动删掉 | `S2.PAIR` 的 `Binder removeBond ... 视为用户操作=` 与 `★ 拦截自动解绑` 行 |
| 电量不显示 | `S9.BATT`；`BATTERY(0x180F)` 是否注入；`BatteryService.canConnect` 是否放行 |
