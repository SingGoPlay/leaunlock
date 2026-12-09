# LeaUnlock · ColorOS LE Audio(LC3) 解锁（实验）

KernelSU(Zygisk) + LSPosed 集成模块，尝试让 ColorOS 在**非机型白名单**的第三方耳机上
使用 **LE Audio / LC3**，并解决"左右耳被当成两副耳机"的问题。

> ⚠️ **实验项目，未完成。** 请先读下面的「能力边界」，不要期待它能让所有耳机出声。

---

## 能力边界（重要，先读）

本模块做的是「**解锁 ColorOS 的软件限制**」：白名单放行、UUID 注入、策略放行、CSIS 组队合并。
它**不能**让不支持 LE Audio 的耳机支持 LE Audio——开关出现 ≠ 能连上、能出声。

判定耳机是否真支持 LE Audio 的方法见 [`docs/PITFALLS.md`](docs/PITFALLS.md) §G。

### 实测状态

| 设备 | 状态 | 说明 |
|---|---|---|
| QCC3095 / BX1（单条目双模） | ✅ 真 LC3，立体声 | 已验证出声 |
| REDMI Buds 6 Pro（单只） | ✅ 真 LC3，单耳出声 | 已验证 |
| REDMI Buds 6 Pro（双耳） | ❌ **未跑通** | 组能建成 2 台（`groupAddNode` 生效），但组配置仍是 1-CIS（`One-OneChan`）→ `cig state: NONE` → 两只全哑 |
| 其他分离式真无线 | ⚠️ 理论通用，未验证 | 逻辑按"同名分组 + 运行时 gid 不一致"判断，不绑定具体型号 |
| REDMI Buds 4 Pro | ❌ 硬件不支持 | 无 184E / 无 LE 键 |
| OPPO 自家耳机 | ❌ 明确不再适配 | 见 `docs/DECISIONS.md` ADR-008 |

**当前卡点**（双耳）：AOSP `LeAudioDeviceGroup` 的组策略/配置缓存问题。
详见 [`docs/STATE.md`](docs/STATE.md) §7 与源码 `HookEntry.java` 里 `reactivateGroup()` 的注释。

---

## 工作原理

```
① 放行白名单   AdapterService#isLeAudioAllowed / isLeAudioDevice / setAllowlistFlag → true
② 注入 UUID    getRemoteUuids + BluetoothDevice#getUuids 加 184E/1844/180F
③ 策略闸门     setProfileConnectionPolicy：默认压回经典；用户开 LC3 → 放行 100 + connect
④ 双耳组队     改 bt_config.conf（CISIS 组号/rank/SIRK）+ 运行时 LeAudioService.groupAddNode()
⑤ 保链路       拦 LeAudioService.disconnect（低延迟/经典策略连带）、拦 setActiveDevice(null)
⑥ 保配对       拦 ColorOS 自动 removeBond（用户手动解绑要放行，按 Binder uid 区分）
```

更详细：`START-HERE.md`（上手）、`docs/STATE.md`（当前状态）、`docs/PITFALLS.md`（踩坑）、
`docs/REVERSE.md`（native 偏移与 Java API）、`docs/DECISIONS.md`（ADR）、`docs/TRACE.md`（日志格式）。

---

## 环境要求

| 项 | 要求 |
|---|---|
| 目标设备 | 一加 PJZ110 / ColorOS 17（Android 17, V17.0.0）**（native 偏移绑定此版本）** |
| Root | KernelSU 或 Magisk |
| 框架 | LSPosed（作用域须勾 `com.android.bluetooth`、`com.oplus.wirelesssettings`） |
| 构建机 | Linux x86_64 + Android SDK + NDK r27c + JDK 8+（详见 `START-HERE.md`） |

> native 的 7 个 hook 偏移是针对 **V17.0.0 的 libbluetooth_jni.so** 逆向得到的，
> 换 ROM / 换蓝牙库版本会失效，需要按 `docs/REVERSE.md` 重新定位。

---

## 安装（刷模块）

1. 下载 `release/LeaUnlock-ksu-v0.68-exp.zip`
2. 在 KernelSU / Magisk 里刷入，重启手机
3. LSPosed 里给 LeaUnlock 勾上作用域：`com.android.bluetooth`、`com.oplus.wirelesssettings`
4. 验证：
   ```sh
   sh /data/adb/modules/leaunlock/check.sh      # 版本 / hook 数
   sh /data/adb/modules/leaunlock/action.sh     # 当前配对表 + 合并结论
   ```
   日志在 `/data/misc/bluedroid/leaunlock_trace.log`。

**运行开关**：`/data/misc/bluedroid/leaunlock_config.txt`（`off` / `no_*` / `group_merge` / `quiet` 等，见 STATE.md §6）。

---

## 从源码构建

```sh
# ① LSPosed APK（推荐，不依赖 aapt2）
cd module && bash build_dex.sh          # → module/build/LeaUnlock-signed.apk

# ② native .so（必须用系统 /usr/bin/clang，不能用 NDK 自带 clang）
cd ../native && ./build.sh              # → native/leaunlock_native.so

# ③ 打 KSU 刷机包（module.prop 必须在 zip 根目录）
cp module/build/LeaUnlock-signed.apk ksu/payload/LeaUnlock.apk
cp native/leaunlock_native.so ksu/zygisk/arm64-v8a.so
cd ksu && zip -q -r -X ../LeaUnlock-ksu-vX.zip \
    module.prop customize.sh post-fs-data.sh service.sh \
    report.sh csis_merge.sh action.sh check.sh payload zygisk
```

> 脚本顶部写死了 `/workspace/sdkbuild`、`/workspace/ndk/android-ndk-r27c` 等路径，
> 换机器时改 `module/build*.sh`、`native/build.sh` 顶部的 `SDK=` / `NDK=` 变量即可。

---

## 目录结构

```
module/    LSPosed Java 源码（HookEntry.java 主逻辑 / Trace.java 日志）
native/    Zygisk native 源码（main.c，7 个 inline hook）
ksu/       KSU 模块脚本（module.prop / customize.sh / *.sh）
docs/      设计、状态、踩坑、逆向记录
tools/     逆向与抓取辅助脚本
release/   可刷的一体化 zip
```

---

## 免责声明

- 仅供**学习与个人研究**使用。修改系统蓝牙行为可能造成功能异常、耗电、甚至无法配对，风险自负。
- 本项目不包含任何厂商私有二进制（`libbluetooth_jni.so` / `Bluetooth.apk` 等），
  那些文件版权归原厂商所有，需自行从**你自己的设备**提取。
- native 中涉及对系统库的逆向偏移，仅为**互操作性研究**目的公开，不附带任何商业二进制。
- 请自行确认在你所在地区对设备进行此类修改的合法性与保修影响。

## 许可

MIT，见 [LICENSE](LICENSE)。
