# Windows 本机翻译运行时来源

运行时全部随便携包放在 `runtime/translation`，不向系统安装 Python 或全局依赖。版本、官方下载地址及 SHA-256 固定在 `runtime/translation/dependencies.lock.json`。重建入口是 `scripts/prepare_translation_runtime.py`。

- Python 3.14.10：官方 Windows x64 embedded distribution，许可证随 `python/LICENSE.txt` 保留。
- CTranslate2 4.9.1：OpenNMT / SYSTRAN，MIT，见 `CTranslate2-MIT.txt`。
- SentencePiece 0.2.3：Google，Apache-2.0，见 `SentencePiece-Apache-2.0.txt`。
- BPE 模型采用 Argos 的 Moses + BPE 流程。`rove_bpe.py` 固定上游提交 `f5eedd9385407743db53d6512dbed29d81a21b5e`，保留文件内 MIT 许可；来源及 SHA-256 写入依赖锁。Sacremoses 0.2.0 及 regex、click、joblib、tqdm、cloudpickle、colorama 的版本和文件哈希亦固定，wheel 许可原样保留。
- NumPy 2.5.5、py3langid 0.4.0、PyYAML 6.0.4、setuptools 84.2.1：各 wheel 的 dist-info/license 及传递组件许可原样保留在运行时中。
- Intel OpenMP：CTranslate2 wheel 内 `libiomp5md.dll` 与官方 NuGet `intelopenmp.redist.win 2025.3.0.640` 中同名文件逐字节一致，SHA-256 `982233366b0afcda1e0f55a0b134097e35b779613f54ddb69e685e6cd06b755f`。保留该官方包的 `Intel-OpenMP-license.txt`、`Intel-OpenMP-third-party-programs.txt`。来源：`https://api.nuget.org/v3-flatcontainer/intelopenmp.redist.win/2025.3.0.640/intelopenmp.redist.win.2025.3.0.640.nupkg`。
- 推理强制 CPU int8，最多两个已加载模型用于英语中转；本包不分发 wheel 内的 `cudnn64_9.dll`。CTranslate2 自带的 GPU 编译代码未启用。
- MSVC 运行库：`msvcp140.dll` 来自 MSVC 14.44.35207 工具包；Python / SentencePiece wheel 自带其余所需应用内运行库。

模型按需从 Argos 官方目录下载；每个安装目录保留原包的 README、metadata、版权说明，并记录来源 URL 和下载文件 SHA-256。该 SHA-256 用于校验本地文件完整性，不能验证发布者身份。中英 1.9 模型原包说明将 OPUS-MT 模型列为 CC-BY 4.0，并引用 Jörg Tiedemann 与 Santhosh Thottingal（2020）的 OPUS-MT 论文；原说明随安装保留。模型不放入默认便携发行包。

本地翻译缓存只在内存中，最多 256 条 / 2 MiB 文本；工作进程空闲 30 秒释放。安装语言模型需要联网。本地推理进程不会上传待译文本。自动模式下，主客户端可能将待译文本发送给 Telegram 官方翻译服务。需要离线翻译时，请选择“仅本机”。
