# VoxDeck BrailleSense mode

This fork adds **BrailleSense mode**: play audio games and accessible PC games with a HIMS
BrailleSense's own Perkins keyboard. It was worked out on a BrailleSense 6 mini (H620B, Android 12,
firmware R04_20230912); the research is in
[shuteye4220/BS6Firmware](https://github.com/shuteye4220/BS6Firmware) (`probe/` and
`docs/service-interfaces.md`).

## Install

Download the latest build on the BrailleSense:

https://github.com/shuteye4220/VoxDeck/releases/download/braillesense-latest/voxdeck-braillesense-modern-arm64.apk

It installs **beside** the official VoxDeck (its ID is `app.voxdeck.braillesense`), so both appear
as VoxDeck in the app list; this one's version ends in `-braillesense`.

## How it works

On a BrailleSense, chords never reach apps as held keys, and many of them (the arrows, Tab,
Escape, Enter) are kept by HIMS's screen reader or turned into system Back. HIMS's braille input
service (`han_brailleinput`) lets an ordinary app register a key callback, which reports every
chord with the Android key HIMS maps it to and its modifiers. While a game has the keyboard,
VoxDeck registers that callback and types those keys into the game, and ignores the duplicate
Android key events from the same presses. Menus get every key as usual. The callback answers "not
handled", so the BrailleSense carries on as normal, and it's removed whenever the game isn't on
screen.

It's on automatically on a BrailleSense. Turn it off or on with **BrailleSense Keyboard** in the
VoxDeck Game Menu (shown only on a BrailleSense). The keys are also in **Controls & Gestures
Help**.

## Keys in a game

| Press | Game gets |
|---|---|
| Space+1 / 4 / 3 / 6, or the keys either side of the space bar | Up / Down / Left / Right Arrow |
| Dot 8 / Dot 7 | Enter / Backspace |
| Space+1-5 (e), or F4 | Escape |
| Space+4-5, or F3 | Tab |
| Space+1-2 | Shift+Tab |
| Space+1-3 / Space+4-6 | Home / End |
| Space+1-2-3 / Space+4-5-6 | Ctrl+Home / Ctrl+End |
| Letters, numbers, Space | themselves |
| **Space+7, then a key** | holds that key down until your next press |
| **Space+8** | lets go of a held key |
| **F2** | opens the VoxDeck Game Menu |

The BrailleSense reports each chord only when you let go of it, so a key can't be held the usual
way: Space+7 is the way to hold one, for games where you hold a key to keep moving. Each ordinary
press is held for 55 ms, the same as VoxDeck's touch taps, so games that check the keyboard once a
frame still see it.

HIMS's close-app chord (Space+1-3-5-6) is never passed to the game, since it would arrive as
Alt+F4; the BrailleSense may still close VoxDeck itself.

## Known limits, to test

- HIMS's screen reader still acts on some chords while you play: dot 8 also "clicks" whatever has
  screen reader focus, and the arrow chords move its focus. If that disturbs a game (for example
  by pressing a VoxDeck button), hiding the VoxDeck overlay from the game menu may help.
- Keys HIMS doesn't name (Space+3-6, Space+7/8 outside a hold, F2 outside the menu) don't reach the
  game.
- A real Bluetooth or USB keyboard still works as normal and gives true held keys.

## Building

`.github/workflows/braillesense-build.yml` builds the modern ARM64 APK on every push to
`braillesense-mode`, without signing secrets, and publishes it to the `braillesense-latest`
pre-release. Locally: `./gradlew -PidSuffix=.braillesense :app:assembleModernRelease`.
