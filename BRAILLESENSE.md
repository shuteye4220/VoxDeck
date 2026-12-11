# VoxDeck BrailleSense mode

This fork adds **BrailleSense mode**: play audio games and accessible PC games with a HIMS
BrailleSense's own Perkins keyboard. It was worked out on a BrailleSense 6 mini (H620B, Android 12,
firmware R04_20230912); the research is in
[shuteye4220/BS6Firmware](https://github.com/shuteye4220/BS6Firmware) (`probe/` and
`docs/service-interfaces.md`).

## Install

BrailleSense mode is part of this fork's main branch, so it's in every fork build. Download the
latest on the BrailleSense:

https://github.com/shuteye4220/VoxDeck/releases/download/fork-latest/voxdeck-fork-modern-arm64.apk

It installs **beside** the official VoxDeck as **VoxDeck Fork** (ID `app.voxdeck.fork`), and later
fork builds install over it as updates.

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
| **Space+1-3-5-6** (HIMS's close-app chord) | exits the game cleanly and closes VoxDeck |

The BrailleSense reports each chord only when you let go of it, so a key can't be held the usual
way: Space+7 is the way to hold one, for games where you hold a key to keep moving. Each ordinary
press is held for 55 ms, the same as VoxDeck's touch taps, so games that check the keyboard once a
frame still see it.

HIMS's close-app chord (Space+1-3-5-6) is never passed to the game, since it would arrive as
Alt+F4. Instead VoxDeck exits the game the same way as Exit Game in its menu, then closes.

## Screen reader focus

While BrailleSense mode drives a game, the screen reader is kept on the game: VoxDeck's top bar
(VoxDeck Menu, Type Text, Read Screen, Repeat Speech) is hidden from it, and the play pad holds on
to its focus. The screen reader's own reactions to chords, such as moving focus with the arrow
chords or the click HIMS sends for Enter, land on the play pad and do nothing; the real keys reach
the game through BrailleSense mode. F2 opens the VoxDeck menu instead of the top bar, and opening
any menu or VoxDeck dialog releases the lock until you're back in the game. Keep the VoxDeck
overlay on: the play pad is what holds focus.

## Known limits, to test

- Keys HIMS doesn't name (Space+3-6, Space+7/8 outside a hold, F2 outside the menu) don't reach the
  game.
- A real Bluetooth or USB keyboard still works as normal and gives true held keys.

## Building

`.github/workflows/fork-build.yml` builds the modern ARM64 APK on every push to `main` and
publishes it to the `fork-latest` pre-release. Locally:
`./gradlew -PidSuffix=.fork :app:assembleModernRelease`.
