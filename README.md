# 华阳100A内置高德地图移除恢复工具 2.1

ADAYO 100A built-in Amap removal recovery tool

Android 车机端工具，用于移除/恢复华阳 100A 内置高德地图（`com.apt90.navremove`，versionCode `22` / versionName `2.1`，minSdk 28）。

> 若系统不是 100A，推荐去 4S 免费升级到 100A 系统。想用原厂地图，安装 90APT 高德 7.1.7 即可，无需使用本工具的恢复功能。
> 仅用于自有或已授权的车机调试。

第三代哈弗H6 2021-2024款
一代哈弗大狗 2021-2024款
H6经典版 2024-2025款
坦克300 2021-2024款
12.3英寸中控屏📺︎，华阳100A车机

![](1.jpg)
![防骗提醒哈弗益达冒充王忘杰骗钱](防骗提醒哈弗益达冒充王忘杰骗钱.jpg)


## 功能

- **环境检测**：ADB 连接状态（`127.0.0.1:5555`）、高德地图是否安装及安装目录（`pm path`）、`/system/app/Navigation` 是否存在、内部存储 `/storage/emulated/0/amapauto9` 是否存在。
- **一键移除**：5 秒倒计时确认 → 先 `pm clear` + `pm uninstall com.autonavi.amapauto` → 若卸载失败或 `/system/app/Navigation` 仍存在，才 `adb root` → `adb wait-for-device` → `adb remount` → 删除 `/system/app/Navigation` 与 `/storage/emulated/0/amapauto9` → 询问是否立即重启。
- **一键恢复**：5 秒倒计时确认 → 前置检查 `/system/app/Navigation` 与 `/storage/emulated/0/amapauto9` 均不存在 → 手机扫码上传 `华阳100A内置高德.zip` → 按原 Unix 权限还原 Navigation 与 amapauto9 → 空间预检、逐文件 `wc -c` 字节校验、`chmod 0755` / `chown -R root:root` / `restorecon -R`、兼容 `lib/arm64` ↔ `lib/arm64-v8a` 目录级符号链接 → 询问是否立即重启。
- **重启车机**：走 ADB 协议 `reboot:` 服务，避免 SELinux 拒绝 `adb shell reboot`。
- **日志**：运行日志持久化到应用私有 `cache/navremove_last.log`，并捕获未捕获异常堆栈，下次启动显示上次运行日志。

## 扫码上传

- 端口从 `8082` 起，被占用自动顺延至 `8091`，二维码显示实际绑定端口。
- IP 优先通过 `WifiManager.getConnectionInfo().getIpAddress()` 获取，失败后枚举 `wlan*/ap*/swlan*/eth*` 网卡。
- 二维码按屏幕尺寸自适应，避免被对话框裁切。
- 取消/关闭二维码弹窗即停止 HTTP 服务。

## 隐私与安全说明

- 无任何外部服务器、域名、统计或崩溃上报 SDK；唯一三方依赖为 `com.google.zxing:core:3.3.3`。
- 权限仅 `INTERNET`、`READ_EXTERNAL_STORAGE`、`ACCESS_WIFI_STATE`、`ACCESS_NETWORK_STATE`；不读取 IMEI、定位、通讯录、短信、账号等信息。
- 所有 ADB 通信仅连接本机 `127.0.0.1:5555`；ADB 认证私钥 `adbkey.pk8` 运行时生成于应用私有 `filesDir`，不打包进 APK、不外发。
- 二维码内容为 `http://<车机局域网IP>:<端口>/`，仅用于局域网上传恢复包；该 HTTP 服务无鉴权，请在可信局域网使用并在传输完成后关闭弹窗。

## 构建

需要 Android SDK Platform 28 与 JDK 8+：

```bash
./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`

签名使用 `app/keystore/platform.p12`（AOSP 公开 platform 测试密钥，storePassword/keyPassword 均为 `android`，不含个人身份信息）。如需自己的签名，替换 `app/build.gradle` 中的 `signingConfigs.platform`。

## 主要代码结构

| 文件 | 职责 |
|---|---|
| `MainActivity.java` | 界面、环境检测、倒计时确认弹窗、日志持久化、二维码弹窗 |
| `AdbShell.java` | 最小 ADB 协议客户端：`shell:` / `root:` / `remount:` / `reboot:` / `sync:` |
| `WirelessAdb.java` / `Shell.java` / `SystemProps.java` | 开启无线 ADB、执行 shell 命令、读写系统属性 |
| `Remover.java` | 一键移除、remount、wait-for-device、重启 |
| `RestoreServer.java` | 局域网 HTTP 扫码上传服务（流式落盘） |
| `RestoreRunner.java` | 恢复包解析、空间预检、推送与逐文件校验、权限/上下文修复 |
| `NetUtil.java` / `QrUtil.java` | 本机 IPv4 获取、二维码生成 |
