# VocalLab

VocalLab 是一个原生 Android 练唱应用。戴上 USB-C 耳机播放伴奏，选择手机麦克风录制人声，边唱边观察音高和电平。录音保存在本机。

## 单轨基线 v0.1.2

- 可选系统默认、手机内置麦克风或 USB 麦克风。录音期间显示请求和实际路由。
- 通过 YIN 估计基频，展示音名、音分、六秒轨迹、峰值与 RMS。
- 保存单声道 PCM 16 位 WAV，支持回听、导出和单独查看路由变化。

独立的伴奏轨是下一步。人声音高只从麦克风计算。应用不主动争抢其他播放器的音频焦点。

## 构建

使用 JDK 21、Android SDK Platform 37、Build Tools 36.0.0。在环境中设置 ANDROID_HOME 或通过 local.properties 配置 SDK。

```sh
./gradlew testDebugUnitTest assembleDebug lintDebug
```

调试包生成于 `app/build/outputs/apk/debug/app-debug.apk`，最低系统为 Android 8.0。项目使用 Gradle Wrapper 9.4.1 与 AGP 9.2.1。

在 WSL 中也可以运行 `./vl`。如需使用连接 Windows 的手机，设置 `VOCALLAB_ADB` 为 WSL 可访问的 Windows adb.exe 路径，并设置 `VOCALLAB_OUTPUT` 为 Windows 挂载目录。用 `./deploy --install` 测试、打包并安装，连接多台设备时在末尾加设备序列号。
