# 第三方声明

## 打包进应用的依赖

| 组件 | 作者 | 许可 |
|---|---|---|
| Kotlin 标准库 | JetBrains | Apache-2.0 |
| kotlinx.serialization | JetBrains | Apache-2.0 |
| AndroidX、Jetpack Compose | Android 开源项目 | Apache-2.0 |
| Bouncy Castle（bcprov-jdk18on，只用轻量级 API 做 X25519、Ed25519） | The Legion of the Bouncy Castle Inc. | MIT 风格的 Bouncy Castle 许可，原文见 [licenses/BouncyCastle.txt](licenses/BouncyCastle.txt) |
| ZXing core（com.google.zxing:core，无线连接页生成配对二维码） | ZXing authors | Apache-2.0，原文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt) |

## 只在构建或测试时使用（不进安装包）

| 组件 | 用途 | 许可 |
|---|---|---|
| Gradle、Android Gradle 插件 | 构建 | Apache-2.0 |
| Animal Sniffer Gradle 插件、安卓 API 签名 | 检查协议核心没有用到老安卓上不存在的接口 | MIT |
| JUnit 4 | 单元测试 | EPL-1.0 |

## 移植的代码

| 来源 | 版本 | 许可 | 移植到 |
|---|---|---|---|
| OpenHarmony security_device_auth（deviceauth_lite） | OpenHarmony-v4.0-Release，提交 d7f9169 | Apache-2.0，原文见 [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt) | `core/auth`：`HcError.kt`、`KotlinAccessoryAuthenticator.kt`、`hichain/HiChainMessages.kt`、`hichain/KeyAgreement.kt`（改写为 Kotlin，文件头保留原版权与许可声明并注明改动） |
| [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC)（作者 LinkeZhang） | [4ff30bd](https://github.com/LinkeZhang/OpenHC/commit/4ff30bd28f0cc439ddfbdae02f48aa8de7e8b9a8), [bb700f9](https://github.com/LinkeZhang/OpenHC/commit/bb700f976895ccea92f1bdbe88ca927b057b185e), [39f0df4](https://github.com/LinkeZhang/OpenHC/commit/39f0df43fc242d99263b470881eebad401eed655) | GPL-3.0，见 [LICENSE](../LICENSE) | 选取无线麦克风、小艺音频焦点与旧版安卓音量处理、虚拟 Modem 通话及相关测试。按本项目会话接口改写，增加权限、UDP 端口和资源释放检查。 |
| [DongShull/CarO](https://github.com/DongShull/CarO)（作者 DongShull） | [OpenHC #238 的 8 个提交](https://github.com/GGBondLab/OpenHC/pull/238/commits) | GPL-3.0，见 [LICENSE](../LICENSE) | 融合桌面协议、会话、应用列表与界面。实验分支清理注释，修复构建并调整日志与列表请求。 |

以后移植宽松许可的代码时，在上表登记来源、版本、许可，并在移植后的文件头保留原版权与许可声明、注明改动。
