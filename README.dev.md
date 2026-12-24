# RideCurrent 开发者指南

[返回用户指南](README.md)

单模块 Android 应用，包名 `dev.ride.current`。使用 Kotlin、Material 3 Views、View Binding 和 AndroidX ViewModel。构建和单元测试不需要原 APK、反编译目录或车辆。

## 本地构建

使用 JDK 21、Android SDK Platform 35。Gradle Wrapper 固定为 8.9，Android Gradle Plugin 为 8.7.3，Kotlin 为 2.0.21。Java 和 Kotlin 输出目标均为 JVM 17。

用 Android Studio 打开仓库根目录并同步 Gradle，或设置 `ANDROID_HOME` 后执行：

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Windows 请使用 `gradlew.bat`。APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。连接已开启 USB 调试的手机后，可以直接安装：

```sh
./gradlew installDebug
```

## GitHub Actions

推送任意标签，或在 [Build APK](https://github.com/KanameRana0222/RideCurrent/actions/workflows/apk.yml) 选择 **Run workflow**，即可运行单元测试、Lint 和构建。版本来自 `app/build.gradle` 的 `versionName` 与 `versionCode`，打标签前请先更新并提交。工作流不使用正式签名密钥，也不会创建 Release。

登录 GitHub 后，在成功运行的 **Artifacts** 选择：

- `RideCurrent-debug`：可直接安装，包名 `dev.ride.current.ci`，与本地调试版 `.local` 和历史发布包独立。不同运行的临时调试签名可能不同。若更新提示签名冲突，请先保存需要的诊断报告，卸载旧 CI 版会删除该版本的本机备份。
- `RideCurrent-unsigned`：未签名 APK，供开发者自行签名测试，无法直接安装。项目不提供正式签名。

解压后在文件所在目录执行 `shasum -a 256 -c RideCurrent-debug.apk.sha256` 校验；未签名包将文件名中的 `debug` 换成 `unsigned`。

## 代码导航

源码根目录：[`app/src/main/java/dev/ride/current`](app/src/main/java/dev/ride/current)。

| 修改目标 | 入口 | 约束 |
| --- | --- | --- |
| 页面、弹窗和权限 | `MainActivity.kt`、[`res/layout`](app/src/main/res/layout) | 页面观察 `ControllerState`，不直接发蓝牙命令。 |
| 界面状态和操作 | `ControllerViewModel.kt` | 持有会话，配置变化时保留连接；提交时核对弹窗对应的状态。 |
| 扫描条件 | `ble/VehicleScanner.kt` | 按地址去重，扫描结束或关闭选择器时停止扫描。 |
| GATT 连接 | `ble/GattTransport.kt` | 处理 MTU、通知订阅和写入队列，将回调串行转发到主线程。 |
| 配对与读写 | `session/VehicleSession.kt` | 纯 Kotlin 状态机，通过 `Transport` 和 `Timer` 隔离平台依赖。 |
| 协议与参数 | `protocol/Protocol.kt` | `Protocol` 负责帧编解码、计数器和完整性校验；`CurrentRegister` 处理电流值。 |
| 仪表与计量 | `protocol/Calibration.kt`、`CalibrationDialogs.kt` | 字段、容量表、兼容判断与确认界面。参考 [NYK555/BFGCalibration](https://github.com/NYK555/BFGCalibration) 和 [Ninebot-BFG-Calibration](https://github.com/sunce66666666/Ninebot-BFG-Calibration)。 |

## 会话生命周期

```text
CONNECT → HELLO ─┬─ 已有密钥 ────────────→ AUTH
                 └─ PREPARE → CONFIRM ──→ AUTH
AUTH → READ → INFO → READY
READY → READ → INFO → READY     重新读取
READY → WRITE → READ → READY    写入后核对
READY → INFO → BACKUP → CALIBRATE → DELAY → VERIFY → DELAY → INFO → READY
```

- `Transport.Listener.sent()` 表示传输队列已写完，不表示车辆采用了新值。写入后延迟 450 ms 再读取，比较目标值和回读值。
- 电流读取超时会清空电流读数。仪表单项超时跳过该字段；容量兼容扫描每个地址读三次，至少两次一致才参与判断。两类写入独立判断。
- 仪表和计量写前重新读取并核对配置，后台提交本机备份成功后只发送一次写命令。等待 2.2 / 2.4 秒后独立回读，最多三次；匹配后再等 3 秒做全量核对。仅收到 ACK 不算成功。
- 自定义密钥由 ViewModel 在内存中持有。不要把密钥、配对报文或真实车辆标识写入日志、测试样本或版本库。

## 测试与验收

[`VehicleSessionTest.kt`](app/src/test/java/dev/ride/current/VehicleSessionTest.kt) 使用合成序列号、固定协议样本、模拟对端和可手动推进的计时器。覆盖分片接收、认证、车端确认、越界请求、写入回读、篡改与重放、超时后的迟到回调。

```sh
./gradlew testDebugUnitTest --tests 'dev.ride.current.VehicleSessionTest'
```

单元测试报告：`app/build/reports/tests/testDebugUnitTest/index.html`。Lint 报告：`app/build/reports/lint-results-debug.html`。

修改蓝牙逻辑后，在 Android 12 前后分别检查权限流程。真机验收时记录车型和固件，先验证扫描、配对、读取和断开，再验证写入后的独立回读。模拟对端通过不能替代实车验证。

## 图标来源

图标来自 [Google Material Design Icons](https://github.com/google/material-design-icons)，使用 `flash_on`、`bluetooth`、`bluetooth_searching`、`bluetooth_disabled`、`refresh`、`vpn_key`，转换为 Android 矢量资源并调整配色、缩放和背景。图标许可见 [Apache 2.0](LICENSE-Material-Icons.txt)。
