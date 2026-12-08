# VoxDeck Sense

VoxDeck for HIMS BrailleSense notetakers, speaking for itself. It's played entirely from the
BrailleSense keyboard, and HIMS's screen reader takes no part in it.

## Install

Download the latest build:

https://github.com/shuteye4220/VoxDeck/releases/download/sense-latest/voxdeck-sense.apk

It installs **beside** VoxDeck and VoxDeck Fork as **VoxDeck Sense** (ID `com.extra.han.vd`), with its
own games and settings. Later builds install over it as updates.

## Why it's a separate app

HIMS's screen reader normally uses many keys itself: the arrows move its focus, and Enter clicks
whatever it's on, even in the middle of a game. But it leaves the keyboard alone in any app whose ID
starts `com.extra.han.`. [BS6 Probe](https://github.com/shuteye4220/BS6Firmware) confirmed it on a
BrailleSense 6 mini: all ten keys tested got through, against one in an app with an ordinary name.

It leaves the app's menus silent too, so VoxDeck Sense has a screen reader of its own.

## Keys in the menus

| Press | Does |
|---|---|
| Space+1 / Space+4, or the keys beside the space bar | Previous / next item |
| Dot 8 (Enter) or Space | Press the item |
| **Space+3 / Space+6** | Choose one of the item's **actions**, like Uninstall, then press Enter to do it. Changes a slider; moves by character in an edit box |
| **F2 or Space+m** | **Menu** of everything you can do with the item, and speech speed |
| Space+e, F4 or Backspace | Back, or close |
| F3 or Space+4-5 / Space+1-2 | Next / previous button, edit box or other control |
| Space+2 / Space+5 | Previous / next heading; by word in an edit box |
| Space+1-2-3 / Space+4-5-6 | First / last item |
| Space+1-2-6 / Space+3-4-5 | Back / forward eight items |
| A letter | Next item starting with it; types it in an edit box |
| Space+r / Space+g / Space+w | Repeat / read on from here / where am I |
| Dots 7-8 | Stop speech |
| Space+h | Help |

In an edit box, type **computer braille**, with dot 7 for capitals. Space+d deletes the character at
the cursor, and Space+1-3 / Space+4-6 go to the start / end.

**F1 and Space+1-3-5-6 (z)** always stay with the BrailleSense. Space+z closes VoxDeck Sense.

## Keys in a game

As in [BrailleSense mode](BRAILLESENSE.md): F2 opens the VoxDeck Game Menu, and Space+7 then a key
holds that key until your next press. **Double-Press Arrows to Hold**, in that menu, also holds an
arrow when you press it twice quickly. It's off to begin with, because moving quickly through a
game's own menus would set it off.

## Web pages

Sign-in pages (GOG, Epic, Amazon) are read too. For a browser game, choose **Play: send keys to the
page** from the F2 menu. Part of a page that comes from another site, like some "I'm not a robot"
checks, can't be read.

## Known limits

- Nothing is shown on the braille display.
- Typing is computer braille only, whatever the BrailleSense is set to.
- Keys can't truly be held: the BrailleSense reports a chord only once you let go of it.
- Android's own screens, like the folder picker, are read by HIMS's screen reader as usual.

## How it works

Everything is in `app/src/main/java/app/gamenative/accessibility/sense`:

- `SenseKeyHub` takes the keyboard through HIMS's input service, only while VoxDeck Sense is in front.
  If VoxDeck gets stuck, the keys go back to the BrailleSense within three seconds.
- `SenseScreen` reads whatever window is in front through Compose's semantics, the same labels,
  states and actions TalkBack gets, so new VoxDeck screens need nothing special.
- `SenseReader` moves through it and speaks. `SenseWeb` reads web pages.

`voxdeck.sense=true` in `gradle.properties` is what makes this branch build VoxDeck Sense;
`BuildConfig.SENSE` is what the code checks. Without it, nothing about VoxDeck changes, so the branch
can keep merging from `main`.
