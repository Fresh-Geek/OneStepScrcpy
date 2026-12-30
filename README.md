# MultiDeck

用一台安卓手机，同时管理多部旧安卓手机。

*Control several old Android phones at once from one Android device. Inspired by Smartisan One Step, built on scrcpy.*

## 为什么做这个

界面灵感来自锤子科技的 **One Step**：一个主窗口加一列小窗口，内容拖一下就能到另一边。

很多人家里都有闲置的旧手机。在 AI 时代，每部旧手机都可以当作一个独立的 AI 工作站：各装各的 AI 助手、各跑各的任务，再用一台手机统一查看和操作。

MultiDeck 本身不包含 AI，它负责让你方便地同时管理这些手机。

## 功能

- **多设备同屏：** 主窗口操作一台，小窗口同时看着其他几台，随时切换
- **应用小窗：** 把被控手机上的单个应用开在独立窗口里
- **文件传输：** 浏览主窗口手机的存储，拖到另一台设备，或保存到本机
- **剪贴板同步、截图**
- **监控模式：** 查看被控手机的摄像头画面和声音，支持本地录像
- **连接方式：** 局域网、Tailscale、USB 数据线，可扫描发现设备
- **设备状态：** 查看电量、温度等信息

部分功能受被控手机的系统版本限制，例如声音需要 Android 11 以上，摄像头需要 Android 12 以上。

## 使用方法

控制端需要 Android 7.0 以上。

### 无线连接

1. 在被控手机的开发者选项里打开“无线调试”或 ADB 网络调试。
2. 两台手机连到同一个局域网，或都打开 Tailscale。
3. 在 MultiDeck 里点窗口中的 **+**，输入地址或扫描设备。
4. 在被控手机上允许调试授权。

### USB 连接

1. 在被控手机上打开“USB 调试”。
2. 用数据线或 OTG 转接头连接，控制端要作为 USB 主机。
3. 点 **+**，选择“USB 直连（数据线）”。
4. 两台手机上分别允许授权。

## 安全提示

ADB 调试权限很高，请只连接自己的设备，不要把调试端口暴露到公网。局域网直连的画面和声音没有加密，不在可信网络时请使用 Tailscale。

## 从源码构建

用 Android Studio 打开项目，运行 `scrcpyDebug`。`libadb.so` 不包含在仓库中，缺少时会用 NDK 从 [`platform-tools-34/`](platform-tools-34) 编译，说明见 [VENDOR.md](platform-tools-34/VENDOR.md)。

## 致谢

- [scrcpy](https://github.com/Genymobile/scrcpy)：使用官方 scrcpy-server 5.2
- [scrcpy-android](https://gitlab.com/las2mile/scrcpy-android) 和 [ScrcpyForAndroid](https://github.com/zwc456baby/ScrcpyForAndroid)：本项目的基础
- [lzhiyong/android-sdk-tools](https://github.com/lzhiyong/android-sdk-tools)：adb 的构建脚本

本项目与锤子科技无关。许可证见 [LICENSE](LICENSE)。
