# BYD / DiLink 车速读取 Demo

在车机本机通过 TCP ADB 授权启动 shell 辅助进程，调用系统车速 SDK，将读取结果回传到 Android 界面。项目包含 Java 源码、构建脚本、协议测试及可安装 APK。

## 适用环境

- 已测试环境：Android 12、DiLink5.0 For BYD AUTO，TCP ADB 地址 `127.0.0.1:5555`。
- 已确认接口：`android.hardware.bydauto.speed.BYDAutoSpeedDevice.getCurrentSpeed()`，返回 `double`。
- 短时低速测试可连续读取，数值随起步和停车变化；其他车型、系统版本、速度单位及与仪表的一致性需要单独核对。
- 车机必须预先启用 TCP ADB。应用不能自行开启 ADB；不支持无线调试配对码 / TLS 配对流程。

## 安装与使用

1. 从 [GitHub Releases](https://github.com/jy-encore/byd-speed-demo/releases) 下载 `byd-speed-demo.apk`，传入车机安装。
2. 打开应用，点击“连接并读取”，首次连接时允许系统 ADB 授权。
3. 默认自动寻找系统车速 SDK；读取成功后显示数值。失败或超过 3 秒没有更新时显示 `—`。
4. 需要排查时使用“导出日志”。切到后台、停止或导出日志会结束当前连接；单次读取上限为 30 分钟。

在已确认上述接口的车机上，可在“读取设置”中使用以下配置，直接加载指定类：

```json
{
  "mode": "sdk",
  "sdkClass": "android.hardware.bydauto.speed.BYDAutoSpeedDevice",
  "sdkMethod": "getCurrentSpeed",
  "sdkFactory": "getInstance",
  "sdkJar": "",
  "scale": 1.0,
  "intervalMs": 500
}
```

`sdkClass` 留空会自动扫描系统 SDK。`scale` 是返回值的乘数；显示字段名 `kmh` 不构成 SDK 单位的证明，应与仪表核对后使用。SDK 模式无需填写 FID。

## 如何获取车速

```text
Android 界面
  → 127.0.0.1:5555 TCP ADB / RSA 授权
  → shell stream 启动 app_process，加载本 APK
  → SpeedProbe 在主 Looper 线程初始化车速 SDK
  → 每约 500 ms 调用 getCurrentSpeed()
  → 输出 BYDSPEED JSON，通过 ADB 返回界面
```

### 1. 建立 ADB 连接

[AdbClient.java](app/src/main/java/dev/encore/bydspeed/AdbClient.java) 实现 `CNXN`、`AUTH`、`OPEN`、`WRTE`、`OKAY` 和 `CLSE`。应用生成并保存 RSA-2048 密钥，连接未被认可时发送 ADB 格式公钥，由系统弹窗让用户授权。ADB 的 SHA-1 token 已是摘要，签名前不能重复散列。

ADB 授权不同于 Android 运行时权限授权。APK 签名密钥与 ADB 授权密钥也互不相同。

### 2. 启动有 shell 身份的辅助进程

[MainActivity.java](app/src/main/java/dev/encore/bydspeed/MainActivity.java) 在授权后的 ADB shell stream 中执行：

```sh
CLASSPATH='<已安装 APK 的绝对路径>' app_process /system/bin \
  --nice-name=byd_speed_demo \
  dev.encore.bydspeed.SpeedProbe '<Base64 编码的 JSON 配置>'
```

辅助进程继承 ADB shell 身份，目标环境日志为 UID `2000`。App 本身仍是普通应用。仅声明 `INTERNET` 权限并不表示普通 App 可直接访问车辆 SDK；本项目的读取发生在辅助进程中。

### 3. 在有消息循环的线程上初始化 SDK

[SpeedProbe.java](app/src/main/java/dev/encore/bydspeed/SpeedProbe.java) 先准备主 Looper，再通过主线程 Handler 初始化 SDK。反射流程为：

```java
Class<?> cls = Class.forName(
    "android.hardware.bydauto.speed.BYDAutoSpeedDevice");
Class<?> at = Class.forName("android.app.ActivityThread");
Object thread = at.getMethod("systemMain").invoke(null);
Context context = (Context) at.getMethod("getSystemContext").invoke(thread);
Object device = cls.getMethod("getInstance", Context.class).invoke(null, context);
Method getter = cls.getMethod("getCurrentSpeed");
double raw = ((Number) getter.invoke(device)).doubleValue();
```

以上是核心调用片段，须在辅助进程已准备 Looper 的线程上运行。完整实现还支持无参数工厂方法及额外系统 SDK JAR。

SDK 或 Context 初始化可能创建 Handler。仅在另一个线程准备 Looper 无效；初始化和轮询在主 Looper 线程执行，通过 `Handler.postDelayed()` 安排下次读取，并持续运行 `Looper.loop()`，让 SDK 消息能被处理。

`ActivityThread` 与 BYD SDK 均属于目标系统接口，接口可用性及权限取决于车机固件。`getSpeedFromGateway()` 也在该车机上被发现，但本 Demo 默认只调用 `getCurrentSpeed()`，尚未核对两者差异。

### 4. 校验并回传数据

SDK 返回值乘以 `scale` 后校验为 0–350 的有限数值；负值、无效标记 `65535` / `1048575` 被拒绝。零值可以表示静止，不用零值替代错误。

每次读取向标准输出写入一行：

```text
BYDSPEED {"type":"speed","kmh":4,"source":"android.hardware.bydauto.speed.BYDAutoSpeedDevice.getCurrentSpeed","elapsedMs":64981666}
```

`elapsedMs` 是辅助进程读取时的系统单调时钟时间，不是车辆数据源更新时间，不能单独证明 SDK 缓存值新鲜。UI 通过 ADB 接收 JSON 并显示；[SpeedCodec.java](app/src/main/java/dev/encore/bydspeed/SpeedCodec.java) 负责解码和范围检查。

## 可选的 autoservice Binder 读取

当已获得目标车型的确切参数时，可设置 `mode="binder"`。程序通过 `ServiceManager.getService("autoservice")` 获取 Binder，写入接口描述符、`device`、`fid`，执行 `transact`，然后读取 `status` 和 `raw` 两个整数。只有 `status == 0` 才接受数值。

支持的读取操作为 `transact=5` 或 `7`；解码方式为 `INT_SCALED` 或 `FLOAT_BITS`，再乘以 `scale`。此协议不是 Android 通用车辆接口，仓库没有提供通用车速 FID，也不扫描未知 FID。当前实车读取使用 SDK 路径，Binder 参数尚未在目标车机验证。

## 构建与测试

需要 JDK（已使用 21）、Android SDK Platform `android-37.0` 和 Build Tools `36.0.0`。最低 API 26，目标 API 32。脚本直接使用 SDK 工具编译，不依赖 Gradle 下载。

macOS：

```sh
export ANDROID_HOME="$HOME/Library/Android/sdk"
export JAVA_HOME="$(/usr/libexec/java_home)"
bash build.sh
mkdir -p work/tests
"$JAVA_HOME/bin/javac" -encoding UTF-8 --release 8 -d work/tests \
  app/src/main/java/dev/encore/bydspeed/AdbClient.java \
  app/src/main/java/dev/encore/bydspeed/SpeedCodec.java tests/ProtocolTest.java
"$JAVA_HOME/bin/java" -cp work/tests dev.encore.bydspeed.ProtocolTest
```

Windows PowerShell：

```powershell
.\test.ps1 -JdkPath 'C:\Program Files\Java\jdk-21.0.10'
.\build.ps1 -SdkPath 'E:\AndroidSDK' -JdkPath 'C:\Program Files\Java\jdk-21.0.10'
```

输出为 `outputs/byd-speed-demo.apk` 和 SHA-256 文件。首次构建会生成 `work/demo-signing.jks` 调试签名密钥；密钥不随仓库分发。自行构建的 APK 与 Release APK 签名通常不同，不能直接覆盖已有安装。同一密钥应保留用于后续更新。

测试覆盖解码、无效值、RSA 签名及公钥序列化、模拟 ADB 授权、分包 UTF-8、TLS 提示和取消连接；不替代车机 SDK 实测。Android Studio 工程文件也在仓库中，Gradle 构建需自行配置与 AGP `9.5.0` 匹配的 Gradle 环境。

## 源码入口

| 文件 | 用途 |
| --- | --- |
| `MainActivity.java` | 界面、密钥保存、连接控制、数据接收与显示 |
| `AdbClient.java` | TCP ADB 协议和 RSA 授权 |
| `SpeedProbe.java` | app_process 入口、SDK / Binder 读取与 JSON 输出 |
| `ReadConfig.java` | 配置解析与校验 |
| `SpeedCodec.java` | 原始值解码及范围检查 |
| `tests/ProtocolTest.java` | JVM 协议与解码测试 |
