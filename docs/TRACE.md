# 全链路日志（v45 / native v0.12）

目标只有一个：**把日志发回来，agent 立刻能判定 LC3 为什么连不上。**

## 1. 怎么拿日志（用户视角，一条命令）

```sh
# root
sh /data/adb/modules/leaunlock/report.sh
# → /sdcard/Download/leaunlock_report_<时间>.tar.gz   ← 直接发这个文件
```

报告里包含：

| 文件 | 内容 |
|---|---|
| `leaunlock_trace.log` | ★ 全链路追踪（Java + native 同一个文件，按时间对齐） |
| `logcat.txt` | 开机起自动抓的协议栈日志（SMP / L2CAP / LE Audio 的原始证据） |
| `leaunlock_dump.txt` | 配对表 + 每个设备的 uuid / 策略 / LEA 状态 + 整份 bt_config.conf |
| `dumpsys_bluetooth_manager.txt` | 组 / CIS / ASE / Codec |
| `dumpsys_audio.txt` | 音频路由视角 |
| `leaunlock_config.txt` / `_targets.txt` / `_outputonly.txt` | 当时的运行时开关 |
| `props.txt` / `uname.txt` / `uptime.txt` | ROM 指纹（判断是否 OTA 过） |

logcat 抓取由模块的 `service.sh` 在**每次开机**自动启动（`logcat -r 4096 -n 3`，最多 12MB，自动轮转）。
临时关闭：`touch /data/adb/leaunlock/no_logcat`。

## 2. 日志格式

```
16:59:10.615 18083[lea-tr-bonded] S1.BONDED   [AA:BB:CC:00:00:01] name=BX1 major=0x400 bond=12 type=3 headset=true leaAllowed=false leaState=0 gid=1 pol HFP=100 A2DP=100 LEA=0 VC=0 uuids=[1101,A2DP-Snk,AVRCP-Ctl,HFP-AG]
└ 时间        └ pid[线程]        └ 阶段标签      └ 内容
```

阶段标签（grep 用）：

| 标签 | 覆盖的环节 | 关键行长什么样 |
|---|---|---|
| `S0.INIT` | 模块加载、hook 安装结果、配置 | `hook OK/MISS/FAIL` 逐条 |
| `S1.BONDED` | **配对列表**（开机 / 每次变化 / 手动） | `[MAC] name= bond= type= headset= leaAllowed= leaState= gid= pol HFP/A2DP/LEA/VC= uuids=` |
| `S2.PAIR` | **开始配对**、取消、解绑 | `★ createBond 发起` / `BondStateMachine.createBond -> true` |
| `S2.BOND` | 配对结果（native 回调，含 HCI 原因码） | `status=0x05(AUTH_FAILURE) hciReason=0x06(PIN_OR_KEY_MISSING)` |
| `S3.SMP` | SMP 交互（走到这里说明真的进了 LE 配对） | `sspRequest` / `pinRequest` |
| `S4.UUID` | SDP / UUID 结果 | `uuids=[...,LEAUDIO/ASCS,PACS,CSIS,VCS]` |
| `S4.ADV` | **native 发现闸门**（广播里是否有 184E、是否被强制放行） | `addr=.. 广播含 0x184E -> 加入放行缓存` |
| `S5.CONN` | LE Audio 连接链 | `connect(x) -> true/false`、`☆ JNI onConnectionStateChanged state=2` |
| `S5.GATT` | 服务发现 | `getService(CSIS) -> null(该服务不存在)` |
| `S6.GROUP` | 组 / 节点 / CIS | `☆ JNI onGroupStatus gid=1 status=2` |
| `S6.CSIP` | 套装协调（双耳） | `CsipSetCoordinator.connect -> ` |
| `S7.CODEC` | 编解码协商 | `onAudioConf` / `当前编解码 in= out=` |
| `S8.AUDIO` | **最后发出声音**（音频通路） | `handleAudioDeviceAdded`、`setActiveDevice`、`AudioManager.setCommunicationDevice`、`setMode(2)` |
| `S9/VERDICT` | 自动结论（保守，只陈述本轮证据） | `VERDICT addr=.. 配对失败 status=.. 这就是根因行` |
| `NATIVE` | native 加载 / hook 安装 / 偏移不匹配 | `install: 6 ok / 0 failed base=0x..` |

## 3. 典型失败怎么读（给我省一步）

| 看到什么 | 结论 |
|---|---|
| `S2.BOND ... hciReason=0x06(PIN_OR_KEY_MISSING)` | 对端留有旧密钥 / 手机侧没有该设备的 LE_KEY → 只能重置耳机后再配对 |
| `S2.BOND ... status=0x05(AUTH_FAILURE)` | 密钥不匹配（同上，更偏"两边记录的 key 不同"） |
| `S2.BOND ... hciReason=0x3E(CONN_FAILED_TO_BE_ESTABLISHED)` | 链路都没建起来：距离/干扰/对端不接受连接 |
| 有 `S2.PAIR ★ createBond` 但完全没有 `S2.BOND` | 协议栈没启动配对（策略/白名单/未在配对表） |
| `S5.CONN connect(x) -> false` | 协议栈直接拒绝发起连接（通常是策略不是 100，或设备不在组里） |
| `S5.GATT getService(CSIS) -> null` | 对端没暴露 CSIS/PACS → 双耳组不可能成型 |
| `S6.GROUP onGroupStatus status!=1/2` | 组没建立：CIS 没成型（加密/CSIS/链路问题） |
| 有 `deviceConnected` 但没有 `handleAudioDeviceAdded` | 连上了但音频通路没建（codec 配置失败，看 `S7.CODEC`） |
| `S8.AUDIO setMode` 一直不是 2/3 且没有 `handleAudioDeviceAdded` | 声音还走手机外放 |
| `NATIVE hook 失败 ... 序言不匹配` | ROM OTA 过，native 偏移要重新定位（见 REVERSE.md） |

## 4. 维护

- Java 侧：`Trace.t(类别, 文本)`；异常一律 `Trace.err(...)`；结论用 `Trace.verdict(...)`。
- 文件固定 `/data/misc/bluedroid/leaunlock_trace.log`（>6MB 自动转 `.1`）。
- 高频路径（`getRemoteUuids`、ADV 过滤）**禁止**无条件写盘：native 每个 detour 对每个地址只记一次。
- 写文件失败会自愈（删掉 root 遗留的 0600 文件重建），失败也不会影响蓝牙。
