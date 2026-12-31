# ds2p-encoder

**Direct sound to picture**: stores a WAV file as a DNG raw picture, and turns
it back into the identical WAV file, byte for byte.

## Usage

```sh
pip install .

ds2p encode song.wav            # writes song.dng
ds2p decode song.dng copy.wav   # copy.wav is identical to song.wav
ds2p sonify photo.dng           # turns any DNG photo into photo.wav
ds2p decode photo.wav copy.dng  # copy.dng is identical to photo.dng
ds2p sonify photo.dng photo.flac  # same sound, smaller file; also decodable
```

- `encode --width N` sets the picture width in pixels, rounded up to a multiple
  of 16 (default: about 3:2).
- `decode --no-verify` decodes a file that was edited or damaged.
- `sonify --sound-only` leaves the original photo out of the sound.
- `sonify --mono` makes one channel instead of stereo.
- `sonify --flac` writes FLAC (also implied by an output name ending in .flac).
- `sonify --rate N` sets the sample rate in Hz (default: 48000).
- `-f` / `--force` overwrites an existing output file.

From Python: `ds2p.encode(wav_bytes)`, `ds2p.decode(dng_bytes)`
`ds2p.sonify(photo_bytes, rate=48000)` and `ds2p.restore_photo(wav_bytes)`.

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

Supported input: 8/16/24/32-bit PCM and 32/64-bit float WAV, any number of
channels. Compressed WAV (ADPCM, mu-law, ...) is rejected. The DNG is limited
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

`ds2p decode photo.wav` gives the original photo file back, byte for byte. The
photo is not rebuilt from the sound: the DNG travels inside the WAV, in an extra
chunk that audio players skip. This means that:

- The WAV is larger, by the size of the DNG (which is packed if that helps).
- FLAC output is smaller, with exactly the same sound. It carries the photo too.
- Anyone you give the WAV to can extract the photo, including its metadata such
  as the GPS position. Use `sonify --sound-only` to leave the photo out.
- Editing the WAV or converting it (even to FLAC) usually removes the photo.

## Tests

```sh
pip install -e '.[test]'
pytest
```
