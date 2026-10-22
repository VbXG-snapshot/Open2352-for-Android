# Open2352

Android USB CD 播放与抓轨应用，可在 Android 设备上播放 CD-DA 音乐光盘，并可将音轨保存为 WAV / FLAC。

## 运行条件

- Android 5.0 及以上，设备需支持 USB Host / OTG。
- 连接兼容的 USB 光驱，必要时使用独立供电的 USB Hub。
- 兼容性取决于设备、光驱及供电条件，请以实际使用为准。

## 构建

使用 Android Studio 打开项目，安装 Android SDK 37 和 Build Tools 37.0.0 后构建 `app`。仓库已提供 Gradle Wrapper，当前使用 Gradle 9.8.0，无需单独安装 Gradle。命令行构建可在项目目录运行 `./gradlew :app:assembleDebug`，Windows PowerShell 使用 `.\gradlew.bat :app:assembleDebug`。

## 源码与测试

- 应用源码：`app/src/main/kotlin/org/open2352/player/`，界面入口为 `ui/MainActivity.kt`，播放、设备通信和抓轨分别位于 `engine/`、`usb/`、`scsi/`、`rip/`。
- 测试代码：`app/src/test/kotlin/`；测试资源：`app/src/test/resources/`，不属于应用生产源码。

## License

Copyright 2026 VbXG

除另有声明的第三方代码与资源外，本项目采用 [Apache License 2.0](LICENSE) 开源。
第三方代码、依赖与资源仍遵循各自的许可证。

内嵌字体 Roboto 与 Source Han Sans 使用 SIL OFL 1.1，Roboto Condensed 使用 Apache-2.0。
字体版权声明与 OFL 全文见 [第三方字体许可证](app/src/main/res/raw/third_party_licenses.txt)，Apache-2.0 全文见 [LICENSE](LICENSE)；应用内“关于 → 第三方”也可查看。
