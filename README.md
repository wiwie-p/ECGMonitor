# ECG Monitor (Android)

手机端心电图显示 App，通过**经典蓝牙 SPP** 连接 STM32 侧的 JDY-31 模块，实时显示心电波形、心率（BPM）和导联状态。

## 功能

- 读取系统已配对的蓝牙设备，点击即连接（SPP UUID `00001101-0000-1000-8000-00805F9B34FB`，失败自动尝试 RFCOMM 通道 1）
- 串口协议与固件一致：每行 `2048\r\n` = ADC 原始值（0..4095），`!\r\n` = 导联脱落
- 波形：128 列虚拟网格，左→右扫描，2 秒一屏，2 列擦除光标，自适应量程（每屏按有效信号 min/max 居中，20% 余量，超界立即扩展）
- 心率：与固件相同的自适应阈值 R 波检测（基线 EMA、衰减包络、250ms 不应期、最近 4 个 RR 平均、2 秒无搏动显示 `---`）
- 顶部状态行：`HR:072  ADC:2048  OK`，导联脱落时显示 `LEAD OFF`（橙色）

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
3. 点 **刷新设备**，在列表里点 `JDY-31-SPP` 连接。
4. 连接成功后顶部显示 `HR:xxx ADC:xxxx OK`，下方实时波形；导联脱落时显示 `LEAD OFF`。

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
            ├── MainActivity.kt   # 权限、设备列表、SPP 连接与逐行解析
            └── EcgView.kt        # 波形扫描、自适应量程、心率算法
```

## 常见问题

- **列表为空**：先在系统蓝牙里配对模块；Android 12+ 需要授予“附近设备”权限。
- **连接失败**：确认模块已上电、未被其他手机占用；关掉 App 重试一次。
- **有波形但全是直线 / LEAD OFF**：检查电极和导联接触，与固件 OLED 上的状态一致。
- **想让心率由 MCU 发**：目前串口只发 ADC 值，App 自己算心率；如需改成发 `ADC,HR` 格式，改固件和 `handleLine()` 即可。
