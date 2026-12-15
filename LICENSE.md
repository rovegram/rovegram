# 许可与署名

本项目保留各组件原有版权、授权声明与例外。使用或再发布时请对照各源文件与下列条文。

- **Android**　保留 [Telegram Android 的 GPL v2 全文](Android/LICENSE)。注明 “version 2 or later” 的文件允许选用更高版本。部分依赖适用其他条款，例如 [tinyasr 的 GPL v3](Android/TMessagesProj/jni/tinyasr/LICENSE) 及 [Boost Software License](Android/docs/rovegram/third-party/BOOST_LICENSE_1_0.txt)。请一并核对组合构建采用的许可版本。
- **Windows**　见 [Telegram Desktop 的 GPL v3 全文](Windows/upstream/tdesktop-7.5.3/LICENSE)、[版权和例外](Windows/upstream/tdesktop-7.5.3/LEGAL) 与 [第三方声明](Windows/notices/)。OpenSSL 例外的范围依上游原文。
- Rovegram 对上述客户端的修改随各自适用的客户端许可提供。第三方文件、模型和工具保留原权利人各自的许可。软件许可不授予品牌背书、官方 API 身份或签发权限。
- 每端的 `DEPENDENCIES.json` 记录依赖版本，`external-sources.json` 和 `external-inputs.json` 记录需独立取得的上游组件及输入。外部组件的使用和再分发请向各自权利人确认。
- 使用 assemble.py 还原源码时，工具会从锁定的上游版本一并恢复各组件的作者、版权和许可文件。分发源码和二进制文件时请保留对应声明。
