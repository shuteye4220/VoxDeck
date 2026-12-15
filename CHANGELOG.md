# Changelog

EchoDeck's releases. Version numbers follow [Semantic Versioning](https://semver.org/); before 1.0, any release may change behaviour.

## 0.2.0 (unreleased)

The first release under the name EchoDeck. It's based on VoxDeck 0.1.9 by Devin Prater.

### New

- Read Screen Text: reads the game screen aloud using on-device text recognition.
- Edit Container in the accessible library, and a speech test that explains what it's checking.
- Audiogame Manager installer games install silently, then launch the game.

### Fixed

- SAPI 5 games that render speech to memory now speak, including Manamon 2. The bridge also supports For Each over voices and a default audio output, and reads warm-up text as silence.
- Game speech reaches Backtalk: EchoDeck asks for Backtalk's speak permission.
- Android text-to-speech finds every installed speech engine.
- Installed Audiogame Manager games get the speech bridge.
- Each accessible library card is one screen reader item, with actions.
- The Wine debug channel picker works with a screen reader.
- The app is called EchoDeck in every language; most translations said GameNative.
- Wine's E: drive and media paths follow the app's real ID.

### Changed

- New name, EchoDeck, and new app ID, `app.echodeck`. It installs beside VoxDeck instead of over it.
- Releases are signed with EchoDeck's own private key, and each APK comes with a SHA-256 checksum.
- No telemetry, no RevenueCat billing, and no checks against GameNative's update server.
- BrailleSense support moved out of this app into EchoDeck Sense, a separate app for BrailleSense notetakers.
