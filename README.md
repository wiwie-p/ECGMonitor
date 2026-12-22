# ECG Monitor (Android)

手机端心电图显示 App，通过**经典蓝牙 SPP** 连接 STM32 侧的 JDY-31 模块，实时显示心电波形、心率（BPM）和报警。

## 功能

- 读取系统已配对的蓝牙设备，点击即连接（SPP UUID `00001101-0000-1000-8000-00805F9B34FB`，失败自动尝试 RFCOMM 通道 1）
- 白色整体背景，黑色波形窗；红色波形 + 红色扫描光标线，左→右扫描，2 秒一屏，自适应量程（每屏按有效信号 min/max 居中，20% 余量，超界立即扩展）
- 大字心率直接显示 **STM32 发来的心率**，App 不自己计算
- 报警只接受 **STM32 发来的报警标志**：`alarm=1` 时大字心率变红、右侧“心率报警”红色横幅闪烁；App 不做阈值判断
- 导联脱落（`!`）时波形窗显示 `LEAD OFF`，底部导联状态变红

## 串口协议（STM32 → 手机，9600 8N1，每行以 `\r\n` 结尾）

| 帧 | 含义 |
|---|---|
| `2048` | ADC 原始值（0..4095），每采样一帧（约 130Hz） |
| `!` | 导联脱落 |
| `#72,0` | 每 500ms 一帧：`#心率,报警标志`；心率 0 表示暂无有效心率（显示 `---`），报警 1 = STM32 判定心率超过阈值（固件宏 `HR_ALARM_BPM`，默认 120） |

## 云端编译 APK（GitHub Actions，不需要本地 Android Studio）

1. 在 GitHub 新建一个空仓库（例如 `ECGMonitor`，public/private 都可以，不要勾选 README 初始化）。
2. 在本目录（`ECGMonitor/`）执行：

   ```bash
   git remote add origin https://github.com/<你的用户名>/ECGMonitor.git
   git branch -M main
   git push -u origin main
   ```

3. 打开仓库的 **Actions** 页面，等 `Build APK` 跑完（约 2~4 分钟，首次要下载 Gradle 依赖）。
4. 点进这次运行，页面底部 **Artifacts** 下载 `ECGMonitor-debug.zip`，解压得到 `app-debug.apk`。
5. 把 APK 传到手机安装（允许“安装未知来源应用”）。

> 说明：debug APK 由 Gradle 自动用临时 debug 密钥签名，可直接安装，不需要自己配置签名。

## 手机端使用

1. 先在手机 **系统设置 → 蓝牙** 里配对 `JDY-31-SPP`（默认 PIN `1234`）。
2. 打开 App，授予“附近设备 / 蓝牙”权限。
3. 点 **刷新设备**，在列表里点 `JDY-31-SPP` 连接（连接后设备列表自动收起）。
4. 连接成功后上方大字显示 STM32 发来的心率，下方黑底红波形扫描；导联脱落显示 `LEAD OFF`。
5. 固件把 `SIM_PERIOD_MS` 改小（例如 400 ≈ 150 BPM）可触发心率报警，验证红色横幅闪烁。

## 工程结构

```
ECGMonitor/
├── .github/workflows/build-apk.yml   # GitHub Actions 云端编译
├── settings.gradle.kts / build.gradle.kts / gradle.properties
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── res/layout/activity_main.xml
        └── java/com/example/ecgmonitor/
            ├── MainActivity.kt   # 权限、设备列表、SPP 连接、协议解析、报警显示
            └── EcgView.kt        # 黑底红波形扫描、自适应量程、光标线
```

## 常见问题

- **列表为空**：先在系统蓝牙里配对模块；Android 12+ 需要授予“附近设备”权限。
- **连接失败**：确认模块已上电、未被其他手机占用；关掉 App 重试一次。
- **心率显示 `---`**：STM32 还没有测出有效心率（刚连接、导联脱落或 2 秒内无搏动）。
- **不报警**：报警由固件判定，检查固件 `HR_ALARM_BPM` 阈值以及心率是否真的超过它。
