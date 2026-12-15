# EchoDeck privacy policy

<sub>Last updated: 15 December 2026</sub>

EchoDeck is a free, open-source app for playing accessible games on Android. It's built on VoxDeck and GameNative. This page explains what leaves your phone and where it goes.

## No analytics

EchoDeck doesn't collect analytics, usage statistics or crash reports, and its maintainer runs no servers that receive anything from the app. Its official builds include no analytics or billing keys, so the PostHog analytics and RevenueCat billing code that came from GameNative never starts.

## What stays on your phone

- **Store sign-ins.** Your login details and sessions for Steam, Epic Games, GOG and Amazon are kept on your phone. Signing in talks directly to that store. Each store's own privacy policy covers what it does with your data.
- **Speech.** Game speech goes to your screen reader or Android text-to-speech on your phone. The speech bridges inside Wine only connect to EchoDeck on your own phone (localhost).
- **Read Screen Text.** Recognising text on the game screen happens on your phone. Screenshots of the game aren't sent anywhere.
- **Games, containers and settings** stay in EchoDeck's own storage.

## What EchoDeck downloads, and from where

When you browse catalogs or install games, mods and components, EchoDeck connects to the services that host them. Like any website, they see your IP address and EchoDeck's name, but EchoDeck sends them no account details.

- **Game catalogs and downloads**: Stormux (`git.stormux.org` and the IPFS gateways `ipfs.stormux.org` and `ipfs.io`), GitHub (for mods and Linux games), blindgaming.net and jeuxvideopouraveugles.fr, plus the sites each game comes from.
- **Windows components** such as Wine, Proton and graphics drivers: GameNative's download server, `downloads.gamenative.app`.
- **Game details** such as play time estimates may be looked up on HowLongToBeat by game name.

## GameNative's online services

Some features EchoDeck inherits from GameNative use GameNative's servers (`api.gamenative.app`). Examples are game compatibility ratings, recommended settings, community configurations, shader caches, recommendations, accounts and AI support. GameNative says its API serves only its own official builds, so these features aren't expected to work in EchoDeck. They may still send requests: for example, the compatibility check can send the names of games in your library with your phone's manufacturer and graphics chip. A future release will turn these requests off. Until then, GameNative's own privacy policy covers anything its servers receive.

## Game recommendations from GOG

GameNative's GOG recommendations are off until you accept a consent prompt. If you opt in, the identifiers of the games you play most (and your GOG account identifier, if you're signed in) are sent to GOG to make suggestions, and links to GOG's store go through an affiliate program. Turn it off at any time under **Settings, Interface, Show game recommendations**.

## Deleting your data

Clear EchoDeck's storage in Android's settings, or uninstall it, to remove everything it stored on your phone. Data held by a game store or other service is managed through that service.

## Questions

Open an issue at [github.com/shuteye4220/VoxDeck/issues](https://github.com/shuteye4220/VoxDeck/issues).
