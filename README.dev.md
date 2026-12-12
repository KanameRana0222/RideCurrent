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

## 会话生命周期

```text
CONNECT → HELLO ─┬─ 已有密钥 ────────────→ AUTH
                 └─ PREPARE → CONFIRM ──→ AUTH
AUTH → READ → READY
READY → READ → READY            重新读取
READY → WRITE → READ → READY    写入后核对
```

- `Transport.Listener.sent()` 表示传输队列已写完，不表示车辆采用了新值。写入后延迟 450 ms 再读取，比较目标值和回读值。
- 读取超时会清空读数，允许重新读取，禁止继续写入。其他阶段超时会关闭连接。关闭后应忽略迟到的回调。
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
