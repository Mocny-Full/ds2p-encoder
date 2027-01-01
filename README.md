# ds2p-encoder

**Direct sound to picture**: stores a WAV file as a DNG raw picture, and turns
it back into the identical WAV file, byte for byte. FLAC, AIFF, MP3 and M4A work too.

## Usage

```sh
pip install .

ds2p encode song.wav            # writes song.dng
ds2p decode song.dng copy.wav   # copy.wav is identical to song.wav
ds2p sonify photo.dng           # turns any photo into photo.wav
ds2p decode photo.wav copy.dng  # copy.dng is identical to photo.dng
ds2p sonify photo.jpg           # JPEG and PNG work too; decode gives the same file back
ds2p sonify --direct photo.jpg  # the sound is the picture: decode rebuilds it from the sound
ds2p sonify photo.dng photo.flac  # same sound, smaller file; also decodable
```

- `encode --width N` sets the picture width in pixels, rounded up to a multiple
  of 16 (default: about 3:2).
- `decode --no-verify` decodes a file that was edited or damaged.
- `sonify --sound-only` leaves the original photo out of the sound.
- `sonify --direct` rebuilds the picture from the sound itself (JPEG and PNG, see below).
- `sonify --mono` makes one channel instead of stereo.
- `sonify --flac` writes FLAC (also implied by an output name ending in .flac).
- `sonify --rate N` sets the sample rate in Hz (default: 48000).
- `-f` / `--force` overwrites an existing output file.

From Python: `ds2p.encode(sound_bytes)`, `ds2p.decode(dng_bytes)` (always returns
WAV), `ds2p.restore_sound(dng_bytes)` (returns the file and its type)
`ds2p.sonify(photo_bytes, rate=48000)` and `ds2p.restore_photo(wav_bytes)`,
`ds2p.picture_to_sound(picture_bytes)` and `ds2p.sound_to_picture(wav_bytes)` (`--direct`).

## Sound formats

| Input | What `decode` returns |
|---|---|
| WAV: 8/16/24/32-bit PCM, 32/64-bit float | the identical file |
| AIFF and AIFF-C: the same types | the identical file |
| FLAC: 8, 16 and 24-bit | FLAC with the same sound and tags; it may be compressed differently |
| MP3, M4A (AAC, ALAC) | WAV: the sound is unpacked first and the original file and its tags are not kept |

Unpacked MP3 and M4A files are much larger. To keep the original file, hide it in a
picture instead (see below). Give `decode` an output name ending in `.wav` to get
WAV in any case.

## How it works

The picture is a 16-bit monochrome linear DNG. Samples are laid
out in time order, left to right and top to bottom:

- One 16-bit sample is one pixel. Silence is mid grey, positive peaks are
  white, negative peaks are black.
- Channels are stacked: left on top, right below it.
- Samples over 16 bits are split: the upper picture holds the most significant
  16 bits, further planes below hold the rest (noise, or nearly black for the
  lowest 8 bits of 24-bit sound).
- The WAV header, tags and a SHA-256 checksum are kept in the
  `DNGPrivateData` tag.

Any number of channels is supported. Compressed WAV (ADPCM, mu-law, ...) is rejected. The DNG is limited
to 4 GB.

Pictures are compressed with lossless JPEG, the standard for DNG, which raw
converters can open. How much it saves depends on the sound: quiet and smooth
sounds shrink most. If compression does not help (e.g. white noise), the pixels
are stored as they are.

**Keep the original DNG.** Exporting to JPEG destroys the sound, and `ds2p`
cannot read a DNG that other software has converted.

## Turning photos into sound

`ds2p sonify` reads the unprocessed sensor data of a DNG photo and plays every
pixel as one 16-bit sample, row by row as stored by the sensor (rotation is
ignored). The sound is stereo: the left half of the photo plays on the left, the
right half on the right. With `--mono`, whole rows play in a single channel, which
takes twice as long. Brightness is centred on silence and scaled to full volume. DNGs
that hold colour pixels instead of sensor data use the average of the colours.

A photo has many pixels: 24 megapixels last over 4 minutes at 48 kHz. A higher
`--rate` makes the sound shorter and higher, a lower one longer and deeper.

JPEG and PNG have no sensor data, so their finished picture is used: the average of
red, green and blue, turned upright. Transparency is ignored.

`ds2p decode photo.wav` gives the original photo file back, byte for byte. The
photo is not rebuilt from the sound: the file travels inside the WAV, in an extra
chunk that audio players skip. This means that:

- The WAV is larger, by the size of the DNG (which is packed if that helps).
- FLAC output is smaller, with exactly the same sound. It carries the photo too.
- Anyone you give the WAV to can extract the photo, including its metadata such
  as the GPS position. Use `sonify --sound-only` to leave the photo out.
- Editing the WAV or converting it (even to FLAC) usually removes the photo.
- Changes to the sound, such as hidden data, are not in the photo you get back.

### The sound is the picture: `--direct`

`ds2p sonify --direct photo.jpg` puts red, green, blue and transparency of every pixel
into the sound, one after another, as one 8-bit sample each. No copy of the photo is
stored: `ds2p decode photo.wav` rebuilds the picture from the sound. So what happens to
the sound happens to the picture. Add an echo in a sound editor and look at it, or hide
something in the sound and reveal it from the picture (and the other way round).

- An unchanged sound gives exactly the same pixels, but as a PNG: the original file and
  its date and place are not in the sound. 16-bit PNGs are reduced to 8 bits per colour.
- It works for JPEG and PNG, not for DNG.
- The size of the picture is a comment in the sound. A sound editor has to keep it, and
  the number of channels. Sounds that got shorter leave the rest of the picture grey.
- Save as WAV or FLAC with the same sample rate. MP3 is not possible.
- Hidden data survives only if the sound is not edited and stays an 8-bit file.
- It lasts three times as long as the sound without `--direct`.


## Hiding files (steganography)

Any file or text can be hidden inside a sound or picture that still looks or
sounds the same: sound in sound, picture in picture, sound in picture, and so on.

```sh
ds2p space cover.dng                     # how much fits in 1, 2 and 3-bit mode
ds2p space cover.dng secret.wav          # ... and whether this file fits
ds2p hide cover.dng secret.wav           # writes cover-hidden.dng
ds2p hide song.wav --text "hello"        # writes song-hidden.wav
ds2p reveal cover-hidden.dng             # writes secret.wav
ds2p reveal song-hidden.wav              # prints the text

# several secrets in one file, each on its own bits
ds2p hide cover.png --layer 1 a.txt --layer 2,3 song.wav
ds2p reveal cover-hidden.png             # everything
ds2p reveal cover-hidden.png --layer 2,3 # only the song
```

| Cover | Output |
|---|---|
| WAV, FLAC, AIFF | same type |
| MP3, M4A | WAV |
| DNG made by `ds2p encode` | same type, and it still decodes to a (changed) WAV |
| camera DNG: 16-bit uncompressed or lossless JPEG | same type |
| PNG, JPEG, other pictures | PNG with 8 bits per colour, without EXIF data |

- `--bits 1`, `2` or `3` sets how many of the lowest bits of each sample are
  replaced. More bits give more space but are easier to notice, above all in
  8-bit pictures and quiet 16-bit sounds. By default the fewest that fit are used.
- `--layer BITS FILE` and `--layer-text BITS TEXT` hide up to three secrets at once on the
  first, second and third lowest bit, or any combination such as `1,3`. Every single bit
  offers as much space as `--bits 1`.
- A file that holds something already can take more on its free bits: run `hide` again.
  Bits in use are never overwritten. To give every secret its own password, hide them one
  after another. `ds2p space` lists what is hidden on which bits.
- Bit 3 alone changes samples by 4 and is easier to notice than bits 1 and 2 together.
- Secrets that do not start at bit 1 without gaps need this version or a newer one.
- Secrets are compressed first if that helps, and come back byte for byte.
- **Any later change destroys the secret**: saving as JPEG or MP3, resizing,
  editing, or sending through apps that re-compress pictures.
- **Without a password, hidden is not encrypted**: anyone with `ds2p` can reveal it.
- `hide --password` asks for a password and encrypts the secret and its name
  (AES-256-GCM, key derived with scrypt). `reveal` asks for it when needed. For
  scripts, `--password-file FILE` reads it from the first line of a file.
- **A forgotten password cannot be recovered.** A password protects the content,
  not the fact that something is hidden: `ds2p` and analysis can still detect it.
- `reveal` finds what `hide` put in the samples. The photo that `sonify` stores in
  its sounds is separate; `decode` returns it as before.

From Python: `ds2p.space(cover)`, `ds2p.hide(cover, secret, name, bits, password)`
and `ds2p.reveal(file, password)`; for several secrets `ds2p.hide_all(cover, items)`,
`ds2p.find(file)` and `ds2p.reveal(file, password, bits=(2, 3))`.

## Live: files as sound

`ds2p` and the Android app can send any file through a loudspeaker to a microphone. It arrives
bit for bit or not at all.

```sh
pip install '.[live]'          # on Linux also PortAudio, e.g. apt install libportaudio2

ds2p listen                    # on the receiver first; saves the file under its own name
ds2p send photo.jpg            # on the other one; press Ctrl+C when it has arrived
```

- It works between computers and phones in both directions (**Live** tab of the app).
- Fast mode sends about 24 kB per minute, `send --robust` about 13 kB, for noise and echo.
- After the file, recovery data follows until you stop. It replaces anything that got lost.
- `--device` chooses the loudspeaker or microphone; `python -m sounddevice` lists them. Turn off
  noise suppression for the microphone, as it is made for voices.
- `send --save sound.wav` writes the sound to a file, `listen --recording sound.wav` reads one.
  Both work without PortAudio.
- The sound is not encrypted. Use `hide --password` first and send the result if that matters.

How it works is described in [android/README.md](android/README.md#files-as-sound). From Python:
`ds2p.AirSender(data, name)` yields sound, `ds2p.AirReceiver().add(samples)` returns files.

## Tests

```sh
pip install -e '.[test]'
pytest
```
