# ds2p for Android

An app with the main functions of `ds2p`. It works offline and needs no
permissions. Files are interchangeable with the command-line version.

- **Convert**: sound to DNG picture and back; photo (DNG, JPEG, PNG) to WAV or FLAC and back. For JPEG and
  PNG, the sound can be the picture itself, like `ds2p sonify --direct`.
- **Hide**: put a file or text into a WAV, FLAC, AIFF, DNG, PNG, JPEG (saved as PNG),
  MP3 or M4A (saved as WAV), with an optional password. Hides up to three secrets at once, each on the lowest bits you choose (1, 2, 3 or a combination).
- **Reveal**: get it back.

Results can be played or looked at before saving. Files can come from the share button of
other apps, and results can be shared with them. Results that must not change are shared as
unknown data, so that other apps do not compress them. Shared copies stay in the cache of
the app; when it starts, it deletes those older than an hour.

Sounds can be WAV, FLAC, AIFF, MP3 or M4A. MP3 and M4A are read by the decoders of
the phone, so ALAC in M4A usually does not work. Its FLAC files are slightly larger
than those of the command-line version for some sounds.

Not included: picture width. DNG photos must have uncompressed or lossless JPEG data; the command-line version reads more types.

## Building

Requires JDK 17 or newer, Gradle 8.13 or newer, and the Android SDK (platform 36). Or open this
folder in Android Studio. The app needs Android 9 or newer.

```sh
cd android
gradle :app:assembleDebug       # app/build/outputs/apk/debug/app-debug.apk
gradle :core:test               # tests of the engine
gradle :app:testDebugUnitTest   # tests of the screens, without a device
gradle :app:connectedDebugAndroidTest   # tests on a connected phone or emulator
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
