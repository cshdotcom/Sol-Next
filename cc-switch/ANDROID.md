# Codex Go 的模型配置

手机沿用原有模型配置页。仓库保留完整上游源码包、Android 适配补丁和 [MIT 许可](LICENSE)。版本和来源见 [UPSTREAM.md](UPSTREAM.md)。APK 运行 Kotlin 模块，预设由桌面源码生成。桌面系统托盘、其他桌面客户端的配置文件管理以及整个 Tauri 图形程序不随 APK 安装。

## 使用和迁移

- 原有模型卡片可继续使用。只有一张已配置卡片时，未单独设置的用途共享这张卡片。增加第二张后保留手动指定的用途。
- 在导入框粘贴供应商链接、供应商 JSON、手机备份或 SQL。文件入口还可读取 SQLite 主数据库。请使用完整备份，避免只复制正在写入的数据库。手机文件选择器限制为 64 MiB。
- 从桌面合并时，手机已有的对话选择优先。空白配置可以采用桌面标记为当前的 Codex API 供应商。桌面环境变量、官方登录状态和插件脚本不会转成手机凭据。导入前请确认来源可信。分享备份会去掉密钥、密钥片段和账户链接。
- 备用地址可在卡片编辑页点选。跨来源切换地址时需重新填写密钥。单张卡片的备用地址和多张卡片间的自动切换分别管理。
- 直连时只向所选模型发送。聚合时用配置卡片管理选择器里的供应商，默认配置始终保留。两种模式均关闭自动切换。
- 自动备用用于已选中的自有云模型。收到 HTTP 429 且没有开始输出时，新的纯文本请求才会按顺序尝试最多三个已加入队列的备用配置。旧卡片默认不加入备用队列。每次尝试使用目标配置自己的协议、模型和密钥。带工具结果、附件、历史回复或服务端续接标识的请求不会跨服务重发。官方订阅、官方 API、托管服务和本地端点不参加此切换。

## 还原源码并核验预设

使用 Node.js 24 或更高版本、Git 和 tar。在仓库根目录执行以下命令，离线还原 4.0.63 源码并应用 Android 补丁。默认目录为 `cc-switch/upstream/`。已有文件时脚本会直接退出并保留原内容。已有正确版本的开发目录可跳过还原。也可在命令末尾指定新的空目录供单独核对。

```sh
node cc-switch/restore-source.mjs
```

预设脚本固定使用默认还原目录。桌面旧版 4.0.55 的预设用于兼容原有选择。核验或重新生成预设前，将 [4.0.55 源码包](https://codeload.github.com/farion1231/cc-switch/tar.gz/82082b4c32a037206b04cfa071ebbde67ec785dd) 保存为 `codex-mobile/upstream/cc-switch-4.0.55.tar.gz`，SHA-256 为 `a8c84016e8268c487e22aeea311e52d6ad7aaa273c80a81e5420bf3c64a5beed`。脚本会先校验旧版文件。常规 Android 构建直接读取仓库里的预设。

用上游锁文件安装预设所需的依赖，包括 `smol-toml` 和 `zod`。首次安装可能需要网络。准备好依赖后可以离线核对预设及许可证。省略 `--check` 会重新写入这两个文件。

```sh
pnpm --dir cc-switch/upstream install --frozen-lockfile --ignore-scripts --prod
node scripts/solnext-cc-switch-presets.mjs --check
```

## 旧版预览包回归验证

以下步骤只适用于同一版本的 Aurora 1108 预览包。正式 OTA 升级需另行核验正式签名、版本号和补丁。


生成 Aurora 1108 ARM64 预览时先保留原 APK，然后使用空的 APK 输出目录。Android 增量打包可能保留已替换 ZIP 条目占用的空间。设置 Android SDK 路径和 JDK 17 后运行以下命令，校验签名、版本、体积、内嵌资源及源码。

```sh
bash cc-switch/verify-apk.sh build/ccswitch-before-623492879.apk app/build/outputs/apk/debug/app-debug.apk
```

在未登录的独立 ARM64 模拟器运行覆盖安装测试。先安装基线 APK 及本次构建的 Android 测试包，使用 `ccSwitchUpgrade seed` 写入独立测试目录。再以 `adb install -r -t` 覆盖安装新包，等源码同步完成，执行 `ccSwitchUpgrade verify`。两次仪器测试均应返回 `INSTRUMENTATION_CODE: -1`。

```sh
adb shell am instrument -w -e ccSwitchUpgrade seed ai.sol.next.aurora.test/ai.sol.next.MobileBrowserProbe
# Install the candidate over the baseline before verification.
adb shell am instrument -w -e ccSwitchUpgrade verify ai.sol.next.aurora.test/ai.sol.next.MobileBrowserProbe
```

这些检查不使用真实账号，无法证明外部服务可用性或真机交互效果。
