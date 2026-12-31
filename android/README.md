# ds2p for Android

An app with the main functions of `ds2p`. It works offline and needs no
permissions. Files are interchangeable with the command-line version.

- **Convert**: WAV to DNG picture and back; DNG photo to WAV and back.
- **Hide**: put a file or text into a WAV, DNG, PNG or JPEG (saved as PNG), with an
  optional password. Shows the space in 1, 2 and 3-bit mode.
- **Reveal**: get it back.

Not included: FLAC output and FLAC as a cover, picture width. A photo can be restored from
FLAC files made by `ds2p sonify`. Photos must be DNG files with uncompressed or
lossless JPEG data; the command-line version reads more types.

## Building

Requires JDK 17 or newer, Gradle 8.13 or newer, and the Android SDK (platform 36). Or open this
folder in Android Studio. The app needs Android 9 or newer.

```sh
cd android
gradle :app:assembleDebug       # app/build/outputs/apk/debug/app-debug.apk
gradle :core:test               # tests of the engine
```

## Structure

- `core`: the engine in plain Kotlin. It can be built and tested without the Android
  SDK: `gradle -PcoreOnly :core:test`.
- `app`: the user interface (Jetpack Compose).

The engine is a port of the Python code. When changing a file format, change both and
run these from the repository root:

```sh
python android/make_fixtures.py             # test files written by Python, read by Kotlin
gradle -p android -PcoreOnly :core:test     # also writes files for the next step
python android/check_interop.py             # files written by Kotlin, read by Python
```
