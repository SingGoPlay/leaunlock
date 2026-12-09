# LeaUnlock · 踩坑清单（别再重犯）

> 最后更新 2026-10-18。**每条都是实测踩过的**，不是推测。
> 「已验证行不通的假设」在最后一节 —— 别再试一遍。

---

## A. LSPosed / hook 安装

### A1. hook 会被重复安装 64 次
LSPosed 在**同一进程**内会对 `handleLoadPackage` 回调多次（实测 94 次），且可能用
**不同 ClassLoader** 加载模块 → `static` 变量不共享。

- ❌ `synchronized + static boolean` —— 只挡同 ClassLoader
- ❌ 文件标记 `createNewFile()` —— 实测仍被绕过（多副本并发 / 早期 `deleteOnExit` 被卸载触发）
- ✅ **`System.getProperties()`** —— JVM 级，跨 ClassLoader 唯一可靠

```java
synchronized (System.getProperties()) {
    if (getProperty(KEY) != null) return;
    setProperty(KEY, pid);
}
```

**症状**：`Reject hook registration ... already registered 64 times`。
**后果**：回调叠加 N 层 → 性能崩、日志重复、行为诡异。

### A2. 别用 `deleteOnExit()` 做标记
ClassLoader 卸载会提前触发删除，下一个副本又装一遍。

### A3. ColorOS 的类名要靠"完整调用链"抓，不能猜
猜错过一次：以为 `com.oplus.bluetooth.leaudio.OplusDualModeManagerImpl`，
实际是 **`com.oplus.bluetooth.btservice.OplusDualModeManagerImpl`**。
还有 `OplusBluetoothSmartAudioServer` 根本找不到类（30 次重试全 MISS）。

**做法**：在拦截点打印 `new Throwable().getStackTrace()` 的**完整类名**（`callerFull()`）。

### A4. 实现类不在 apk 里时，hook 接口
`IOplusDualModeManager` 在 dex 中，实现类由 `OplusFeatureList` 运行时提供。
hook **接口方法**（`public default void ...`）能覆盖所有实现，且 `findClass` 能成功。

### A5. 方法签名必须用 dexdump 核对
`getDualModeEnabled` 猜成无参 → `NoSuchMethodError: ...[]#exact`。
`disconnectLeaGroupForPreference` 不在 dex 里 → 无法 hook。

---

## B. bt_config / CSIS 组队

### B1. ⛔ 绝对不能自己造 SIRK
旧逻辑：一条 SIRK 都没读到时，用**地址正序重复**拼一个。
**后果**：与真实 SIRK 不同 → 两只进不同组 → **单耳 + 严重底噪**。

```
假 SIRK: aabbcc000004 aabbcc000004 aabbcc0000     ← 地址重复 3 次
真 SIRK: 0ffd49c7c67db5ae2f2d1be01509c340       ← 耳机自己报的
```

对策：读到 0 条就**跳过**，等连一次读到真值；历史假值自动识别并丢弃。

### B2. OPPO 的真 SIRK 是"地址倒序"，不是正序
```
地址 AA:BB:CC:00:00:03  → 真 SIRK = 0ffd49c7c67d 0ffd49c7c67d 0ffd49c7c6  （倒序重复）
```
所以"地址正序重复"这个假值判据**不会误伤 OPPO**。改判据时务必保持这个区分。

### B3. 两个真 SIRK 不同 ≠ 一定要合并
那是两套耳机。**不能拿第一条覆盖第二条**（会改掉真值）。
v0.33 起：组内 ≥2 个不同真 SIRK → 跳过并记日志。

### B4. 组号必须统一
实测：SIRK 相同但组号 `03`/`02` → 协议栈仍分成两组。

### B5. `DeviceGroupBin` 不能缺
ColorOS 用它判断"这个组是否有效"，缺失可能导致第二只耳被清理。
合并时用同组已有值补齐（v0.31）。

### B6. rank 必须唯一
两只都报 `01` → ASE 互相抢占。

### B6.5 合并的节流会吃掉第二只耳
`runAutoMerge` 原本 `if (now - sLastMerge < 30000) return;`。
两只耳机**先后配对**（典型间隔 3–10 秒）时：
- 第一只触发合并（此时第二只还没配对完 → 只看到 1 条 → "无需合并"）
- 第二只的合并请求**被节流直接 return**，连日志都不留

结果：第二只永远没有 `CsisSetInfoBin` → 协议栈给它单独建组 → **只有一只耳有声音**。
v0.48 起：节流期内记为待办，窗口过后补跑；开机也补一次。

### B6.6 组号必须与 `DeviceGroupBin` 一致，否则设备会反复重启蓝牙
实测：合并把两只的 `CsisSetInfoBin` 写成组号 **03**，而 `DeviceGroupBin` 仍是 **02**。
两个字段不一致 → ColorOS 认为组无效 → 反复重置 → **蓝牙自动关闭/重启**，
用户表现为"连上一会儿蓝牙就自己关了"。

**规则**：`CsisSetInfoBin` 的组号字节必须等于 `DeviceGroupBin` 第 5–6 字符。
v0.49 起一律以 `DeviceGroupBin` 为准（它是 ColorOS 自己的簿记）。

另加**振荡保护**：同一份改动连续出现两次 → 停止自动重启并记 VERDICT，
否则 改→重启→改→重启 会变成死循环。

### B7. 协议栈实际 gid ≠ `CsisSetInfoBin` 里的组号
`csis_client` 连接时会自行归组，`DeviceGroupBin` 只是 ColorOS 的簿记。
不要用"文件里的组号"推断运行时 gid，要看 `dumpsys`。

---

## C. 策略 / 断链（ColorOS 特有）

### C0. ⛔ 别用 `AdapterService#getBondState` 在开机早期判"是否已配对"
2026-10-18 22:43 实测：蓝牙刚起来（`hooks installed` 后 1 秒内），
对已配对的红米两只耳 `getBondState` 返回 **10(NONE)**，而 2 秒后同一调用返回 12。

后果链（这是"红米被删配对"的真凶）：
```
isLeAudioAllowed() 返回 false  → ColorOS 认为"不是 LE Audio 设备"
  → 我们把设备当"外人"，removeBond 守卫也失效（要求 bond==12）
  → ColorOS 清理逻辑解绑
```

**对策**：以 `AdapterProperties#onBondStateChanged` / `getBondedDevices` 维护的
**权威事件表** `BOND_EVENT` 为准；查不到事件时按"已配对"处理（保守）。
`engaged()` 接受 11(BONDING)/12，只有**收到过 10 事件**才算未配对。

### C0b. ⛔ Binder 进来的 `removeBond` 不等于"用户点了取消配对"
22:43:44 实测：`uid=1000 (system)` 通过 Binder 请求解绑红米主耳。
旧逻辑把**任何** Binder 入口的 removeBond 都当用户操作 → 放行 → 整组配对被删。

**对策**：记录 `Binder.getCallingUid()` + `getPackagesForUid()`；
只有 `uid >= 10000`（普通应用，如设置界面）或包名含 settings/systemui 才算用户操作。
`uid 1000/1002` 一律走"系统清理"分支（该拦就拦）。
标记还要带 **15 秒时限**，别永久放行。

### C0c. ⛔ 已配对设备被再次 `createBond(transport=2)` → bond 会被打掉
22:43:44.752 实测：对已配对的 `AA:BB:CC:00:00:02` 发起 LE 重绑，
结果 `status=0x09 FAILED_ON_NOT_LE` → `BondStateMachine#clearPermissionsAndPolicies`
→ 策略 `-1`、bond 变 10、整组解绑。

**对策**：`BondStateMachine#createBond` 里，若 `bond==12 && isLea(addr)` → 直接
`p.setResult(TRUE)` 假装受理、不执行（新配对/重配对时 bond 是 10，不受影响）。

### C1. 把策略 0 改回 100 → 触发 132 次重试
调用方看到"设置成功但值没变" → 认为失败 → 反复重试 → 最终协议栈强行断开。

### C2. 放行策略 0 → 协议栈自己拆 ACL
拦 `LeAudioService.disconnect` **拦不住**：拆链路是协议栈看到"策略=0"后的自主行为。
（对 OPPO 耳机是致命的；对第三方耳机当前仍用这条路，因为验证可用。）

### C3. 第三种做法：吞掉写入（`p.setResult(TRUE)` 不执行原方法）
调用方认为成功 → 不重试；值保持 100 → 不拆 ACL。
**v0.54 已删除**：这是 OPPO 专用试验，而且"吞掉"会让 ColorOS 后续状态机判据失配。

### C4. 断链入口不止一个（已找到 5 个）
1. ~~`OplusDualModeManagerImpl#handleEarbudsGameLowLatencyRequest`（游戏低延迟）~~ **v0.54 删除 hook**
2. 低延迟状态机 `BluetoothLowLatencyStateMachine → setActiveDevice(null)`（仍拦）
3. `A2dpService#setConnectionPolicy → LeAudioService.disconnect`（仍拦）
4. `HeadsetService#setConnectionPolicy → LeAudioService.disconnect`（仍拦）
5. ~~`OplusLeAdapterService#disableBrEdrProfiles / disableLeAudioProfiles`~~ **v0.54 删除 hook**

**修好一个还会断** —— 别以为找到唯一根因了。
**但别用"源头拦截"去堵第 1/5 条**：它们把第三方路径也一起带偏（见 C0 系列）。

### C5. `setActiveDevice(null)` 会直接毁掉播放
调用后 2ms 内组变 `IDLE`，随后 `ISO disconnection reason 0x16 (LOCAL_HOST_TERMINATED)`。

### C6. `VOLUME_CONTROL` profile 被停 → 音量条能拖但声音不变
表现：最低音量仍然最大声（只剩 0 和最大两档）。
对策：`userOn` 非空时拒绝 `setProfileServiceState(VOLUME_CONTROL, OFF)`。

### C7. 连接"假成功"
`connectLea` 返回 `state=0 gid=1`（未连接但已有组号）曾被判成功 → 不再重试。
**判据只认 `state==2`。**

---

## D. 日志 / 报告

### D1. `logcat --pid` 在蓝牙重启后会漏挂
必须加看门狗：文件 60 秒无增长就重挂（v0.36）。

### D2. 报告时间对不上 = 白分析
先看 `logcat.txt` 最后一行时间 vs 报告生成时间。差得多，说明关键时段没抓到。

### D3. 设备侧执行看不到输出
MCP shell 必须 `{ ... } > /path/log 2>&1`，再回工作区读文件。

### D4. 先确认进程 pid 与模块版本匹配
`安装完毕 ... pid=xxx 标记=true` 与 `module.prop` 版本对得上，日志才有效。
否则拿到的是**旧进程**的日志（我们在这上面浪费过好几轮）。

---

## E. 环境 / 构建

| 坑 | 说明 |
|---|---|
| NDK 自带 clang | qemu 下 `Illegal instruction`，**必须用 `/usr/bin/clang`** |
| 改 native 后只重启蓝牙 | 无效，Zygisk 缓存模块代码，**必须重启手机** |
| KSU 刷包 `specified file not found` | zip 多套一层目录，`module.prop` 必须在 zip 根 |
| 临时文件堆根目录 | 白耗 token，一律放 `scratch/` |
| `report.sh` 模块版本为空 | 待修（读 `module.prop` 路径问题） |

---

## F. ❌ 已验证行不通的假设（别再试）

| 假设 | 实测结果 |
|---|---|
| SIRK 缺失时自己造一个就能合并 | 造成单耳 + 底噪，根因级错误 |
| 把策略 0 改回 100 能保住连接 | 132 次重试后被强行断开 |
| 拦住 `disconnect()` 就能保住 ACL | 协议栈按策略自行拆链路，拦不住 |
| 用 `synchronized`/文件标记挡重复 hook | 跨 ClassLoader 无效，只有 `System.getProperties` 有效 |
| 猜 `com.oplus.bluetooth.leaudio.*` 类名 | 实际在 `com.oplus.bluetooth.btservice.*` |
| `handlePreferenceChanged` 是入口 | 找不到该类；真正的入口是接口方法 |
| nRF Connect 抓 SIRK | 不需要，`bt_config.conf` 里直接有 |
| OPPO 耳机只要拦住断链就能用 | 5 个入口轮流触发，2026-10-18 已放弃适配 |

---

## G. 判断"耳机到底支不支持 LE Audio"（先做这一步，别急着改代码）

2026-10-19 实测 REDMI Buds 4 Pro：用户开 LC3 后一直 `state=0 gid=-1`，
查下来**耳机侧根本没有 LE Audio 能力**，不是模块 bug。

判据（**任意一条为假，就基本可以断定不支持**）：

| 检查 | 命令 / 位置 | 支持时应看到 |
|---|---|---|
| LE 配对算法 | `dumpsys bluetooth_manager` 的 Bonded devices | `[Pairing Algorithm BR/EDR: x **LE: 3**]`，不支持则是 `LE: N/A` |
| LE UUID 段 | 同上 | 多一行 `[LE UUIDs]: ...184e...1844...` |
| LE 长期密钥 | `bt_config.conf` 该设备段 | 有 `LE_KEY_PENC` / `LE_KEY_LENC` 等 |
| LE Audio 服务记录 | `bt_config.conf` 该设备段 | 有 `ServiceLe = ...1844...184e...`、`SinkPacsBin`、`gatt_client_flag` |
| 广播 | `leaunlock_trace.log` 里的 `S4.ADV` 行 | 出现 `广播含 0x184E` |
| SDP | 日志 `S4.UUID sendUuids ...` | `leaSvc=true` |

**反例（Buds 4 Pro 的现场数据）**：
```
[ DUAL ] [Pairing Algorithm BR/EDR: 1 LE: N/A] [ACL BR/EDR:N LE:N]
[BR/EDR UUIDs]: 1108 110b 110e 111e ff01 32bf2fe6      ← 没有 [LE UUIDs] 这一行
sendUuids ... leaSvc=false a2dpSnk=true
bt_config: 无 ServiceLe / 无 CsisSetInfoBin / 无 DeviceGroupBin / 无 LE_KEY_*
```

**结论口径**：模块只能"解锁 ColorOS 的限制 + 让开关出现"，**不能给耳机加硬件能力**。
开关出现 ≠ 能连上。遇到"开了没反应"的耳机，先按上表判能力，再谈修 bug。

---

## H. 环境 / 通道（2026-11-15 重装后实测）

- **rootfs 被重置过**：`python3/unzip/binutils/clang/javac` 全没了。重建命令见 `docs/STATE.md` §4 与下方配方；
- **Google 源不通**（`dl.google.com` 超时）→ 用 `mirrors.cloud.tencent.com/AndroidSDK`；
  **镜像会中途断流**（`curl: (18) Transferred a partial file`）→ 必须 `curl -C -` 断点续传 + 重试循环，
  下完用 `python3 -c "zipfile.ZipFile(...)"` 校验；
- **Xposed API** 在写这份文档时只能从阿里云 jcenter 镜像取：
  `https://maven.aliyun.com/repository/jcenter/de/robv/android/xposed/api/82/api-82.jar`；
- **aapt2/zipalign 是 x86-64 程序**，arm64 rootfs 缺 `/lib64/ld-linux-x86-64.so.2`，
  `apt` 的 amd64 源在 ubuntu-ports 上不存在 → **只改 Java 时用 `module/build_dex.sh`**（不碰 aapt2）；
- **签名必须 v2+**：`apksigner` 要显式 `--v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true`，
  否则 Android 17 报 `INSTALL_PARSE_FAILED_NO_CERTIFICATES`；
- **设备上没有 `python3`**，也没有 `fold`；`am force-stop` / `svc bluetooth` / `cmd bluetooth_manager`
  有时返回 `Failed transaction (2147483646)` → **改蓝牙状态一律用 `kill -9 $(pidof com.android.bluetooth)`**；
- **日志被刷屏**：`UserAwareMgr: event can not be released` 每秒几十行 → 必须 `logcat --pid=$(pidof com.android.bluetooth)`；
- **工作区目录权限**：新建目录默认 `700 root`，App（u0_a752）读不到 → `chmod -R a+rwX /workspace`；
- **设备↔工作区通道**：`/data/user/0/me.rerere.rikkahub/files/workspaces/<id>/files` 就是 `/workspace`，
  root 可直接 `cp` APK 到 `/data/local/tmp` 再 `pm install`；反方向用 `transfer_export` 拿 URL 再
  `python3 urllib` 拉（容器是独立网络命名空间，设备 curl 不到容器里的 http server）。

## I. LE Audio 组队（2026-11-15 踩到，代价最大）

| # | 坑 | 现象 | 结论 |
|---|---|---|---|
| I1 | 以为组号来自 `bt_config.DeviceGroupBin` | 改完重启就被改回，日志出现"配置被协议栈改回 → 停止自动重启" | ❌ **组 id 是运行时分配的**，改配置治不了 |
| I2 | 用 `LeAudioService.groupAddNode(gid, dev)` 并组 | 立刻生效：`handleGroupNodeAdded`、`Num of devices: 2`、left+right | ✅ **这才是正解** |
| I3 | 并组后以为能直接出声 | `One-OneChan`（1 条 CIS）配 2 台设备 → `cig state: NONE`、`ASE cis id=255` → **两只全哑** | 必须让组按 2 台重新协商成 2 条 CIS（`setCodecConfigPreference` 或整组 reconnect） |
| I4 | `createBond` 守卫用保守 bond 判断 | 查不到就默认"已配对"并固化进事件表 → **点未配对设备毫无反应** | 用 `strictBondStateOf()`（查不到返回 -1） |
| I5 | 让 LE Audio 耳机走经典配对 | 弹"无法连接，该设备不允许配对"（`PAIRING_NOT_ALLOWED`） | 配对时把 transport 强制成 2(LE) |
| I6 | 刷 zip 后以为装的是最新 APK | 重启后 trace 显示旧版本 | **`customize.sh` 会把 `payload/LeaUnlock.apk` 装上去**，版本以 zip 为准 |

## J. 已排除的假设（别再试）

- ❌ GD 层 `isLEAudioDeviceInWhiteList`（`0x77a6fc`）是 CSIS 读不到 SIRK 的原因 ——
  加了 hook 后 `detour G fired`，但 `CsisSetInfoBin` 仍为 0 条；
- ❌ `persist.bluetooth.leaudio.bypass_allow_list` —— 这版库里根本没有这个属性；
- ❌ `OplusAutoPairingWhiteList` 是副耳绑不上的闸门 —— 实测该白名单从未被查询；
- ❌ 用 `bt_config` 的 `DeviceGroupBin` 统一组号 —— 会被协议栈改回。
