# EchoDeck

EchoDeck is a free, open-source Android app for playing blind-accessible games on your phone: Windows audio games, PC games with community accessibility mods, and Linux and web audio games. It's built for screen reader users first. Game speech goes straight to your Android screen reader (Backtalk or SandFly) or to Android text-to-speech, and you can play with a keyboard or with Direct Touch.

EchoDeck continues [VoxDeck](https://github.com/devinprater/VoxDeck) by Devin Prater, which is itself built on [GameNative](https://github.com/utkarshdalal/GameNative). It's a separate app, not an official VoxDeck or GameNative release, and it installs beside either of them.

## Install

1. Download `echodeck-<version>-arm64.apk` from the newest release on the [Releases page](https://github.com/shuteye4220/VoxDeck/releases). Releases marked "pre-release", like **echodeck-latest**, are untested builds of the newest code.
2. Optional: check the download. Each APK has a `.sha256` file beside it. On a computer, put both in one folder and run `sha256sum -c echodeck-<version>-arm64.apk.sha256`.
3. Install the APK. You need Android 10 or later on an ARM64 device.
4. Open EchoDeck. If you use Backtalk, turn on **Let other apps speak** in Backtalk's settings and allow EchoDeck in its Apps list.

Later releases install over the top as updates and keep your games and settings.

### Coming from VoxDeck

EchoDeck has its own app ID (`app.echodeck`), so it doesn't replace VoxDeck or the old "VoxDeck Fork" build. Games and settings don't carry over: install your games again in EchoDeck, then uninstall the old app when you're happy.

## What EchoDeck adds to VoxDeck

- **Read Screen Text**: reads the game screen aloud using text recognition on your phone, for games that draw their text instead of speaking it.
- **More SAPI 5 games speak**, including Manamon 2: support for memory streams, For Each over voices, a default audio output, and silent warm-up text.
- **Audiogame Manager games** install silently, launch straight away, and get EchoDeck's speech bridge.
- **Backtalk speech**: EchoDeck asks Backtalk for permission to speak, so game speech reaches it.
- **Android text-to-speech** finds every speech engine on the phone.
- **Library cards** are one screen reader item each, with actions such as Edit Container and Uninstall.
- **Screen reader fixes** for the Wine debug channel picker, and a speech test that explains what it's checking.
- **No telemetry**: no PostHog, no RevenueCat, and no checks against GameNative's update server.

See [CHANGELOG.md](CHANGELOG.md) for every release.

## Everything it can do

### Screen-reader-first interface

- Tabs for **My Library**, **Audiogame Manager**, **Accessibility Mods**, **Linux Games** and **Stores & Settings**, built for Backtalk, SandFly, TalkBack and hardware keyboards.
- Spoken progress for downloads, extraction, installation and game start-up.
- GameNative's visual interface is one switch away when you need it.

### Speech from Windows games, with no PC screen reader

- **NVDA Controller and Tolk**: Windows `nvdaControllerClient32/64.dll` and `Tolk.dll` bridges that pass speech to EchoDeck.
- **Win32 and UIA** (`android-wine-access`): a port of Stormux `wine-access` that reads Win32 dialogs, menus, edit boxes and UIA notifications (Prism mods).
- **SAPI 5**: a COM `sapi.dll` bridge for older VB6 and SAPI 5 audio games.
- Rapid speech from menus is paced so SandFly never drops it, or you can switch to Android text-to-speech for unlimited speed.

### Touch and keyboard

- SandFly and Backtalk **Direct Touch Regions** on the in-game Play Pad, with Explore by Touch kept on menus and toolbars.
- Full physical keyboard passthrough, a **Type Text** dialog (also a three-finger swipe up), **Repeat Speech** and the **EchoDeck Menu**.

### Game catalogs

- **Stormux Audiogame Manager**: 206 Windows audio games, with automatic speech bridge patching and clean uninstall.
- **Accessibility Mods**: 291 blind-accessible PC games from the community list, kept current from blindgaming.net, plus one-tap mod installers for Final Fantasy I–VI Pixel Remaster, Persona 4 Golden, Slay the Spire, Stardew Valley and Balatro.
- **JVPA Games**: the jeuxvideopouraveugles.fr catalog.
- **Stormux Linux Game Manager**: 57 Linux and browser audio games, with speech through Speech Dispatcher, `spd-say` and `espeak-ng` stand-ins.
- Steam, GOG, Epic and Amazon libraries, with a **Blind-Accessible** filter.

EchoDeck links to these catalogs and downloads games from their own sources. It doesn't include any games itself.

## Reporting a problem

Open an [issue](https://github.com/shuteye4220/VoxDeck/issues/new/choose). The form asks for your phone, Android version, screen reader and the game, which are usually what's needed to reproduce a problem.

EchoDeck is maintained by one person in their spare time, so replies can take a while.

## Privacy

EchoDeck doesn't collect analytics. Some features that come from GameNative still contact other services; see the [privacy policy](PrivacyPolicy/README.md) for the full list.

## Building from source

1. Clone the repository with its submodules:
   ```bash
   git clone --recursive https://github.com/shuteye4220/VoxDeck.git
   cd VoxDeck
   ```
2. Run the accessibility tests and build the ARM64 APK:
   ```bash
   ./gradlew :app:testModernDebugUnitTest --tests "app.gamenative.accessibility.*" :app:assembleModernRelease
   ```
   A release build is signed with the debug key unless you sign it yourself.
3. Optional: rebuild the Windows speech bridges (`native/speech-bridge`, `native/sapi-bridge`, `native/wine-access-android`) with `mingw-w64`, or `tools/linux-speech/spd-say.c` with the Android NDK. Prebuilt copies are in `app/src/main/assets/voxdeck/`.

The Kotlin package is still `app.gamenative` and many classes are still called `VoxDeck…`, to keep merging from upstream simple. Only the app's name and ID changed.

See [CONTRIBUTING.md](CONTRIBUTING.md) if you'd like to help.

## Credits and licences

EchoDeck is licensed under the **GNU General Public License v3.0** ([LICENSE](LICENSE)).

- Copyright © 2026 shuteye4220, for EchoDeck's changes.
- Built on **VoxDeck** by Devin Prater (GPL-3.0), which is built on **GameNative** by Utkarsh Dalal and contributors (GPL-3.0). Their copyright notices are kept throughout the source.
- The **Windows accessibility bridge** (`native/wine-access-android/`) adapts Stormux [wine-access](https://git.stormux.org/storm/wine-access) under **LGPL-2.1** (see `native/wine-access-android/LICENSE`).
- **Game catalogs and community data**: [Stormux Audiogame Manager](https://git.stormux.org/storm/audiogame-manager), [Stormux Linux Game Manager](https://git.stormux.org/storm/linux-game-manager), [blind-accessible-games-list](https://github.com/ChristendomStrategist/blind-accessible-games-list), [blindgaming.net](https://blindgaming.net/) and [jeuxvideopouraveugles.fr](https://jeuxvideopouraveugles.fr/).
- **Android screen reader protocols**: [SandFly](https://github.com/aaron-gh/SandFly) and Backtalk (`ISpeechControl` and Direct Touch Regions).
- More components and their licences are listed in [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES).

EchoDeck isn't affiliated with GameNative, Valve, GOG, Epic, Amazon, HIMS or any game publisher. All trademarks belong to their owners.

### Changes from upstream

As GPL-3.0 section 5 asks, here's where EchoDeck differs from the VoxDeck code it started from. Every change is in this repository's Git history, and [CHANGELOG.md](CHANGELOG.md) lists them by release. Comparing against Devin Prater's repository shows the full difference.
