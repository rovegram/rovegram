# Rovegram Windows 1.1.0

x64 portable · 20018 · Telegram Desktop [7.5.3](https://github.com/telegramdesktop/tdesktop/tree/2ace1e894515be4cf8c9e9c69347346404effe42)。

## 准备源码

在仓库根目录执行下列命令。输出目录必须是仓库外尚不存在的短路径。后面的步骤都在输出目录内进行。

```powershell
python assemble.py Windows ../Rovegram-Windows
cd ../Rovegram-Windows
```

## 外部输入

需要 Python 3.11+ 和 Git。请在本目录运行命令。`restore_inputs.py` 按 `external-sources.json` 的固定提交取得未改动的 tinylid 和 widget-sandbox，逐文件校验 SHA-256，再按 `external-inputs.json` 校验构建所需的外部二进制。先确认你有权使用这些组件。工具不会替换已有的不匹配文件。已准备好源码时可用 `--offline --mirror <本地目录>` 复核，镜像中的输入文件需保持清单中的子路径。

`DEPENDENCIES.json` 记录上游来源。请把应用凭据和签名材料保存在仓库之外，勿提交本机缓存。

## 构建流程

1. 使用 Windows x64、MSVC C++ 工具、Windows SDK、CMake、Ninja、Python、Git、NuGet 和 Rust MSVC 1.96.1（含 rust-src）。先检查 [工具链路径](scripts/toolchain.ps1) 与 [环境脚本](scripts/environment.ps1)。将工具放入对应目录或调整为本机安装位置。使用短路径和干净的依赖源码目录。Qt 在 build/qt-release 中单独构建。
2. 运行 `python restore_inputs.py --portable-zip <本机的原版1.1.0便携ZIP路径>`。读取并校验其中的 MSVC 运行库和翻译运行时文件清单。也可通过本地镜像提供这两项。DirectX 编译器输入来自固定版本的上游依赖。
3. 对照 [上游构建文档](https://github.com/telegramdesktop/tdesktop/tree/2ace1e894515be4cf8c9e9c69347346404effe42/docs) 和 `DEPENDENCIES.json`，将 `dependencies` 中外置依赖按 `remote` 和 `commit` 放到相应的 `path`。有 `patch` 的应用所列补丁。优先使用 `bundledBuildTrees` 指定的实际源树。保留还原后的 `rove753`、`tlottie`、依赖补丁和源码中的本地改动。不要用旧版全局 WebRTC 覆盖 `rove753/tg_owt`。
4. 设置自己的 `TDESKTOP_API_ID` 和 `TDESKTOP_API_HASH`。本地 CMake 初始化入口为 [local-api.cmake](scripts/local-api.cmake)。不得提交 CMake 缓存。
5. 在 PowerShell 中按依赖顺序准备 Qt 及原生库，再构建客户端和翻译组件安装工具与便携包。详见脚本开头的参数与路径约定。

```powershell
.\scripts\build-deps.ps1
.\scripts\build-qt.ps1
.\scripts\build-webrtc.ps1
.\scripts\build-rust.ps1
.\scripts\build-release.ps1
python scripts/package_release.py
```

输出在 `dist/portable-layout-20018`。`package_release.py` 生成本地 ZIP 和配套的许可材料。发布自建版本前请配置自己的应用身份，随发行提供适用的许可和源码。见 [LICENSE](upstream/tdesktop-7.5.3/LICENSE)、[LEGAL](upstream/tdesktop-7.5.3/LEGAL) 与 [notices](notices/)。
