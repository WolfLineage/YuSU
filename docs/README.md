**English** | [Español](README_ES.md) | [简体中文](README_CN.md) | [繁體中文](README_TW.md) | [日本語](README_JP.md) | [한국어](README_KR.md) | [Polski](README_PL.md) | [Português (Brasil)](README_PT-BR.md) | [Türkçe](README_TR.md) | [Русский](README_RU.md) | [Tiếng Việt](README_VI.md) | [Indonesia](README_ID.md) | [עברית](README_IW.md) | [हिंदी](README_IN.md) | [Italiano](README_IT.md)

# YuSU

<img src="./logo.png" width="108" alt="YuSU logo">

A kernel-based Android root solution forked from KernelSU, enhanced with a shared Rust core, timing-hardened SELinux stealth, built-in SuSFS/ReSuSFS configuration, dual-pane Root File Manager & Terminal, and a full `.fpt` Theme Store engine.

[![Latest release](https://img.shields.io/github/v/release/WolfLineage/YuSU?label=Release&logo=github)](https://github.com/WolfLineage/YuSU/releases/latest)
[![Telegram](https://img.shields.io/badge/Follow-Telegram-blue.svg?logo=telegram)](https://t.me/Yeaa886)
[![License: GPL v2](https://img.shields.io/badge/Kernel-GPL%20v2-orange.svg?logo=gnu)](https://www.gnu.org/licenses/old-licenses/gpl-2.0.en.html)
[![GitHub License](https://img.shields.io/github/license/WolfLineage/YuSU?logo=gnu)](/LICENSE)

## Features

- **Kernel-based `su` & App Profile**: Fine-grained per-app root profiles, mount-namespace isolation, and cumulative umount policies.
- **Timing-hardened `selinux_hide`**: Callsite-hook SELinux context filtering with near-native lookup latency and SID-safe `/access` checks.
- **Shared Rust Core (`ksu-core` / `libyscore.so`)**: Unified Rust JNI/FFI engine powering Manager supercalls, PTY terminal, OTA payload / Boot KMI detection, and multi-format archive operations (ZIP / TAR / 7Z / GZ / BZ2 / XZ).
- **Built-in SuSFS / ReSuSFS**: Native LKM management and hiding configuration directly inside the Manager.
- **Dual-pane Root File Manager & Terminal**: MT2-style dual-pane browsing, direct copy/move/extract inside archives, third-party file picker support, and an integrated interactive root shell.
- **Theme Store & `.fpt` Customization**: Online theme store, multi-page wallpapers & live video backgrounds, work-card surfaces, custom fonts, audio feedback, custom navigation icons, and Material 3 / Miuix dual UI modes.
- **Module & Metamodule Ecosystem**: Full support for KernelSU modules and pluggable metamodules.

## Compatibility

YuSU supports Android GKI 2.0 devices (`android12-5.10` through `android17-6.18`, LKM and GKI builds) across `arm64-v8a`, `x86_64`, and `riscv64`.

## Usage & Documentation

- [Releases & Downloads](https://github.com/WolfLineage/YuSU/releases/latest)
- [Documentation (`website/docs`)](/website/docs/)
- [Source Repository](https://github.com/WolfLineage/YuSU)

## Discussion

- Telegram: [@Yeaa886](https://t.me/Yeaa886)
- GitHub: [WolfLineage/YuSU](https://github.com/WolfLineage/YuSU)

## Security

For reporting security vulnerabilities, please see [SECURITY.md](/SECURITY.md).

## License

- Files under the `kernel` and `uapi` directories are [GPL-2.0-only](https://www.gnu.org/licenses/old-licenses/gpl-2.0.en.html). The `uapi` headers additionally carry the [Linux-syscall-note](https://spdx.org/licenses/Linux-syscall-note.html), so userspace programs may include them.
- All other parts except the `kernel` and `uapi` directories are [GPL-3.0-or-later](https://www.gnu.org/licenses/gpl-3.0.html).

## Author & Credits

### Maintainers
- **Author**: 屿上星
- **Special Thanks Contributor**: 苦涩 ([kusesad-1122](https://github.com/kusesad-1122))

### Open Source Acknowledgements
- [KernelSU](https://github.com/tiann/KernelSU): Official upstream kernel-based root solution that YuSU is forked from.
- [FinaSU](https://github.com/LyraVoid/FinaSU): Upstream GPL-3.0 theme store and UI customization engine.
- [FolkPatch](https://github.com/LyraVoid/FolkPatch): Upstream GPL-3.0 `.fpt` theme package and wallpaper surface specification.
- [ReSuSFS](https://github.com/ahmed-alnassif/ReSuSFS): Upstream GPL-3.0 SuSFS configuration and hiding rules engine.
- [Kernel-Assisted Superuser](https://git.zx2c4.com/kernel-assisted-superuser/about/): The original KernelSU idea.
- [Magisk](https://github.com/topjohnwu/Magisk): The powerful Android root toolkit.
- [genuine](https://github.com/brevent/genuine/): APK v2 signature validation.
- [Diamorphine](https://github.com/m0nad/Diamorphine): Rootkit techniques.
