# WishBoard

This is an Android keyboard app, a fork of [FlorisBoard](https://github.com/florisboard/florisboard), but with much better glide-typing (or swipe typing or "wischen" in German) support for German.

I couldn't find a good open-source glide-typing keyboard for Android, so I told Claude to create one for me. I provided several hundred human "swipes" and we also used the [Futo Dataset](https://swipe.futo.tech/). (BTW: Futo is also a great keyboard, but the German swiping is abysmal).
Then we simulated a few million synthetic swipes of the 200 000 most common German words and trained a small language model to predict the correct word from the context. We also added support for compound words, which is very important in German. Many other keyboard apps lack that.
The result is a really good! 

The app has no internet permission, so it can not exfiltrate your data. If you want to contribute, you can opt-in to data collection and save it as a file and send it to me ... but a keyboard can collect very private data and I would actually advise against it. I mostly included this feature for myself.

I might add other languages in the future.

This repository contains the data creation and model training code. The [other repository](https://github.com/tomthe/wishboard) contains the actual app.

Disclaimer: The code written on top of FlorisBoard is mostly AI-written!


# AI-readme

From here on, the readme is AI-written:

A German-first swipe keyboard for Android: a fork of [FlorisBoard](https://github.com/florisboard/florisboard)
(v0.6.0-alpha02) with FlorisBoard's swipe recognition replaced by neural models.

- **Swipe decoder:** a trace encoder (ONNX), a beam search over a German word list (with compound words), and a
  small language model that ranks the words by the text before them. Umlauts and ß are restored from the plain
  QWERTZ trace.
- **Suggestion bar:** alternatives after a swipe, completions while tapping (German), and words you tap are added
  to your dictionary.
- **Data collection:** the Swipe Collector (prompted sentences) and an opt-in usage log of normal typing, both
  written to files that leave the phone only when shared by hand. The app has no internet permission.

FlorisBoard's own README is kept as [README.florisboard.md](README.florisboard.md).

## Editions

The app is built in editions (Gradle product flavors, dimension `edition`). Each edition is a separate app with
its own id and name; they share all code except what is in `app/src/<edition>/`.

| Edition | App id (debug builds: `+ .debug`) | App name | Model |
|---|---|---|---|
| `german` | `de.tomthe.wishboard.german` | WishBoard-German | German model inside the APK (`app/src/german/assets/`), no internet permission |

All install next to FlorisBoard. A later international edition is planned to download language models instead.

## Repositories

| Repository | Contents |
|---|---|
| `wishboard` (this one) | the Android app. Branch `wishboard` = upstream tag v0.6.0-alpha02 plus our commits |
| `wishboard-research` | the Python pipeline: data preparation, simulators, training, evaluation, export of the model files, build scripts |

The model files (`app/src/german/assets/swipe_neural/`) and the test reference (`app/src/test/resources/swipe_neural/golden.json`)
are not in git. They are attached to releases of `wishboard-research`; [model.properties](model.properties) pins the
bundle this version uses (URL and SHA-256), and `./fetch-model.sh` downloads, checks and installs it. Without
them the app falls back to FlorisBoard's own glide typing, and the decoder unit tests are skipped.

## Building

Standard FlorisBoard build (JDK 17, Android SDK, NDK r26b, CMake 4.0.2, Rust 1.83 for the native library):
`./fetch-model.sh`, then `./gradlew assembleGermanDebug` (APK in `app/build/outputs/apk/german/debug/`), or
`assembleGermanRelease` for a release APK: unsigned, unless the Gradle property `wishboardSigningFile` (e.g. in
`~/.gradle/gradle.properties`) or the environment variable `WISHBOARD_SIGNING_FILE` names a properties file with
`storeFile`, `storePassword`, `keyAlias` and `keyPassword`; then it is signed with that key. Unit tests: `./gradlew testGermanDebugUnitTest`.
`wishboard-research/tools/build_apk.sh` wraps this with the toolchain paths of one machine (configured in
`tools/local.env`).

## Where our changes are

New code: `app/src/main/kotlin/dev/patrickgold/florisboard/ime/swipeneural/` (decoder, ONNX Runtime, user words,
completions), `ime/swipecollect/` (Swipe Collector, usage log), `app/settings/MoreScreen.kt`,
`res/values*/strings_swipe.xml`, tests in `app/src/test/kotlin/.../ime/swipeneural/`. Changes to FlorisBoard's
own files are small and marked with `[swipe-neural]` or `[swipe-collect]` comments. The Kotlin package names were
kept (`dev.patrickgold.florisboard`) to keep merges from upstream simple.

## Privacy

See [PRIVACY.md](PRIVACY.md): no internet permission; the optional usage log stays on the phone unless you share it.

## Licence

Apache License 2.0, like FlorisBoard (see [LICENSE](LICENSE) and [NOTICE](NOTICE)). The model files have their
own licence, given with each release.
