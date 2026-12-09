# LeaUnlock · 当前状态（唯一入口）

> 更新 2026-11-16 00:05 · 目标 ROM：OnePlus **PJZ110** / ColorOS 17 (Android 17, `V17.0.0`)
> 版本：**APK v0.67 / native v0.11+7hooks(实验) / 包 v0.61**
> 历史过程 → `HISTORY.md`　踩坑 → `PITFALLS.md`　逆向/API → `REVERSE.md`　日志 → `TRACE.md`

---

## 0. 一句话

KSU(Zygisk) + LSPosed 集成模块，让 ColorOS 在**非白名单的第三方耳机**上用 **LE Audio / LC3**。

**能力边界**：
- 做的是「解锁 ColorOS 的软件限制」：白名单放行、UUID 注入、策略放行、CSIS 组队。
- **不能**让不支持 LE Audio 的耳机支持 LE Audio。开关出现 ≠ 能连上。
- 判定方法见 `PITFALLS.md` §G。

---

## 1. 现在到底能做什么（2026-11-16 实测）

| 场景 | 状态 | 证据 |
|---|---|---|
| **QCC3095 / BX1**（单条目双模） | ✅ 真 LC3 | `Codec ID: 6`、`Two-OneChan`、出声 |
| **REDMI Buds 6 Pro 单只** | ✅ 真 LC3 出声 | `Codec ID: 6`、`CISes (1)`、单耳有声 |
| **REDMI Buds 6 Pro 双耳** | ❌ **组能建、CIS 建不出来 → 两只全哑** | 见下 |
| **Sony LinkBuds S** | ⚠️ 左耳曾可用；右耳"PIN 码错误"未解 | 历史日志 |
| REDMI Buds 4 Pro | ❌ 硬件不支持（无 184E/无 LE 键） | — |
| OPPO 自家耳机 | ❌ 明确不再适配（ADR-008） | — |

### 双耳卡点的精确描述

```
LeAudio.getGroupId(A6:2A) -> 3      ┐ 协议栈给同一副耳机的两只分了不同的组
LeAudio.getGroupId(37:2E) -> 4      ┘ → 永远只有一只在活动组里

调 LeAudioService.groupAddNode(4, 另一只) 后：        ← 这一步是有效的（已验证）
  Num of devices: 2 (2 connected)
  Audio Locations: Sink= right + Sink= left

但组配置仍是单台时定下的：
  Active config: "One-OneChan-SnkAse-Lc3_48_4_High_Reliability"   ← 1 条 CIS
  ASE id 1: CODEC_CONFIGURED, cis id = 255(无效)
  cig state: NONE
⇒ 2 台设备 × 1-CIS 配置 → 一条 CIS 都建不起来 → 两只都没声
```

**结论：缺的只是"让组按 2 台重新协商成 2 条 CIS"。** 这是当前唯一阻塞项。

---

## 2. 核心机制（为什么第三方耳机需要模块）

| 问题 | 表现 | 对策（已实现） |
|---|---|---|
| 机型白名单 | 设置页没有 LC3 开关 | Java 注入 `LE_AUDIO(184E)/VCS(1844)/BAS(180F)` uuid + 放行 `isLeaAudioAllowed` |
| 左右耳被当成两副耳机 | 只连一只 / 单声道 | ①`no_sirk_merge` 统一 `DeviceGroupBin`；②运行时 `LeAudioService.groupAddNode()`（v0.65 起） |
| 策略被写 0 导致断链 | 连上就断 | 拦 `LeAudioService.disconnect`、`setActiveDevice(null)` |
| 重启蓝牙后不回连 | 开了 LC3 也不连 | v0.58：心跳自动把 LEA/VC 策略设回 100 并补 connect |
| 设置页看不到 LE-only 设备 | 配对成功但列表里没有 | v0.56：UI 进程 `BluetoothDevice.getType()` 伪装 DUAL |
| 配对被静默吞掉 | 点未配对设备没反应 | v0.60：`createBond` 守卫改用严格 bond 查询 |

---

## 3. 产物

| 文件 | 说明 |
|---|---|
| `module/build/LeaUnlock.apk` | 当前 APK（v0.67，已签 v2+v3） |
| `release/LeaUnlock-ksu-v0.61-exp.zip` | 一体化刷机包（含 v0.61 APK + 7-hook native） |
| `native/leaunlock_native.so` | native（7 hooks，`6f0ca32e…`） |
| `archive/*.zip` | 用户提供的原始 v0.54 包与源码包 |

> ⚠️ 安装包用的是本项目自建证书 `module/leaunlock.jks`（口令 `leaunlock`），**与最初 v0.54 不同**。
> 首次安装需先卸载旧 APK。**刷 zip 会把 payload 里的 APK 装上去**（版本以 zip 为准）。

---

## 4. 构建

```bash
# Java（推荐：不依赖 aapt2，资源不变时用）
cd module && bash build_dex.sh        # → module/build/LeaUnlock.apk（已签名）

# Java（完整：需要能跑 x86 版 aapt2，当前环境不可用）
cd module && bash build.sh

# native（必须用系统 clang，不能用 NDK 自带那套）
cd native && ./build.sh               # → leaunlock_native.so
```

**等价性校验**（换环境后先跑一遍，确认工具链没换）：
- native 重编结果应与 `254891d1…`（v0.54 发行版）一致时才说明 clang/NDK 正确；
- 加了 hook G 之后是 `6f0ca32e…`（7 hooks）。
- Java 重编的 `classes.dex` 应与发行版同尺寸（v0.54 是 101780 字节）。

环境重建配方见 `PITFALLS.md` §H。

---

## 5. 部署 / 验证

```sh
# 装 APK（工作区就是 /data/user/0/me.rerere.rikkahub/files/workspaces/<id>/files）
cp <工作区>/leaudio/module/build/LeaUnlock.apk /data/local/tmp/
pm install -r -g /data/local/tmp/LeaUnlock.apk
kill -9 $(pidof com.android.bluetooth)     # 只改 Java 时：重启蓝牙进程即可
cp /data/local/tmp/LeaUnlock.apk /data/adb/modules/leaunlock/payload/LeaUnlock.apk
```

⚠️ **改 native `.so` 必须重启手机**（Zygisk 缓存模块代码）。

```sh
# 验证
grep -a "hooks installed" /data/misc/bluedroid/leaunlock_trace.log | tail -1     # 期望 v67 成功 62
tail -5 /data/misc/bluedroid/leaunlock_native.log                                # 期望 install: 7 ok
dumpsys bluetooth_manager | sed -n '/LeAudio Manager/,/Inactive Groups/p' | grep -E "Num of devices|CISes|Codec ID|Active config|Audio Locations"
```

**成功判据**：`Codec ID: 6` + `CISes (2)` + `Active config: Two-OneChan-*` + `Audio Locations: left/right` + 两只都有声。

---

## 6. 运行时开关

`/data/misc/bluedroid/leaunlock_config.txt`（改完重启蓝牙进程）

| 行 | 含义 |
|---|---|
| `off` | 完全关闭模块逻辑 |
| `no_allow` / `no_inject` / `no_force` | 关掉 放行 / uuid 注入 / 主动连接 |
| `no_removebond` | 不拦 ColorOS 自动解绑（排查期用；**平时别开**，否则绑定会被删） |
| `no_merge` | 关掉同名归并（每个条目各自出开关） |
| `no_sirk_merge` | 没有真 SIRK 时也统一 `DeviceGroupBin`（**当前默认不开**，会被协议栈改回） |
| `group_merge` | 运行时 `groupAddNode` 并组（**⚠️ 并成 2 台后 CIS 建不起来 → 全哑，暂时别开**） |
| `quiet` | 关高频日志（默认全开） |

`/data/misc/bluedroid/leaunlock_useron.txt`：用户开过 LC3 的设备（模块自己维护，也可手写）

`/data/misc/bluedroid/leaunlock_targets.txt`：`MAC` / `MAC=1` 强制支持、`MAC=0` / `!MAC` 强制不支持、`*` 全部放行

---

## 7. 下一步（按顺序，每条都有明确判据）

1. **强制 2-CIS 配置** → 目标 `CISes (2)` + `Two-OneChan`
   - 首选：`LeAudioService.setCodecConfigPreference(int groupId, BluetoothLeAudioCodecConfig in, BluetoothLeAudioCodecConfig out)`。
     常量用**运行时反射**取（`SOURCE_CODEC_TYPE_LC3` / `CODEC_SAMPLE_RATE_48000` / `CODEC_FRAME_DURATION_10000`），不要猜。
   - 备选：并组后**整组 disconnect + connect**（v0.66 只重连单只，无效）。
2. 双耳出声后，再解决**音量键**：`VolumeControlService` 已连且在下发 `setGroupVolume`，
   但 `Device Absolute Volume Map` 为空 → 绝对音量未启用；必要时 hook 音量链路自己转发。
3. **LC3 开关关不掉**：点开关时协议栈收不到请求（trace 无 `S8.TOGGLE`）→ 需要 hook 设置页那个 Switch。
4. Sony 右耳 `PIN 码错误`：耳机侧旧密钥，只能重置耳机。

---

## 8. 应急可用状态

如果只想"现在有声音"：

- **一只耳机留外面、一只放回盒** → 留下的那只走 LC3（已验证）；
- 或者清空 `leaunlock_useron.txt` + 重启蓝牙 → 回到经典蓝牙（`LEA=0 / A2DP=100`）。
