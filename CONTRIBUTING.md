# Contributing to EchoDeck

Thanks for helping. Bug reports, testing on different phones and screen readers, and pull requests are all welcome.

## Reporting a bug

Use the [bug report form](https://github.com/shuteye4220/VoxDeck/issues/new?template=bug_report.yml). The most useful reports say:

- which phone and Android version you have
- which screen reader you use (Backtalk, SandFly, TalkBack, Jieshuo or another), and its version
- which game, and where it came from (Audiogame Manager, Accessibility Mods, JVPA, Linux Games, Steam or another store)
- what you did, what you expected, and what happened instead

## Making a change

1. Fork the repository and make a branch.
2. Build and run the accessibility tests as described under **Building from source** in the [README](README.md).
3. Open a pull request saying what changed and how you tested it, including which screen reader you used.

Every pull request is built and tested automatically.

### Keeping upstream merges easy

EchoDeck still merges fixes from VoxDeck and GameNative. To keep that simple:

- Leave the `app.gamenative` package and existing `VoxDeck…` class names as they are.
- Put new accessibility code under `app/src/main/java/app/gamenative/accessibility/`.
- Keep BrailleSense-specific code out of `main`. It lives on the `VoxDeckSense` branch, which builds EchoDeck Sense.

## Licence

By contributing, you agree that your contribution is licensed under the GNU General Public License v3.0, like the rest of EchoDeck.
