# ds2p for Android

An app with the main functions of `ds2p`. It works offline and needs no
permissions, apart from the microphone for receiving files as sound. Files are interchangeable with the command-line version.

- **Convert**: sound to DNG picture and back; photo (DNG, JPEG, PNG) to WAV or FLAC and back. For JPEG and
  PNG, the sound can be the picture itself, like `ds2p sonify --direct`.
- **Hide**: put a file or text into a WAV, FLAC, AIFF, DNG, PNG, JPEG (saved as PNG),
  MP3 or M4A (saved as WAV), with an optional password. Hides up to three secrets at once, each on the lowest bits you choose (1, 2, 3 or a combination).
- **Reveal**: get it back.
- **Live**: record sound as a DNG picture that turns back into exactly the same sound (the last ten minutes at
  most, or five on phones with little memory), and see it while recording (under "Record or receive"). Or send any file to another phone through loudspeaker and microphone. It arrives bit for bit or not at all.

Results can be played or looked at before saving. Files can come from the share button of
other apps, and results can be shared with them. Results that must not change are shared as
unknown data, so that other apps do not compress them. Shared copies stay in the cache of
the app; when it starts, it deletes those older than an hour.

Sounds can be WAV, FLAC, AIFF, MP3 or M4A. MP3 and M4A are read by the decoders of
the phone, so ALAC in M4A usually does not work. Its FLAC files are slightly larger
than those of the command-line version for some sounds.

## Files as sound

This is a digital modem, not SSTV, so it does not work with SSTV apps such as Robot36, but nothing gets lost:

- 112 tones between 1 and 6 kHz carry the data in the changes of their phase (OFDM). Each packet starts with
  a chirp and holds 264 bytes of the file.
- A convolutional code with soft Viterbi decoding repairs wrong bits. A checksum tells if that worked.
- Reed-Solomon recovery packets follow after the file, without end. Any of them replaces any lost packet of its
  group (up to 128 packets), so the receiver only needs enough packets, no matter which ones.
- In the end the receiver compares the SHA-256 of the file.

Fast mode sends about 24 kB per minute, robust mode about 13 kB. The sound is not encrypted: anyone in the room
can record it. Hide the file with a password first if that matters. The command line can do the same
with `ds2p send` and `ds2p listen`.
In the simulations of `AirTest`, packets survive echo, hum, noise as strong as the sound (robust mode) and clocks
that differ by 0.02 %.

While it listens, the app draws the sound as it is, one sample per pixel, whether there is a file in it or not.
If the sound repeats line by line, as a mono sound from **Convert** does, the lines get that length and the picture
appears. This view is only for looking at; the recording that **Stop** offers is exact. Pictures in it are not: loudspeaker, room and microphone change it, and stereo sounds mix both halves.
Once a picture starts to arrive as a file, the part that has arrived is shown instead.

## Limits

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
- `app`: the user interface (Jetpack Compose): screens in `MainActivity.kt`, their building blocks in `Parts.kt`, colours and type in `Theme.kt`.

The engine is a port of the Python code. When changing a file format, change both and
run these from the repository root:

```sh
python android/make_fixtures.py             # test files written by Python, read by Kotlin
gradle -p android -PcoreOnly :core:test     # also writes files for the next step
python android/check_interop.py             # files written by Kotlin, read by Python
```
