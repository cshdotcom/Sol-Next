# codex go 0.3.5 · 使用和构建

## 用一句话开始

在聊天框说出目标。明确的手机操作由设备执行，需要插件的工作会显示可用工具与所需授权。已有会话的补充要求会保留在原任务中。在新版首页直接打开「工作区」「任务」或「成果」。在「工作区」里可以使用「执行与教学」，也可以直接输入“工作区”“任务中心”或“值守模式”。

输入“技能模板”可直接用随应用提供的 12 个模板。也可以在手机上打开[技能模板库](https://solnext.app/recipes/)，先阅读用途和输入要求，再选择导入。参数、账号授权和实际结果需要分别确认。可在仓库查看[模板源文件](../recipes/)。

- **多屏查询**　试试“去京东和淘宝查询同一款商品的价格”。先看分工，再选择单屏、多屏或取消。30 秒没有回应时默认单屏。普通多项队列运行中可以输入“切回单屏”。已经在执行的操作先收尾，后续步骤排队进行。
- **逐步执行**　在工作区的「任务规划」中规划，或打开「执行与教学」逐行编辑要求。审阅步骤后才开始执行。可将流程保存为本地技能。输入“教你一个流程：出差前核对；1. 查看今日安排；2. 查找{{城市}}明天的天气”，可在审核页填写城市并核对两行实际指令。替换尚未执行的步骤会保留既有完成记录。实际回执与计划分开显示。结果不确定的写入需要先核实，避免重复操作。
- **任务中心与悬浮窗**　查看当前阶段、各屏状态和已核验结果，选择具体执行屏再输入补充指令。可以接管、交还或停止该屏。未完成的独立查询符合恢复条件时，可使用“只重试未完成项”。
- **悬浮窗手势**　单击展开，双击或长按进入语音输入，截图从展开卡片获取。上滑查看选中的屏，左右滑动切换，向下滑动收起。拖入文字或一张已授予读取权限的图片先生成草稿。向执行中的分屏补充图片时，发送的是你确认过的提取文字。
- **消息值守**　先试跑规则，例如“营业时间 => 您好，我们每天 9 点至 18 点营业。”。试跑不会发送消息。授予通知读取权限后，从有效且可回复的通知中选择一个会话，配置生效时段。默认只生成草稿。明确勾选或确认后才能开启 30 分钟模板自动回复。模型建议需要单独审核。通知被撤回、身份不符、多个规则冲突、出现敏感内容时不会自动回复。系统接受发送请求不能证明收件人已收到。请先使用测试账号并遵守平台规则。
- **成果与版本**　导入自己选择的文件，登记来源，校验或恢复为新副本。报销核对接受 UTF-8 CSV，检查重复记录、日期和金额，分币种合计。点击“图片票据核对”，每批最多导入 12 个文件，PDF 每份取前 3 页，单次最多 36 页。识别后需对照原件修正并逐项确认，重复项请明确排除，再导出 CSV 和来源核对报告。未导出的修改只保留在当前面板内。在票据核对页主动选择系统日历并授权，或单独选择 ICS 文件后，按所选时区对照票据日期，匹配只提供候选。系统日历为应用级只读授权，其他日程查询也可使用。可在 Android 系统设置中撤回。仅使用 ICS 不需要授权系统日历，ICS 重复事件及例外尚未展开。票据原件和报告保存在设备的应用目录，多账号共用设备时请留意。网页摘录与表格导出从内置浏览器的工具栏进入。在浏览器中确认要研究的标签均为公开内容后，可一次采集至多 6 个已打开标签，或逐页收集至多 12 页。报告列出差异、来源站点、采集时间、页面指纹与未完成项。金额不跨币种折算。
- **记忆与行程**　“记住工作出行记忆7天：住宿预算每天300元”“查看工作出行记忆”“参考工作出行记忆，帮我整理明天的安排”。更改出发日期时可以先核对每段行程和过夜日期。在当前会话完成过结构化查询后，可以单独改一站的景点或晚数，检查受影响的后续日期。只沿用近 5 分钟仍满足约束和依赖条件的结果。对旧记录请检查原文日期。行程对照表没有实时余票或预订效力。
- **电脑工作台**　连接自己的电脑后再发送指令。发送前复核目标、目录和内容。电脑工具、Git 状态和差异依赖配置与配对端能力。桌面服务要求本机确认时，请在电脑上处理。工作台可导出脱敏交接记录。电脑退出码为零后还需检查实际成果。停止本机跟踪不会终止电脑进程。

## 模型与工具

本机包含 OpenAI Codex CLI 0.173.0。对话和只读规划可以使用 codex go 配置的模型。原生工具模式另有自己的认证、工作区和技能目录。它能使用的登录方式、MCP 服务、插件和系统命令取决于设备、账号、插件授权和运行环境。用户触发操作时界面会说明涉及的配置。codex go 与 OpenAI 没有隶属关系。

内置的是锁定版本的 [OpenAI 插件目录](https://github.com/openai/plugins/tree/31d70cc1dabdeb08f4e12e9b2209de4d262e7f96)。仅在选择插件后获取它的文件。62 个目录型条目支持直接拉取并核对文件，3 个外部来源另依赖 Git 或适用的运行环境。登录、付费、网络服务、第三方脚本和桌面专用程序不随 APK 提供。请只安装信任的扩展。通过 MCP 对接的工具可以有自己的权限和费用。

沿用 0.3.4 的常用模型设置。按任务需要使用当前模型或本机工具，支持图像的服务可能收到任务相关截图。使用纯文本模型时，本机仍能分析控件、文字、画面结构和变化，受支持设备还可利用已经就绪的系统图像描述能力。图像分类和遮挡跟踪提供线索，不能独立证明点击生效、商品存在、游戏获胜或订单完成。

App 支持 36 个语言选项，包含手工词条、动态模板和可下载的本地翻译模型。额外语言资源默认在 Wi-Fi 下准备。离线、缺失语言包或服务端返回内容可能仍出现其他语言。用户原文、历史记录和文件正文不随界面语言自动翻译。

## Android 构建

Build with JDK 17, Android SDK 36, the NDK configured in Gradle, Rust and the required Android Rust targets. The following fetches both official CLI binaries and two OCR models into the local Gradle directory. Verify each digest before building. No signing key or model API key is needed for this independent test package.

```sh
bash scripts/fetch_android_components.sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :sol-core:test -PsolLab=true -PsolAgentRtDir="$PWD/.gradle/sol-components/runtime" -PsolOcrDir="$PWD/.gradle/sol-components/ocr"
cargo test --locked
```

The test package uses a different application ID from the official release. Sign your own release with your own certificate. Official signing keys, user credentials, third-party accounts and live service data are never included in the source distribution.

The application code is released under [Apache-2.0](../../LICENSE). See [NOTICE](../../NOTICE) and the bundled [component notices](../../app/src/main/assets/licenses/Components.txt). The CLI binaries are taken from the official [Codex release](https://github.com/openai/codex/tree/rust-v0.173.0). The bundled scene verifier uses the vision encoder of [TinyCLIP](https://huggingface.co/wkcn/TinyCLIP-ViT-8M-16-Text-3M-YFCC15M/tree/a2a8c6eaa2549ad66eb7c31b85022bf58273a26c), exported at 224 × 224 pixels to ONNX opset 17 with per-channel INT8 weight quantization on matrix operators. The 132 scene names and precomputed 512-dimensional text vectors are in the same assets directory. Its license and the license of ONNX Runtime are included with the APK. The original research manuscript has separate terms.
