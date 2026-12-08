[English](README.md) | [Español](README_ES.md) | **简体中文** | [繁體中文](README_TW.md) | [日本語](README_JP.md) | [한국어](README_KR.md) | [Polski](README_PL.md) | [Português (Brasil)](README_PT-BR.md) | [Türkçe](README_TR.md) | [Русский](README_RU.md) | [Tiếng Việt](README_VI.md) | [Indonesia](README_ID.md) | [עברית](README_IW.md) | [हिंदी](README_IN.md) | [Italiano](README_IT.md)

# YuSU

<img src="./logo.png" width="108" alt="YuSU logo">

基于 KernelSU 演进的 Android 内核级 Root 方案，集成共享 Rust 核心、抗时序侧信道 SELinux 隐匿、内置 SuSFS / ReSuSFS 配置、双窗格 Root 文件管理与终端，以及完整的 `.fpt` 主题商店与壁纸引擎。

[![Latest release](https://img.shields.io/github/v/release/WolfLineage/YuSU?label=Release&logo=github)](https://github.com/WolfLineage/YuSU/releases/latest)
[![Telegram](https://img.shields.io/badge/Follow-Telegram-blue.svg?logo=telegram)](https://t.me/Yeaa886)
[![License: GPL v2](https://img.shields.io/badge/Kernel-GPL%20v2-orange.svg?logo=gnu)](https://www.gnu.org/licenses/old-licenses/gpl-2.0.en.html)
[![GitHub License](https://img.shields.io/github/license/WolfLineage/YuSU?logo=gnu)](/LICENSE)

## 特性

- **内核级 `su` 与 App Profile**：精细化分应用授权配置、挂载命名空间隔离与累积卸载策略。
- **抗时序侧信道 `selinux_hide`**：基于 Callsite Hook 过滤 SELinux 策略上下文，消除双策略解析时序放大，`/access` 查询不污染 SID 表。
- **共享 Rust 核心（`ksu-core` / `libyscore.so`）**：统一驱动管理器 Supercall JNI、PTY 终端、OTA Payload / Boot KMI 解析与多格式归档引擎（ZIP / TAR / 7Z / GZ / BZ2 / XZ）。
- **内置 SuSFS / ReSuSFS**：管理器内直接提供 LKM 加载、隐藏规则与脚本配置界面。
- **双窗格 Root 文件管理与终端**：支持 MT2 风格压缩包内直接复制/移动/解压与写回、第三方应用文件选择器兼容以及内置交互式 Root 终端。
- **主题商店与 `.fpt` 美化引擎**：内置在线主题商店、分页面壁纸与动态视频背景、主页工作卡立绘表面、自定义字体/音效/底栏图标，完整适配 Material 3 与 Miuix 双界面风格。
- **模块与元模块生态**：完整支持 KernelSU 模块体系与可插拔元模块架构。

## 兼容状态

YuSU 支持 Android GKI 2.0 设备（`android12-5.10` ~ `android17-6.18`，LKM 与 GKI 模式），覆盖 `arm64-v8a`、`x86_64` 与 `riscv64` 架构。

## 下载与文档

- [最新版本下载（Releases）](https://github.com/WolfLineage/YuSU/releases/latest)
- [使用与构建文档（`website/docs`）](/website/docs/)
- [源码仓库](https://github.com/WolfLineage/YuSU)

## 讨论交流

- Telegram 频道：[@Yeaa886](https://t.me/Yeaa886)
- GitHub：[WolfLineage/YuSU](https://github.com/WolfLineage/YuSU)

## 安全性

有关报告安全漏洞的信息，请参阅 [SECURITY.md](/SECURITY.md)。

## 许可证

- 目录 `kernel` 和 `uapi` 下所有文件采用 [GPL-2.0-only](https://www.gnu.org/licenses/old-licenses/gpl-2.0.en.html) 协议。
- 除 `kernel` 和 `uapi` 目录外的其余部分采用 [GPL-3.0-or-later](https://www.gnu.org/licenses/gpl-3.0.html) 协议。

## 作者与鸣谢

### 作者与维护者
- **作者**：屿上星
- **鸣谢贡献者**：苦涩（[kusesad-1122](https://github.com/kusesad-1122)）

### 开源项目鸣谢
- [KernelSU](https://github.com/tiann/KernelSU)：YuSU 所基于的官方上游内核级 Root 方案。
- [FinaSU](https://github.com/LyraVoid/FinaSU)：上游 GPL-3.0 主题商店与界面美化引擎。
- [FolkPatch](https://github.com/LyraVoid/FolkPatch)：上游 GPL-3.0 `.fpt` 主题包与壁纸表面规范。
- [ReSuSFS](https://github.com/ahmed-alnassif/ReSuSFS)：上游 GPL-3.0 SuSFS 配置与隐藏规则引擎。
- [kernel-assisted-superuser](https://git.zx2c4.com/kernel-assisted-superuser/about/)：KernelSU 的最初灵感来源。
- [Magisk](https://github.com/topjohnwu/Magisk)：强大的 Android Root 工具箱。
- [genuine](https://github.com/brevent/genuine/)：APK v2 签名验证。
- [Diamorphine](https://github.com/m0nad/Diamorphine)：部分内核技巧参考。
