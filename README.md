# Pi Butler（树莓派管家）

一个用 **Kotlin + Jetpack Compose** 开发的 Android 应用，通过 SSH 连接树莓派，采集温度、负载、内存、频率、功率等指标并图形化展示。无需在树莓派上安装任何守护进程。

## 功能

- 状态栏适配（edge-to-edge）、域名或 IP + 自定义端口
- 私钥文件选择器（SAF），密钥与口令本地持久化，私钥掩码显示
- Overview 指标卡片 + 节流横幅，Charts 实时折线图
- 按 WiFi SSID 自动切换连接地址（家中走内网、出门走公网）
- 远程 Shell：交互式 PTY 终端（支持 sudo 密码输入）+ 单命令模式
- SFTP 文件浏览器：目录浏览、上传、下载，无需手输路径
- Wake on LAN：配置多个目标电脑，由树莓派在局域网内发送魔术包唤醒
- 支持 ssh-ed25519 密钥（Bouncy Castle）

## 目录结构

```
app/src/main/java/io/workbuddy/pibutler/MainActivity.kt   # 全部逻辑（单文件 MVP）
app/build.gradle.kts                                       # 构建与签名配置
```

## 构建

环境要求：JDK 17、Android SDK Platform 36、Gradle 9.6+。

```bash
sed -i 's#sdk.dir=.*#sdk.dir=/path/to/android-sdk#' local.properties  # 或设置 ANDROID_HOME
gradle assembleRelease
```

### 发布签名

**不要把 keystore 或密码提交到仓库。** 构建签名包时设置环境变量：

```bash
export PIBUTLER_KEYSTORE=/path/to/release.keystore
export PIBUTLER_KEYSTORE_PASSWORD=...
export PIBUTLER_KEY_ALIAS=...
export PIBUTLER_KEY_PASSWORD=...
gradle assembleRelease
```

不设置这些变量时也可以构建，但 release 包将不带发布签名。

## 树莓派侧要求

- 开启 SSH，手机需能通过私钥认证登录
- 指标采集依赖系统自带接口：`/sys/class/thermal`、`/proc/loadavg`、`/proc/meminfo`、`vcgencmd`
- Wake on LAN 功能需要在树莓派上安装发送工具：`sudo apt install -y wakeonlan`
- 被唤醒的电脑必须有线连接，并在 BIOS/UEFI 与操作系统中开启 WoL

## 安全说明

- 私钥仅保存在 APP 私有存储（SharedPreferences），不会上传
- 当前使用 `StrictHostKeyChecking=no`（MVP 阶段信任主机），正式使用建议改为校验主机指纹
- 远程命令与 WoL 目标参数都做了格式校验，避免命令注入

## 许可证

[MIT](LICENSE)
