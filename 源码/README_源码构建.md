# 源码结构、构建与验证

## 目录

```text
源码/
├─ settings.gradle / build.gradle / gradle.properties / gradlew(.bat)
├─ gradle/wrapper/                         Gradle Wrapper 配置与 jar
├─ app/
│  ├─ build.gradle                          AGP 8.5.2，compileSdk34，target34，min29，version 1.6(7)
│  └─ src/main/
│     ├─ AndroidManifest.xml               单 LAUNCHER=HomeActivity；BOOT_COMPLETED receiver；RECEIVE_BOOT_COMPLETED
│     ├─ java/com/dsh/styluslogger/
│     │  ├─ HomeActivity.java               单图标首页、两模块入口、修复状态查询
│     │  ├─ MainActivity.java               模块一：记录、标记、停止保存、导出、分享TXT、age修正
│     │  ├─ StylusCanvasView.java           无平滑插值的白画布与引导
│     │  ├─ PowerMonitor.java               电量/外接电源/充电状态/刷新率/热状态采样
│     │  ├─ SessionRecorder.java            会话独立目录、唯一ID、后台写JSONL
│     │  ├─ DiagnosticReport.java           手机端生成自包含中文TXT（给AI的指令+数据+参数规则）
│     │  ├─ RawInputCapture.java            root下getevent -lt原始流（可选）
│     │  ├─ FixActivity.java                模块二：滑块、确认应用、停止、自动恢复/升级保护
│     │  ├─ BootReceiver.java               可选开机恢复（检查指纹，系统升级后禁用）
│     │  ├─ RootShell.java                  su -c 命令与UTF-8输出
│     │  ├─ LogJson.java                    JSON字符串/数值转义
│     │  └─ ...
│     ├─ jniLibs/arm64-v8a/libstylusfix.so  预编译AArch64 PIE守护进程（APK会解压到nativeLibraryDir）
│     └─ res/                               单自适应图标（白笔+金光）、字符串、主题
├─ native/stylusfixd.c                      evdev→uinput过滤状态机完整C源码
└─ tools/
   ├─ analyze_session.py                    App层JSONL统计（近零压力/可疑笔画）
   ├─ analyze_raw.py                        原始getevent逐帧状态机与DTAIL分析
   ├─ install_and_launch.ps1                adb安装并打开助手（可选）
   └─ pull_sessions.ps1                     从Download/焦点触控笔助手拉取记录（可选）
```

`app/build`、`.gradle`、`dist` 的重复APK、`collected` 里的真实用户记录、`release-stage`本身未复制到源码目录，避免冗余/隐私。

## Android APK 构建

已验证：Windows、Temurin JDK 17.0.21、Android SDK Platform 34、Build-tools 35.0.0、Gradle 8.7、Android Gradle Plugin 8.5.2。工程无第三方 Maven 依赖（仅 Android framework API），可离线构建；网络可用时Wrapper可自行下载Gradle 8.7。

```powershell
$env:JAVA_HOME = "C:\路径\jdk-17"
$env:ANDROID_HOME = "C:\Users\你\AppData\Local\Android\Sdk"
cd 源码
.\gradlew.bat --no-daemon assembleDebug
```

输出：`app/build/outputs/apk/debug/app-debug.apk`。本发布包 `APP/焦点触控笔助手_v1.6.apk` 是同源代码用Android调试密钥签名的版本（仅侧载测试）。

注意：

- AGP构建路径若含中文/空格，已在 `gradle.properties` 设置 `android.overridePathCheck=true`；在本项目所用JDK/Gradle/AGP组合下可构建。若换环境仍报路径字符问题，可把源码复制到纯ASCII短路径构建。
- `packaging.jniLibs.useLegacyPackaging=true`、Manifest `extractNativeLibs=true`，确保预编译原生文件解到 `applicationInfo.nativeLibraryDir/libstylusfix.so`。AGP可能提示“Unable to strip libstylusfix.so, packaging as is”，因为它是已strip的PIE可执行文件，不影响使用。

## 重新编译原生 daemon（可选）

需要 Android NDK r28c（28.2.13676358）或兼容NDK clang，aarch64目标API≥29。CLI示例：

```powershell
$clang = "$env:ANDROID_HOME\ndk\28.2.13676358\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe"
& $clang --target=aarch64-linux-android29 -O2 -Wall -Wextra -Werror -fPIE -pie -Wl,--gc-sections -s -o app\src\main\jniLibs\arm64-v8a\libstylusfix.so native\stylusfixd.c
```

不重编原生文件也可以直接构建APK，因为预编译 `.so` 已包含。守护进程无第三方库，链接 Android bionic libc，仅使用 evdev/uinput/poll/ioctl 等系统接口。

### 测试命令（有root设备）

```bash
adb push app/src/main/jniLibs/arm64-v8a/libstylusfix.so /data/local/tmp/stylusfixd
adb shell chmod 755 /data/local/tmp/stylusfixd   # shell拥有者才可chmod；正式App用nativeLibraryDir自动755
adb shell su -c '/data/local/tmp/stylusfixd --enter 256 --rearm 1024 --confirm 2 --run-dir /data/local/tmp/stylusfix --daemon'
adb shell su -c 'cat /data/local/tmp/stylusfix/status.txt'
adb shell su -c '/data/local/tmp/stylusfixd --stop --run-dir /data/local/tmp/stylusfix'
```

服务`status.txt`计数器：`raw_down/raw_up`真实BTN_TOUCH区间数；`releases`合成抬笔次数；`rearms`合成重新落笔；`frames_forwarded/dropped`；`edge_bypasses`边缘手势透传次数。

## 离线复现数据分析（可选但推荐）

Python 3.10+纯标准库，无第三方依赖：

```powershell
python tools\analyze_session.py path\to\session.jsonl
python tools\analyze_raw.py path\to\session.jsonl path\to\raw_getevent.txt
```

`analyze_session.py`把App层JSONL汇总为`*.report.md`与`*.strokes.csv`；`analyze_raw.py`产出`raw_analysis.md`，包含每段距离轴阶段、D1-touch尾段、压力、标记对应区间等。脚本只为分析，不是App运行依赖。

真实设备采集的 `session.jsonl`（名字在导出时可能为`测试原始数据_<id>.txt`）与`raw_getevent.txt`含用户实际笔画坐标/压力。向公众发布前请确认同意脱敏；本发布包只带综合分析文档与合成短录样例，不带用户原始完整数据。

## 复现/调试建议

1. 先录一段**全程电池**的原始数据；用 `analyze_raw.py`确认是否出现 `BTN_TOUCH DOWN + ABS_DISTANCE1 + ABS_PRESSURE=1`长尾。若无该证据，不要假定是同一问题。
2. 用 `analyze_session.py`/TXT看近零压力MOVE、标记与候选笔画；默认参数只对第一台实测设备直接验证过，其他设备必须重新测。
3. 任何阈值/输出改动后至少检查：普通轻写是否断笔；画一笔点/短横是否丢；长悬空是否截断；底部/顶部手写笔手势是否正常；点击确定/停止后手指底部多任务/返回是否正常。
4. 升级系统/手写笔固件前先停止修复；升级后重新采集并评估，不假定旧参数仍有效。
