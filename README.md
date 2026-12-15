<p align="center">
  <a href="https://rovegram.com/">
    <picture>
      <source media="(max-width: 600px) and (prefers-color-scheme: dark)" srcset="assets/header-mobile-dark.png">
      <source media="(max-width: 600px)" srcset="assets/header-mobile.png">
      <source media="(prefers-color-scheme: dark)" srcset="assets/header-dark.png">
      <img src="assets/header.png" width="100%" alt="Rovegram · Familiar Telegram. More freedom.">
    </picture>
  </a>
</p>

<p align="center">
  <a href="https://rovegram.com/download"><img src="assets/download.png" width="148" height="44" alt="从官网下载 Rovegram 客户端"></a>&nbsp;&nbsp;<a href="https://rovegram.com/"><img src="assets/website.png" width="120" height="44" alt="Rovegram 官方网站"></a>
</p>

<p align="center">多账号 · 本地翻译 · 批量保存 · 会话分组</p>

## 客户端与源码

Rovegram 是独立开发的第三方 Telegram 客户端，与 Telegram 官方团队无隶属关系。Android 版和 Windows 便携版均可从[官网下载](https://rovegram.com/download)。

| 平台 | 版本 | 上游 | 构建指南 |
| --- | --- | --- | --- |
| Android arm64 | 1.3.0 · 74219 | [Telegram Android 13.4.6](https://github.com/TelegramMessenger/Telegram-Android/tree/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7) | [Android](Android/README.md) |
| Windows x64 便携版 | 1.1.0 · 20018 | [Telegram Desktop 7.5.3](https://github.com/telegramdesktop/tdesktop/tree/2ace1e894515be4cf8c9e9c69347346404effe42) | [Windows](Windows/README.md) |

自行构建时，请使用自己的应用身份和服务配置，并手动安装后续版本。各客户端的许可和第三方署名见[许可与署名](LICENSE.md)。仓库根目录的 Apache 2.0 许可不替代各组件的许可声明。

## 准备源码

仓库包含项目源码、资源、构建配置、补丁和许可文件。与上游一致的文件（包括第三方许可与署名）按平台记录在 `sources.lock.json` 中。请使用 Python 3.11 以上版本和 Git 2.45 以上版本，在仓库根目录执行所需平台的命令。输出目录须在仓库外且尚不存在。Windows 建议使用短路径并启用长路径支持。

```powershell
python assemble.py Android ../Rovegram-Android
python assemble.py Windows ../Rovegram-Windows
```

首次运行需要联网下载指定提交。工具只写入清单列出的文件，校验路径、Git 对象和补丁结果。源文件按项目路径保留，部分改动以统一差异格式放在各平台的 `patches/` 目录。请在还原后的目录内开发和编译，具体依赖准备、应用身份和签名配置见平台指南。还原过程本身不会安装 SDK 或编译程序。

在已有对应 Git 对象的环境中，可使用 `--local repositories.json` 离线还原源码。该文件是从清单中每个 `directory` 值到本地仓库绝对路径的 JSON 映射，空字符串表示平台根仓库。不要将本地路径或凭据提交到版本库。额外构建输入由各平台的 `restore_inputs.py` 单独校验。

## Building from source

You can [download Rovegram for Android and Windows from the official website](https://rovegram.com/download).

This repository contains the Rovegram client changes, resources, build scripts, patches and license notices. Run the command for your platform above to assemble a fresh working tree from pinned upstream commits. Follow the platform guide inside the output directory to restore external inputs and build with your own credentials. Rovegram is independent of Telegram.
