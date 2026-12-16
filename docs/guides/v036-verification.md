# codex go 0.3.6 · Build 1035 verification

The following checks use the Android code shipped in the release, isolated Android emulators, a separate lab build for instrumentation, and a local provider fixture. They do not measure general agent success, real-world model speed, or battery life.

| Check | Result |
| --- | --- |
| JVM tests | 519 core and 512 Android app tests passed in Release. Debug ran the same 1,031 tests. These counts are not added together. |
| Upgrades | A separate Android 16 emulator with 16 KB pages upgraded from public 0.3.5 (1026) to 0.3.6 (1035), preserving first-install time and a sentinel file. Android 13 and 16 also covered in-place upgrades from an earlier candidate. Both tested systems used ARM64. |
| Assisted tasks | 17 tools and their hub opened in an isolated emulator. Window identity, visible text and controls were checked separately. This does not certify live calls, remote generation or end-to-end success in each tool. |
| Delayed action | 20 cold-start trials on Android 16. One native activation per trial and no extra physical tap. A separate test app on an Android 13 virtual display returned a delayed receipt after 700 ms. Earlier candidates exposed a native classification pipeline crash. The final build passed three more cold stress runs with four concurrent callers. |
| Display scheduling | A four-display queue received seven test tasks. Separate partial-failure cases preserved other branches. The multi-screen prompt was presented before allocation. |
| Touch and web | 128 injected taps, 128 view tap checks, 8 swipe cases, 2 holds and 16 multi-touch points within one pixel of known targets. Five-finger timing spanned 571 ms against 570 ms specified. WebView rejected six invalid targets and activated a valid target once. |
| Region selection | Five synthetic cases exercised colour, no target, two matching targets, positional constraints and a relative reference. On two manually marked real photographs the first candidate had an IoU of 0.9746 and 0.8433. Both required user selection. These are geometry measurements, not species-identification accuracy. |
| Usage | In a local fixture, 720 of 1,200 input tokens were reported cached and 60 output tokens were reported. The UI showed 60% cache reuse and 1,260 total. The measured history segment dropped from 1,008 to 700 tokens. This demonstrates the arithmetic, not a savings target. |
| Visual processing | In an alternating emulator comparison against an earlier candidate (1032), the median of six per-run medians for changed frames moved from 24.000 ms to 21.445 ms. Repeated frames moved from 0.552 ms to 0.559 ms. These timings exclude remote inference, entire task duration and physical device thermals. |

Real-photo test inputs were the [yellow canopy](https://commons.wikimedia.org/wiki/File:Ginkgo_biloba_fall.jpg) and [left yellow leaf](https://commons.wikimedia.org/wiki/File:Ginkgo_biloba_in_autumn.jpg). The test photos are not distributed with the app.

## 中文说明

正式版与调试版各通过同一组 1,031 项单元测试。新版的 17 个工具与入口分别通过离线页面检查。安装、升级、虚拟屏和触控结果来自隔离模拟器，使用的模型回执来自本机测试服务。触控落点测试把目标坐标作为已知输入，不能代表自动选中任何目标的准确率。缓存命中和精简量含义不同，不能相加。设备厂商限制、无障碍授权、网络、账号及模型能力都会影响结果。未做所有手机、第三方 App、通话音轨、游戏、跨年运行和持续温升的实机认证。

See the [Android guide](v036-en.md) or [中文指南](v036.md).
