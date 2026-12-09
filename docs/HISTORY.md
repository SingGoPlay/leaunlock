# 版本演进与关键发现（按时间，只记"改了什么 / 结论"）

> 细节原理见 `STATE.md`，踩坑见 `PITFALLS.md`。这里只留时间线，方便判断"这个坑是不是以前踩过"。

## 阶段一：从 0 到能跑 LC3（v13–v44）

| 版本 | 关键改动 | 结果 |
|---|---|---|
| v13 | 四道门全开：放行 + uuid + 策略 + 主动 connect | QCC3095 首次跑出 LC3 |
| v14 | 断开时把策略复位 0 | ❌ 连上就断（v15 删除） |
| v15 | uuid 条件注入 | ❌ 设置页开关永久消失（v21 修） |
| v17 | 未配对设备一律不碰 | 避免干扰正常配对 |
| v23 | 设置页 UI 助手（`com.oplus.wirelesssettings`） | 开关显隐可控 |
| v29–v30 | 能力判定认两代 ROM 字段；新配对耳机自动 connect | — |
| v35 | 减法：1021 → 861 行 | — |
| v36 | 运行时开关文件 `leaunlock_config.txt` | — |
| v37 | 修"开机不回连"：断开时恢复 A2DP/HFP 策略 | — |
| v41 | 混合耳机判据 + `dumpSelf` 自动抓取 | — |
| v42 | 同名归并 + 逐地址试连 | Sony 多条目时代 |
| v43 | `devOf()` 替代不存在的 `fromAddress` | — |
| v44 | 修 `getRemoteUuids` ↔ `getUuids` **无限递归**（点设备详情 ANR）；`majorClassOf` 按位取大类 | 手表排除才真正生效 |

## 阶段二：CIS 组队与稳定性（v45–v54）

| 版本 | 关键改动 |
|---|---|
| v45 | 掉线自动重连（3 次退避） |
| v46 | 修"设备名消失/图标闪"：`BluetoothDevice#getUuids` 也注入 |
| v47–v48 | 合并空值保护；合并节流补跑（修"第二只耳被丢"） |
| v49 | 修"蓝牙反复自动关闭"：组号以 `DeviceGroupBin` 为准 + 振荡保护 |
| v50 | 修"只有一只耳有声音"：策略按同组判断 |
| v51 | 代码审查修复：原子写配置、NPE、并发、备份 |
| v52 | 日志全开 + 10MB 轮转 |
| v53 | bond 状态改以事件表为准；Binder removeBond 区分 uid |
| **v54** | **删掉 OPPO 自家耳机的试验代码**（不再适配 X4） |

## 阶段三：2026-11-15 整晚（v0.55–v0.67）

### 修掉的 bug

| 版本 | 问题 → 修法 |
|---|---|
| v0.55 | `saveUserOn` 用 tmp+renameTo，失败只返回 false **且会先删旧文件** → 每次重启 userOn 都空 → 不回连。改直接写 + fsync + 日志 |
| v0.55 | 代表条目无脑选 `AddrType==0` → 经典条目解绑后，在跑的 LE 条目被判"非代表"不注入 uuid → 不激活没声音。改"LE 已连接 > 已配对 > AddrType==0" |
| v0.55 | `service.sh` 的 logcat 没加 `&` → `$!` 为空且 logcat 跟着死 pid 不退出 → 看门狗整体卡死（日志停更） |
| v0.56 | 设置页过滤掉 `DEVICE_TYPE_LE` 设备 → 配对成功却看不见。UI 进程 `getType()` 返回 DUAL |
| v0.56 | VCS 只连一次，之后断开 → 音量失效。`forceActive` 后 3/6/9 秒补连 |
| v0.57 | 重启蓝牙后没有任何事件触发 connect → 永不回连。心跳补连（90s 节流） |
| v0.58 | 心跳发现 LEA 策略不是 100 就跳过 → 根因是**开机被压成 0 后没人设回来**。改为自己设回 100 |
| v0.59 | 心跳对已连接设备也补连 → 打断链路。先查 `getConnectionState==2` |
| v0.60 | `bondStateOf` 查不到就默认 12 并固化进事件表 → `createBond` 守卫把**合法配对静默吞掉**（点未配对设备没反应）。新增 `strictBondStateOf`（查不到返回 -1） |
| v0.61 | LE Audio 耳机不接受经典配对（回 `PAIRING_NOT_ALLOWED`）→ 配对时把 transport 强制改成 2(LE) |

### 关键发现（本晚最有价值的部分）

1. **组 id 是运行时分配的**：
   ```
   LeAudio.getGroupId(A6:2A) -> 3
   LeAudio.getGroupId(37:2E) -> 4        ← 同一副耳机两只不同组
   ```
   改 `bt_config` 的 `DeviceGroupBin` **没用**（协议栈会改回，合并日志里出现"配置被协议栈改回 → 停止自动重启"）。

2. **正解是 `LeAudioService.groupAddNode(int gid, BluetoothDevice dev)`**，调用后立刻生效：
   ```
   ★ 把 A6:2A 从组 3 并到 4 -> true
   → handleGroupNodeRemoved(A6:2A, gid=3) → handleGroupNodeAdded(A6:2A, gid=4)
   → Num of devices: 2   Audio Locations: left + right
   ```

3. **但并组后彻底没声**：组配置是"单台时"定的 `One-OneChan`（1 条 CIS），
   2 台设备配 1 条 CIS → `cig state: NONE`、`ASE cis id = 255(无效)` → 一条 CIS 都建不起来。
   **这是当前唯一阻塞项**，解法见 `STATE.md` §7。

4. **音量链路其实是通的**：`VCS.setGroupVolume args=[3, 32]` 有下发；
   但 `Device Absolute Volume Map` 为空 → 绝对音量未启用，所以音量键改不到耳机。

5. **native 侧 7 个 hook 全部安装成功**，`detour G fired` 说明 GD 层白名单 hook 在跑 ——
   但它**不是** CSIS 读不到 SIRK 的原因（排除项，别再试）。

6. **环境等价性**：重建环境后重编出的 `.so` 与发行版 **sha256 完全一致**，
   dex 也是 101780 字节 → 工具链没问题，排除了"编译差异"这个变量。
