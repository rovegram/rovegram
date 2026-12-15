# Rovegram Android 1.3.0

应用版本码 74219，基于 [Telegram 13.4.6](https://github.com/TelegramMessenger/Telegram-Android/tree/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7)。`APP_VERSION_CODE` 基值为 7421，最终版本码包含构建变体后缀。

## 准备源码

在仓库根目录执行下列命令。输出目录必须是仓库外尚不存在的短路径。后面的步骤都在输出目录内进行。

```powershell
python assemble.py Android ../Rovegram-Android
cd ../Rovegram-Android
```

## 外部输入

需要 Python 3.11+ 和 Git。请在本目录运行命令。`restore_inputs.py` 按 `external-sources.json` 的固定提交取得未改动的 tinylid 和 widget-sandbox，逐文件校验 SHA-256，再按 `external-inputs.json` 校验构建所需的外部二进制。先确认你有权使用这些组件。工具不会替换已有的不匹配文件。已准备好源码时可用 `--offline --mirror <本地目录>` 复核，镜像中的输入文件需保持清单中的子路径。

`DEPENDENCIES.json` 记录上游来源。请把应用凭据和签名材料保存在仓库之外，勿提交本机缓存。

## 构建流程

1. 安装 JDK 17、Android SDK 36、NDK 27.2.12479018 和项目 Gradle 文件要求的 CMake。配置 `ANDROID_HOME` 或在本机创建 `local.properties`。使用仓库自带的 Gradle Wrapper。以 `python restore_inputs.py` 恢复依赖。
2. 通过环境变量配置 `ROVEGRAM_API_ID` 和 `ROVEGRAM_API_HASH`。也可在本地忽略的 `rovegram.local.properties` 文件内配置这两项。将 `ROVEGRAM_FIREBASE_CONFIG` 指向仓库外、属于自己项目及包名的 Firebase 配置。需要地图、身份验证或华为服务时，分别配置 `ROVEGRAM_MAPS_KEY`、`ROVEGRAM_SAFETYNET_KEY`、`ROVEGRAM_GOOGLE_AUTH_CLIENT_ID`、`ROVEGRAM_HUAWEI_APP_ID`。
3. 在 `gradle.properties` 中把 `APP_PACKAGE` 的示例值 `org.example.rovegram` 改为自己的包名，并使用自己的签名。正式构建需配置 `ROVEGRAM_SIGNING_STORE_FILE`（PKCS12）、`ROVEGRAM_SIGNING_PASSWORD_FILE`（仓库外单行文件）、`ROVEGRAM_SIGNING_KEY_ALIAS` 和 `ROVEGRAM_SIGNING_CERT_SHA256`（64 位十六进制）。检查 [签名脚本](Tools/rovegram/formal-signing.gradle) 与 [Firebase 脚本](Tools/rovegram/firebase-identity.gradle)。
4. 默认本地数据前缀为 rovegram，主题标识前缀为 Rovegram。升级已有发行版时，将环境变量 `ROVEGRAM_DATA_PREFIX` 和 `ROVEGRAM_THEME_PREFIX` 分别设置为原发行版的存储和主题前缀，保持应用身份和签名一致。改动前先验证旧版设置、置顶、主题与任务恢复。
5. 下例构建 arm64 发行变体。Windows PowerShell 可直接调用 Wrapper 主类。类 Unix 系统可用 `./gradlew` 代替 Java 和 Wrapper 主类，并去掉 Windows 初始化参数。

```powershell
java -classpath gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain --init-script Tools/rovegram/windows-build.init.gradle :TMessagesProj_App:assembleAfatRelease -ProvegramFormalRelease=true -ProvegramTargetAbis=arm64-v8a -Pandroid.injected.build.abi=arm64-v8a -Dorg.gradle.java.compile-classpath-packaging=true
```

应用包位于 `TMessagesProj_App/build/outputs/apk`。本地签名与官方签名不同，请避免覆盖已有安装。保留 [上游许可](LICENSE)、各组件的许可及变更声明。
