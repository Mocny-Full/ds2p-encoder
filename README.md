# ds2p-encoder

**Direct sound to picture**: stores a WAV file as a DNG raw picture, and turns
it back into the identical WAV file, byte for byte.

## Usage

```sh
pip install .

ds2p encode song.wav            # writes song.dng
ds2p decode song.dng copy.wav   # copy.wav is identical to song.wav
ds2p sonify photo.dng           # turns any DNG photo into photo.wav
```

- `encode --width N` sets the picture width in pixels (default: about 3:2).
- `decode --no-verify` decodes a picture whose pixels were edited.
- `sonify --rate N` sets the sample rate in Hz (default: 48000).
- `-f` / `--force` overwrites an existing output file.

From Python: `ds2p.encode(wav_bytes)`, `ds2p.decode(dng_bytes)`
and `ds2p.sonify(photo_bytes, rate=48000)`.

## How it works

The picture is an uncompressed, 16-bit monochrome linear DNG. Samples are laid
out in time order, left to right and top to bottom:

- One 16-bit sample is one pixel. Silence is mid grey, positive peaks are
  white, negative peaks are black.
- Channels are stacked: left on top, right below it.
- Samples over 16 bits are split: the upper picture holds the most significant
  16 bits, further planes below hold the rest (they look like noise).
- The WAV header, tags and a SHA-256 checksum are kept in the
  `DNGPrivateData` tag.

Supported input: 8/16/24/32-bit PCM and 32/64-bit float WAV, any number of
channels. Compressed WAV (ADPCM, mu-law, ...) is rejected. The DNG is limited
to 4 GB and is about as large as the WAV (24-bit takes 4/3 and 8-bit twice
the space).

**Keep the original DNG.** Exporting to JPEG destroys the sound, and `ds2p`
cannot read a DNG that other software has re-compressed.

## Turning photos into sound

`ds2p sonify` reads the unprocessed sensor data of a DNG photo and plays every
pixel as one 16-bit mono sample, row by row as stored by the sensor (rotation
is ignored). Brightness is centred on silence and scaled to full volume. DNGs
that hold colour pixels instead of sensor data use the average of the colours.

A photo has many pixels: 24 megapixels last over 8 minutes at 48 kHz. A higher
`--rate` makes the sound shorter and higher, a lower one longer and deeper.

This is one way: the WAV cannot be turned back into the photo. For a DNG made
by `ds2p encode`, use `decode` to get the original sound.

## Tests

```sh
pip install -e '.[test]'
pytest
```
