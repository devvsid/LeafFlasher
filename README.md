<p align="center">
  <img src="fastlane/metadata/android/en-US/images/featureGraphic.png" alt="Leaf Flasher Banner" />
</p>

<h1 align="center">Leaf Flasher</h1>

<p align="center">
  <b>Flash Android ROMs, <code>payload.bin</code> OTAs, <code>.img</code> partitions, Recovery ADB Sideload ZIPs, and grab full device logs phone-to-phone over USB OTG.</b><br />
  by <b>sid_imp</b> (<a href="https://github.com/devvsid">@devvsid</a> · <a href="https://t.me/sid_imp">Telegram</a>)
</p>

<p align="center">
  <a href="https://github.com/devvsid/LeafFlasher/releases/latest">
    <img src="https://img.shields.io/github/v/release/devvsid/LeafFlasher?style=for-the-badge&label=Release&logo=github&logoColor=white&color=10B981" alt="Latest Release" />
  </a>
  <a href="https://github.com/devvsid/LeafFlasher-PC/releases/latest">
    <img src="https://img.shields.io/badge/PC%20Edition-Windows%20%26%20Linux-0EA5E9?style=for-the-badge&logo=windows&logoColor=white" alt="Leaf Flasher PC" />
  </a>
  <a href="https://gitlab.com/fdroid/rfp/-/work_items/4779">
    <img src="https://img.shields.io/badge/F--Droid-RFP%20%234779-1976D2?style=for-the-badge&logo=f-droid&logoColor=white" alt="F-Droid RFP" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-Apache--2.0-16A34A?style=for-the-badge&logo=open-source-initiative&logoColor=white" alt="Apache-2.0 License" />
  </a>
</p>

<p align="center">
  <a href="#download">Download</a> •
  <a href="#guides">All Guides</a> •
  <a href="#features">Features</a> •
  <a href="#supported-devices--partitions">Supported Devices</a> •
  <a href="#screenshots">Screenshots</a> •
  <a href="#build-from-source">Build</a> •
  <a href="#credits">Credits</a>
</p>

---

**Leaf Flasher** lets you use one Android phone to flash, recover, and debug another phone over a USB OTG cable — no PC, no Termux scripts, and no root required on your host phone.

Fastboot, FastbootD, Android sparse chunking, OTA `payload.bin` unpacking, ADB Sideload, and full ADB / Fastboot diagnostic log capture are all implemented natively in Kotlin on top of Android's `UsbManager` API. The app works completely offline with zero ads, zero tracking, and no `INTERNET` permission in [`AndroidManifest.xml`](app/src/main/AndroidManifest.xml).

---

## Download

| Your device | Download |
| :--- | :--- |
| **Android** (Phone / USB OTG) | [Download APK](https://github.com/devvsid/LeafFlasher/releases/latest) |
| **Android** (Obtainium Auto-Update) | [Add to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.sid_imp.leaf%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fdevvsid%2FLeafFlasher%22%2C%22author%22%3A%22sid_imp%22%2C%22name%22%3A%22Leaf%20Flasher%22%7D) |
| **Windows PC** (Installer & Portable) | [Download Windows](https://github.com/devvsid/LeafFlasher-PC/releases/latest) |
| **Linux PC** (AppImage · .deb · .rpm · .tar.gz) | [Download Linux](https://github.com/devvsid/LeafFlasher-PC/releases/latest) |

- **Releases:** All signed Android APKs are built and published through [GitHub Actions](.github/workflows/build-and-release.yml).
- **Obtainium:** Tap **Obtainium** above on your phone to track releases automatically.
- **F-Droid:** Packaging request is tracked at [fdroid/rfp#4779](https://gitlab.com/fdroid/rfp/-/work_items/4779).

---

## Guides

Complete step-by-step walkthroughs for every platform (each guide links to all other guides and its respected platform downloads):

| Guide | Covers | Direct Link |
| :--- | :--- | :--- |
| **Android OTG Guide** | USB OTG setup, ROM wizard, single `.img`, OTA extractor, sideload & full log grabber | [**Open Android Guide →**](docs/guides/ANDROID_GUIDE.md) |
| **Windows PC Guide** | Windows Setup / Portable, WinUSB driver self-checkup & repair, flashing & logs | [**Open Windows Guide →**](docs/guides/WINDOWS_GUIDE.md) |
| **Linux PC Guide** | AppImage / `.deb` / `.rpm`, `udev` setup, flashing & logs | [**Open Linux Guide →**](docs/guides/LINUX_GUIDE.md) |
| **Supported Devices & Custom ROM Partitions** | Compatible brands/chipsets, A/B `super`, `*_dlkm`, legacy A-only & custom ROM partition matrix | [**Open Device & Partition Matrix →**](docs/guides/SUPPORTED_DEVICES.md) |

---

## Screenshots

| | | |
| :---: | :---: | :---: |
| <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" width="210" alt="Flasher Home" /><br />**Flasher Home** | <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" width="210" alt="ROM Browser" /><br />**ROM Browser** | <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.png" width="210" alt="Payload Unpacker" /><br />**Payload Unpacker** |
| <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.png" width="210" alt="Partitions Inspector" /><br />**Partitions Inspector** | <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/5.png" width="210" alt="Guided 4-Step Setup" /><br />**Guided 4-Step Setup** | <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/6.png" width="210" alt="Final Check Summary" /><br />**Final Check Summary** |
| <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/7.png" width="210" alt="Partition Flasher" /><br />**Partition Flasher** | <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/8.png" width="210" alt="ADB Sideload" /><br />**ADB Sideload** | <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/9.png" width="210" alt="Tools & Command Runner" /><br />**Tools & Command Runner** |

---

## Tabs Overview

| Tab | What it does |
| :--- | :--- |
| **Flasher** | Loads ROM `.zip` / `payload.bin` packages or extracted folders, walks through 4 setup questions (slot, wipe, extra `.img`, dm-verity), and handles Bootloader ↔ FastbootD reboots automatically. |
| **Partition** | Flashes a single `.img` (`boot.img`, `init_boot.img`, `recovery.img`, `vendor_boot.img`, `vbmeta.img`, `super_empty.img`, etc.) with automatic target matching and sparse splitting, or extracts selected `.img`s straight out of ROM ZIPs. |
| **Sideload** | Native USB ADB + `sideload-host` engine for flashing GApps, Magisk, KernelSU, and recovery OTA `.zip`s over OTG. |
| **Tools** | **Command Runner** with dynamic terminal and file **Attach**, **Reboot Controls**, **Set Active Slot**, **Grab Device Logs** (full debug ZIP bundle + share), and **Format Data**. |

---

## Features

- **Flash Full ROMs Phone-to-Phone:** Flash ROM archives (`.zip`, `.7z`, `.tar`, `.tar.gz`/`.tgz`, `.tar.xz`/`.txz`, `.tar.bz2`, `.tar.zst`, `.gz`/`.xz`/`.bz2`/`.zst`, including nested archives), OTA `payload.bin` ROMs, or extracted folders with a 4-step guide (Slot A / B / A+B, **Restart Phone / Bootloader / Reboot Recovery**, Clean or Dirty flash, per-image Flash/Skip exclusions, extra `.img` files with automatic target prompt for unrecognized filenames, optional Port ROM logical partition cleanup, and dm-verity disable).
- **Non-Panic Flashing Guidance & Same-Phase Fail-Safe Resume:** Displays live cable & FastbootD instructions above progress so mode reboots never confuse you; if interrupted or failed, **Continue Flashing** safely resumes within the active phase without re-flashing Bootloader firmware, and 1-click **Fix This Error** repairs handle `super` space cleanup or FastbootD switching.
- **Upper Auto-Fade Banner & Click-Anywhere Popups:** High-visibility upper status banner reports Success or Failure across every tab and automatically fades out after 5 seconds; tap anywhere outside popups to dismiss them instantly.
- **Universal Mode Detection & Reliable FastbootD USB Handshake:** Smoothly detects **OS ADB**, **Recovery ADB**, **ADB Sideload**, **Bootloader**, and **FastbootD** over USB OTG with serialized reconnect handling (no double FastbootD USB prompts or "Always open" connection drops).
- **1-Click Grab Device Logs (`Tools` Tab):** Captures a complete `.zip` bundle into `Downloads/LeafFlasher/logs/` with one-tap **Share ZIP** — including `recovery.log`, `logcat.log`, `dmesg.log`, `last_boot.log` (`pstore`), `props.log`, `ps.log`, `mount.log`, `df.log`, `lsof.log`, `lsmod.log`, `selinux.log`, `tombstones.log`, `block_devices.log`, `blkid.log`, `fs_errors.log`, `kernel_issues.log`, `init_status.log`, `crashdumps.log`, `zygote_pid.log`, `surfaceflinger_pid.log`, `debuggerd`, `getvar all`, and `oem dmesg`.
- **Single `.img` & Root Image Extractor:** Flash custom recoveries (`TWRP`/`OrangeFox`), custom kernels, or patched `boot`/`init_boot` images — or pull specific `.img`s out of multi-GB OTA ZIPs into `Downloads/LeafFlasher`.
- **Smooth Transitions & 35 Languages:** Responsive Compose spring/fade window & tab transitions, dynamic AMOLED UI, and **35 full offline languages**.

---

## Supported Devices & Partitions

**Most unlockable Android devices work with Leaf Flasher** across **Android OTG, Windows PC, and Linux PC** using standard Fastboot, FastbootD, `payload.bin`, dynamic `super`, legacy A-only, and Recovery ADB / Sideload protocols.

| Brand / Series | Architecture & Partitions | Supported Custom ROM Formats | Supported Modes |
| :--- | :--- | :--- | :--- |
| **Google Pixel** *(4 – 9, Fold, Tablet)* | A/B & Virtual A/B Dynamic (`super`, `init_boot`, `vendor_kernel_boot`, `dtbo`) | Factory `.zip`, OTA `payload.bin`, extracted `.img`s, Recovery `.zip` | Bootloader, FastbootD, OS ADB, Recovery ADB, Sideload |
| **Nothing & CMF** *(Phone 1 / 2 / 2a / Plus / CMF 1)* | Virtual A/B Dynamic (`super`, `boot`, `init_boot`, `vendor_boot`, `*_dlkm`) | NothingOS & Custom ROM `payload.bin` `.zip`, `.img` folders | Bootloader, FastbootD, OS ADB, Recovery ADB, Sideload |
| **Xiaomi / Redmi / POCO** *(Snapdragon & Dimensity)* | Virtual A/B Dynamic (`super`, `mi_ext`, `cust`, `*_dlkm`) & A-only | Fastboot bundles, HyperOS / AOSP `payload.bin`, `.img` sets | Bootloader, FastbootD, OS ADB, Recovery ADB, Sideload |
| **OnePlus / Realme / OPPO** *(Unlocked bootloaders)* | Virtual A/B Dynamic (`super`, `my_product`, `my_stock`, `odm`, `vendor_dlkm`) | OxygenOS / ColorOS `payload.bin`, `.img` dumps, Recovery `.zip` | Bootloader, FastbootD, OS ADB, Recovery ADB, Sideload |
| **Motorola & Sony Xperia** | A/B & Virtual A/B Dynamic (`boot`, `init_boot`, `dtbo`, `super`) | Factory `.zip`, AOSP / Open Devices `payload.bin`, `.img`s | Bootloader, FastbootD, OS ADB, Recovery ADB, Sideload |
| **MediaTek Dimensity / Helio & Treble GSIs** | Dynamic (`preloader`, `lk`, `scp`, `tee`, `super`) & Legacy A-only | Custom ROM ports, `system.img` GSIs, `super_empty.img`, `.zip`s | Bootloader, FastbootD, OS ADB, Recovery ADB, Sideload |
| **Custom Recoveries** *(TWRP / OrangeFox / Lineage / PitchBlack)* | All A-only, A/B & Virtual A/B layouts | Magisk, KernelSU, GApps, AnyKernel3, OTA `.zip`s | Recovery ADB, ADB Sideload, OS ADB |

> Full chipset details, partition phase explanations, and non-Fastboot exceptions (such as stock Samsung Download Mode) are documented in [**Supported Devices & Custom ROM Partitions →**](docs/guides/SUPPORTED_DEVICES.md).

---

## Requirements

- **Host phone:** Android 7.0+ (API 24) with USB Host / OTG support
- **Cable:** Data-capable USB OTG adapter + cable, or USB-C to USB-C data cable
- **Target phone:** Unlocked bootloader for Fastboot / FastbootD flashing

> [!CAUTION]
> Flashing partitions or formatting userdata modifies system software and erases user data when Clean Flash or Format Data is selected. Always double-check that the ROM or `.img` matches your exact phone model.

---

## Build from Source

Release APKs are built from source by [GitHub Actions](.github/workflows/build-and-release.yml).

```bash
git clone https://github.com/devvsid/LeafFlasher.git
cd LeafFlasher

chmod +x gradlew
./gradlew testDebugUnitTest
./gradlew assembleRelease
```

On Windows PowerShell:

```powershell
.\gradlew.bat testDebugUnitTest assembleRelease
```

The APK is generated at `app/build/outputs/apk/release/app-release.apk`. If no `LEAF_KEYSTORE_*` environment variables are set, Gradle signs it with the local debug key so it remains installable on Android.

---

## Credits

- [**syedinsaf/otaripper**](https://github.com/syedinsaf/otaripper) — inspiration for zero-copy `payload.bin` parsing, parallel extraction, and buffer pooling (`Apache-2.0`)
- [**AOSP (`system/core`)**](https://android.googlesource.com/platform/system/core/) — Fastboot, FastbootD, sparse image, AVB 2.0 `vbmeta`, and ADB USB / `sideload-host` protocol references (`Apache-2.0`)
- [**Apache Commons Compress**](https://github.com/apache/commons-compress) — BZip2 decompression (`Apache-2.0`)
- [**Tukaani XZ for Java**](https://github.com/tukaani-project/xz-java) — XZ / LZMA2 decompression and `BasicArrayCache` (`Public Domain / 0BSD`)
- [**luben/zstd-jni**](https://github.com/luben/zstd-jni) — Zstandard decompression (`BSD-2-Clause / BSD-3-Clause`)
- [**Jetpack Compose & AndroidX**](https://github.com/androidx/androidx) (`Apache-2.0`)
- [**Kotlin & kotlinx.coroutines**](https://github.com/Kotlin/kotlinx.coroutines) (`Apache-2.0`)
- [**Nunito Font**](https://github.com/googlefonts/nunito) (`SIL OFL 1.1`)

---

## License & Contact

Copyright © 2026 **sid_imp** — Licensed under the [**Apache License, Version 2.0**](LICENSE) (see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE)).

- **GitHub:** [@devvsid](https://github.com/devvsid)
- **Telegram:** [@sid_imp](https://t.me/sid_imp)
- **F-Droid RFP:** [fdroid/rfp#4779](https://gitlab.com/fdroid/rfp/-/work_items/4779)
