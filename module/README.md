# LeaUnlock LSPosed 核心

当前版本：**v42，已验证**。

功能：

- 为耳机注入 LE Audio/VCS UUID；
- 放行 ColorOS LE Audio 白名单与 profile policy；
- 用户手动打开 LC3 后主动连接；
- 同名多地址归并并逐地址尝试；
- LEA 断开时恢复 A2DP/HFP policy。

构建：

```sh
cd /workspace/leaudio/module
bash build.sh
```

产物：`build/LeaUnlock.apk`，与根目录 `LeaUnlock-v42.apk` 当前 sha256 一致。

LSPosed 作用域：

- `com.android.bluetooth`
- `com.oplus.wirelesssettings`

详细使用说明见项目根目录 `README.md`。历史版本说明见 `docs/FINDINGS_v*.md`。
