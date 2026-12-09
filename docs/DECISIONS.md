# LeaUnlock · 决策记录（ADR）

> 只记"为什么这么选"，实现细节看源码。按时间倒序。

---

## ADR-008 · 2026-10-18 · 放弃 OPPO 自家耳机适配

**决策**：不再为 OPPO Enco X4 等自家耳机投入。目标收敛为"第三方耳机"。

**v0.54 追加（2026-10-19）**：按用户要求**把这些试验代码彻底删掉**，不再"保留但关闭"。
删除清单见本 ADR 末尾「已删除」。

**背景**：X4 反复"连上就断"。深挖后发现 ColorOS 对自家耳机走一套强控逻辑：
认定"该切到 LE-only"→ 把 A2DP/HFP 策略写 0 → 协议栈拆 ACL → LE 一起断。

已定位并处理 5 个独立入口，但每修一条就冒出下一条：

| # | 入口 | 处理 |
|---|---|---|
| 1 | `IOplusDualModeManager#handleEarbudsGameLowLatencyRequest` | hook 接口，跳过 |
| 2 | `OplusDualModeManagerImpl#...`（实现类） | hook 实现类，跳过 |
| 3 | `BluetoothLowLatencyStateMachine → setActiveDevice(null)` | 拒绝 null |
| 4 | `A2dpService/HeadsetService#setConnectionPolicy → disconnect` | 拦截 |
| 5 | `OplusLeAdapterService#disableBrEdrProfiles` | 跳过调用 |

**理由**：
- 收益低：OPPO 耳机本就有官方支持，用户可用官方通路
- 成本高：入口数量不确定，协议栈行为随 OTA 变化
- 有风险：这些 hook 会影响第三方路径，得不偿失

**已删除（v0.54，2026-10-19）**：
- `OplusLeAdapterService#disableBrEdrProfiles / disableLeAudioProfiles` 跳过 hook
- `OplusDualModeManagerImpl#handleEarbudsGameLowLatencyRequest` hook
- `IOplusDualModeManager#handleEarbudsGameLowLatencyRequest` hook
- `swallow_policy_zero` 配置与"吞掉策略写 0"分支
- `ksu/third_party.sh`（`persist.bluetooth.3rd_earbuds_vendor` 试验工具）

**保留（不是 OPPO 专属，第三方也要用）**：
- `isLowLatencyDisconnect()` 仍在 `LeAudioService.disconnect` 拦截里 —— 删掉入口 hook 后，
  低延迟状态机真的会跑起来，这层兜底反而更重要
- `setActiveDevice(null)` 拦截：任何设备被低延迟状态机摘掉都会断链

**撤销方式**：不要再"开关式复活"。如果将来真要支持自家耳机，重新做一遍逆向，
不要把这批 hook 从 git 历史里捡回来（它们把第三方路径也一起带偏过）。

---

## ADR-007 · 2026-10-18 · 用 JVM 属性做 hook 安装守卫

**决策**：`installTraceHooks` 的守卫改用 `System.getProperties()`。

**背景**：LSPosed 对同一进程多次回调 `handleLoadPackage`（实测 94 次），且可能用
不同 ClassLoader 加载模块。`static` 变量不共享；文件标记也被绕过。结果 hook
被叠 64 层（Xposed 上限），日志里 `Reject hook registration ... 64 times`。

**备选**：
- `synchronized + static`：❌ 只挡同 ClassLoader
- 文件标记：❌ 实测失效
- `System.getProperties()`：✅ JVM 级，跨 ClassLoader 共享

---

## ADR-006 · 2026-10-18 · 不再自造 SIRK

**决策**：读不到真 SIRK 时跳过合并，绝不自造。并自动识别历史假值。

**背景**：旧版用"地址正序重复拼接"造 SIRK。假值与耳机真实 SIRK 不同 →
两只进不同组 → 单耳 + 严重底噪。用户报告"底噪严重"即由此引起。

**判据**：正序重复 = 我们造的假值。OPPO 真 SIRK 是**倒序**重复，不会撞。

---

## ADR-005 · 2026-10-18 · 策略写 0 的处理：放行 + 拦 disconnect

**决策**：默认**放行**策略写 0，靠拦 `LeAudioService.disconnect` 保护。

**背景**：三种做法都试过。

| 做法 | 调用方看到 | 值 | 后果 |
|---|---|---|---|
| 改回 100 | 成功但值没变 | 100 | 重试 132 次后仍断 |
| 放行 0 | 成功 | 0 | 协议栈拆 ACL（对 OPPO 致命） |
| 吞掉写入 | 成功 | 100 | 不重试不拆 ACL（OPPO 专用，opt-in） |

第三方耳机在"放行"路径下验证可用（REDMI 立体声），故默认沿用。

---

## ADR-004 · 2026-10-18 · 连接成功只认 `state == 2`

**决策**：`connectLea` 的成败判据从 `(state==2 || gid!=-1)` 改为 `state==2`。

**背景**：X4 出现 `state=0 gid=1`（未连接但已有组号）被判成功 → 不再重试 → 卡死。

---

## ADR-003 · 2026-10-17 · 合并时补齐 `DeviceGroupBin`

**决策**：写 `CsisSetInfoBin` 的同时，用同组已有值补齐 `DeviceGroupBin`。

**背景**：`DeviceGroupBin` 是 ColorOS 判断"组是否有效"的簿记。缺失时第二只耳
可能被当无效组清理（掉绑定）。

---

## ADR-002 · 2026-10-17 · 组号必须统一

**决策**：合并时强制统一 `CsisSetInfoBin` 的组号字节，不只统一 SIRK。

**背景**：实测 SIRK 相同但组号 `03`/`02` 时，协议栈仍分成两组。

---

## ADR-001 · 2026-10-16 · 日志用 `logcat --pid` 而非全量

**决策**：只跟随蓝牙进程日志。

**背景**：全量抓取被 `com.oplus.remotecontrol` 的 SecurityException 崩溃循环
灌满（14k 行 / 12MB），协议栈日志全被挤掉。
