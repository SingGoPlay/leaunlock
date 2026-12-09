# 给 AI agent 的约定（人类也可以看）

本仓库是 **LeaUnlock**：ColorOS LE Audio(LC3) 解锁模块（KSU/Zygisk + LSPosed）。
下面这些是踩过坑之后总结的"必须遵守"，违反会浪费一整天。

## 开工前必读（按顺序，都很短）

1. `START-HERE.md` —— 环境、构建、安装、验证、代码地图
2. `docs/STATE.md` —— **当前状态唯一事实来源**（范围已收敛为"只做第三方耳机"）
3. `docs/PITFALLS.md` —— 别再重犯（含"已验证行不通的假设"）
4. `docs/DECISIONS.md` —— ADR，为什么这么选
5. `docs/REVERSE.md` —— 只在动 native 时读

## 不要做的事

- **不要为 OPPO Enco X4 之类的自家耳机改代码**（ADR-008，相关 hook 已于 v0.54 删除）。
- 不要"开关式复活"已删除的试验代码；要重做就重新逆向，别从历史里捡。
- 不要在 `bt_config.conf` 上做"先 delete 再 rename"。
- 不要用开机早期的 `getBondState` 判断是否已配对。
- 不要把 Binder 进来的 `removeBond` 一律当用户操作（`uid=1000` 是系统）。

## 工作约定

- **临时文件一律放 `scratch/`**，不要堆在仓库根目录（白耗 token）。
- 构建：Java 用 `module/build.sh`；native 用 `native/build.sh`
  （**必须 `/usr/bin/clang`**，NDK 自带 clang 在 qemu 下会 `Illegal instruction`）。
- 改 native `.so` **必须重启手机**（Zygisk 缓存）；改 Java 只需重装 APK + 重启蓝牙进程。
- 打 KSU 包时 **`module.prop` 必须在 zip 根目录**，否则报 `specified file not found in archive`。

## 设备侧取证据（重要）

设备侧 shell **看不到命令输出**。做法：把输出重定向到**工作区挂载目录**，再用文件工具读回来：

```sh
W=/data/data/<宿主 App>/files/workspaces/<id>/files   # 工作区在设备上的路径
{ dumpsys bluetooth_manager; cat /data/misc/bluedroid/bt_config.conf; } > $W/leaudio/scratch/dev/x.txt 2>&1
```

不要拿本机数据去解释另一台手机的日志。

## 日志策略

当前是**排查期，日志全开**（`F_DEBUG` 默认 true，`quiet` 才关）。
Trace 单文件 10MB，轮转保留 `.1`/`.2`。等功能稳定后再删热点路径的 `logDebug`。
