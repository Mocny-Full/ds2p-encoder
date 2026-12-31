package ds2p.core

import java.io.File
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {
    private val sounds = listOf("pcm8", "pcm16", "pcm24", "pcm32", "float32", "float64")
    private val photos = listOf("photo_plain", "photo_jpeg", "photo_odd", "photo_colour")
    private val steg = Steganography()

    private fun resource(name: String) = javaClass.getResourceAsStream("/$name")!!.readBytes()

    /** Files for check_interop.py. */
    private fun save(name: String, data: ByteArray) = File("build/interop").run {
        mkdirs()
        resolve(name).writeBytes(data)
    }

    private fun noise(size: Int, seed: Int = 1) = Random(seed).nextBytes(size)

    @Test
    fun readsPicturesFromPython() {
        for (name in sounds + listOf("v1_8bit", "v1_24bit")) {
            assertArrayEquals(name, resource("$name.wav"), SoundPicture.decode(resource("$name.dng")))
        }
    }

    @Test
    fun soundsSurviveRoundtrip() {
        for (name in sounds) {
            val wav = resource("$name.wav")
            val dng = SoundPicture.encode(wav)
            save("encode-$name.dng", dng)
            assertArrayEquals(name, wav, SoundPicture.decode(dng))
            assertArrayEquals(name, wav, SoundPicture.decode(SoundPicture.encode(wav, 1001, preview = false)))
        }
    }

    @Test
    fun awkwardLengthsSurviveRoundtrip() {
        for (frames in listOf(0, 1, 63, 4096, 70_001, 300_000)) for (channels in listOf(1, 2, 3)) {
            val samples = ByteArray(frames * channels * 2) { ((it / 7) % 50).toByte() }
            val wav = Wav.build16(samples, channels, 44100, null)
            assertArrayEquals("$frames x $channels", wav, SoundPicture.decode(SoundPicture.encode(wav)))
        }
    }

    @Test
    fun changedPictureIsReported() {
        val dng = SoundPicture.encode(resource("pcm32.wav")) // noise: not compressed
        dng[dng.size - 9000] = (dng[dng.size - 9000] + 1).toByte()
        assertThrows(ChecksumException::class.java) { SoundPicture.decode(dng) }
        SoundPicture.decode(dng, verify = false)
        assertThrows(NoSoundException::class.java) { SoundPicture.decode(resource("photo_jpeg.dng")) }
    }

    @Test
    fun damagedFilesNeverCrash() {
        val random = Random(3)
        for (name in listOf("pcm16.dng", "photo_jpeg.dng", "photo_plain.dng", "hidden2.png", "pcm16.wav", "photo_plain.full.flac", "aiff_16.aiff", "flac_PCM_16_2.flac")) {
            val file = resource(name)
            repeat(300) {
                val bad = if (it % 3 == 0) file.copyOf(random.nextInt(file.size)) else file.copyOf()
                // Mostly hit the structure at the start, where damage is most harmful.
                if (bad.isNotEmpty()) repeat(3) {
                    bad[random.nextInt(minOf(bad.size, if (random.nextBoolean()) 1500 else bad.size))] = random.nextInt().toByte()
                }
                FileKind.of(bad)
                for (action in listOf<() -> Any>(
                    { SoundPicture.decode(bad) }, { SoundPicture.encode(bad) }, { PhotoSound.sonify(bad) },
                    { PhotoSound.restore(bad) }, { Sounds.restore(Sounds.toWav(bad, null)) }, { steg.reveal(bad) }, { steg.hide(bad, byteArrayOf(1)) },
                )) {
                    try {
                        action()
                    } catch (_: Ds2pException) {
                    }
                }
            }
        }
    }

    @Test
    fun photosSoundLikeInPython() {
        for (name in photos) for (mono in listOf(false, true)) {
            val expected = resource("$name.${if (mono) "mono" else "stereo"}.wav")
            val actual = PhotoSound.sonify(resource("$name.dng"), if (mono) 22050 else 48000, keepPhoto = false, mono = mono)
            assertSameSound(name, expected, actual)
        }
    }

    private fun assertSameSound(name: String, expected: ByteArray, actual: ByteArray) {
        assertArrayEquals(name, expected.copyOf(44), actual.copyOf(44))
        assertEquals(name, expected.size, actual.size)
        for (i in 44 until expected.size step 2) {
            val difference = expected.u16(i).toShort() - actual.u16(i).toShort()
            assertTrue("$name $i $difference", abs(difference) <= 1) // rounding
        }
    }

    @Test
    fun photosAreRestored() {
        for (name in photos) {
            val photo = resource("$name.dng")
            val wav = PhotoSound.sonify(photo)
            save("sonify-$name.wav", wav)
            assertArrayEquals(name, photo, PhotoSound.restore(wav))
        }
        assertArrayEquals(resource("photo_jpeg.dng"), PhotoSound.restore(resource("photo_jpeg.full.wav")))
        assertArrayEquals(resource("photo_plain.dng"), PhotoSound.restore(resource("photo_plain.full.flac")))
        assertThrows(Ds2pException::class.java) { PhotoSound.restore(resource("pcm16.wav")) }
    }

    @Test
    fun revealsSecretsFromPython() {
        val text = steg.reveal(resource("hidden1.png"))
        assertEquals("text ó", String(text.data))
        assertEquals("", text.name)
        for (name in listOf("hidden2.png", "hidden3.dng", "hidden_password.wav")) {
            val secret = steg.reveal(resource(name), "za\u017c\u00f3\u0142\u0107")
            assertArrayEquals(name, resource("secret.wav"), secret.data)
            assertEquals("secret.wav", secret.name)
        }
        val decomposed = java.text.Normalizer.normalize("za\u017c\u00f3\u0142\u0107", java.text.Normalizer.Form.NFD)
        steg.reveal(resource("hidden_password.wav"), decomposed)
        for (wrong in listOf(null, "x")) {
            assertThrows(PasswordException::class.java) { steg.reveal(resource("hidden_password.wav"), wrong) }
        }
    }

    @Test
    fun hidesInEveryCover() {
        val secret = resource("secret.wav")
        val covers = photos.map { "$it.dng" } + listOf("hidden1.png", "hidden2.png", "hidden_password.wav", "pcm16.dng", "pcm32.wav")
        for (name in covers) {
            val cover = emptied(resource(name))
            val fits = steg.space(cover)[3]!! >= steg.neededSpace(secret, "secret.wav", encrypted = false)
            if (fits) {
                val hidden = steg.hide(cover, secret, "secret.wav")
                save("hide-$name", hidden.data)
                assertArrayEquals(name, secret, steg.reveal(hidden.data).data)
            }
            for (bits in 1..3) { // fill the cover to the last byte
                val room = steg.space(cover)[bits]!!
                val filler = noise(room - 3)
                val full = steg.hide(cover, filler, "x", bits)
                assertEquals(room, full.used)
                assertArrayEquals(name, filler, steg.reveal(full.data).data)
                assertThrows(Ds2pException::class.java) { steg.hide(cover, filler + 1, "x", bits) }
            }
        }
        // These two must be big enough for the check with Python.
        for (bits in 1..3) {
            save("hide-tone$bits.wav", steg.hide(Wav.build16(noise(80_000), 2, 44100, null), secret, "secret.wav", bits, "zażółć").data)
        }
    }

    /** Hidden data is never overwritten, so files that hold some must be cleared to hide in all bits. */
    private fun emptied(file: ByteArray): ByteArray {
        val opened = Cover.open(file, null, null)
        for (i in opened.low.indices) opened.low[i] = (opened.low[i].toInt() and 0xF8).toByte()
        return opened.build(opened.low)
    }

    @Test
    fun severalSecretsOnTheirOwnBits() {
        val python = resource("hidden_layers.png")
        assertEquals(listOf(setOf(1, 3), setOf(2)), steg.find(python).map { it.bits })
        assertEquals("first", String(steg.reveal(python, on = setOf(2)).data))
        assertArrayEquals(resource("secret.wav"), steg.reveal(python, on = setOf(1, 3)).data)

        val covers = listOf(Wav.build16(noise(80_000), 2, 44100, null), resource("hidden_flac.flac"), resource("hidden1.png"), resource("hidden3.dng"))
        val splits = listOf(
            listOf(setOf(3), setOf(1), setOf(2)), listOf(setOf(1, 2), setOf(3)), listOf(setOf(1, 3), setOf(2)),
            listOf(setOf(2, 3), setOf(1)), listOf(setOf(1, 2, 3)), listOf(setOf(1), setOf(3)),
        )
        for ((c, held) in covers.withIndex()) {
            val cover = emptied(held)
            assertEquals(emptyList<Steganography.Layer>(), steg.find(cover))
            for ((s, split) in splits.withIndex()) {
                val items = split.mapIndexed { i, bits ->
                    Steganography.Item(noise(steg.space(cover)[bits.size]!! - 3), "$i", bits)
                }
                val data = steg.hide(cover, items).first().data
                assertEquals(split.sortedBy { it.min() }, steg.find(data).map { it.bits })
                for (item in items) {
                    val secret = steg.reveal(data, on = item.bits)
                    assertArrayEquals(item.secret, secret.data)
                    assertEquals(item.name, secret.name)
                    val name = "layer-$c$s-${item.bits!!.joinToString("")}"
                    save(name, data)
                    save("expected_$name", item.secret)
                }
                val one = items.fold(cover) { file, item -> steg.hide(file, listOf(item)).single().data }
                assertArrayEquals(data, one)
                if (split.sumOf { it.size } == 3) assertThrows(Ds2pException::class.java) { steg.hide(data, byteArrayOf(1)) }
            }
        }
    }

    @Test
    fun usedBitsAreKept() {
        val cover = resource("hidden1.png") // uses bit 1
        for (bits in listOf(setOf(1), setOf(1, 2), setOf(1, 3), setOf(4), emptySet())) {
            assertThrows(Ds2pException::class.java) { steg.hide(cover, listOf(Steganography.Item(byteArrayOf(1), bits = bits))) }
        }
        val more = steg.hide(cover, "more".toByteArray(), password = "p")
        assertEquals(setOf(2), more.bits)
        assertEquals("text \u00f3", String(steg.reveal(more.data).data))
        assertEquals("more", String(steg.reveal(more.data, "p", setOf(2)).data))
        val same = listOf(Steganography.Item(byteArrayOf(1), bits = setOf(2)), Steganography.Item(byteArrayOf(1), bits = setOf(2, 3)))
        assertThrows(Ds2pException::class.java) { steg.hide(cover, same) }

        // Also if the picture became a sound in between.
        val sound = steg.hide(DirectSound.fromPicture(more.data), "sound".toByteArray()).data
        for (file in listOf(sound, DirectSound.toPicture(sound))) {
            assertEquals(listOf(setOf(1), setOf(2), setOf(3)), steg.find(file).map { it.bits })
            assertEquals("sound", String(steg.reveal(file, on = setOf(3)).data))
            assertEquals("text \u00f3", String(steg.reveal(file).data))
        }
    }

    @Test
    fun coversChangeOnlyInTheLowestBits() {
        val cover = emptied(resource("hidden1.png"))
        val before = Png.read(cover)!!
        val after = Png.read(steg.hide(cover, noise(2000), "x", 2).data)!!
        val changes = before.data.indices.map { abs(before.data.u8(it) - after.data.u8(it)) to it % 4 }
        assertTrue(changes.all { (change, channel) -> change <= 3 && (channel != 3 || change == 0) })
    }

    @Test
    fun otherPicturesUseThePlatformDecoder() {
        val picture = Picture(200, 100, 3, noise(60_000))
        val hidden = Steganography(pictures = { picture }).hide(byteArrayOf(1, 2, 3), "hi".toByteArray())
        assertEquals(".png", hidden.suffix)
        assertEquals("hi", String(steg.reveal(hidden.data).data))
        assertThrows(Ds2pException::class.java) { steg.hide(byteArrayOf(1, 2, 3), byteArrayOf(1)) }
    }

    @Test
    fun hiddenNamesAreMadeSafe() {
        fun safe(name: String) = Steganography.Secret(ByteArray(0), name).safeName
        assertEquals("evil.txt", safe("../../evil.txt"))
        assertEquals("evil.txt", safe("C:\\x\\evil.txt"))
        assertNull(safe(".."))
        assertNull(safe("a/"))
    }

    @Test
    fun fileKindsAreRecognised() {
        val kinds = mapOf(
            "pcm16.wav" to FileKind.SOUND, "pcm16.dng" to FileKind.SOUND_PICTURE, "photo_jpeg.dng" to FileKind.PHOTO,
            "photo_jpeg.full.wav" to FileKind.SOUND_WITH_PHOTO, "photo_plain.full.flac" to FileKind.SOUND_WITH_PHOTO,
            "hidden1.png" to FileKind.PHOTO,
        )
        for ((name, kind) in kinds) assertEquals(name, kind, FileKind.of(resource(name)))
        for (other in listOf("", "text", "%PDF-1.7")) assertEquals(FileKind.OTHER, FileKind.of(other.toByteArray()))
    }

    @Test
    fun losslessJpegHandlesExtremes() {
        val random = Random(5)
        for (components in 1..4) for (bits in listOf(2, 12, 14, 16)) {
            val data = ShortArray(32 * 16 * components) {
                when (random.nextInt(4)) { 0 -> 0; 1 -> (1 shl bits) - 1; else -> random.nextInt(1 shl bits) }.toShort()
            }
            val jpeg = LosslessJpeg.encode(data, 0, 32, 16, components, bits)
            assertArrayEquals(data, LosslessJpeg.decode(jpeg, 0, jpeg.size).data)
        }
    }

    private val aiffs = listOf("8", "16", "24", "32", "sowt", "float", "truncated").map { "aiff_$it" }
    private val flacs = listOf("PCM_S8_1", "PCM_16_2", "PCM_24_2", "PCM_16_6").map { "flac_$it" }

    @Test
    fun picturesSoundLikeInPython() {
        for (name in listOf("rgb", "alpha", "grey")) {
            val picture = resource("picture_$name.png")
            assertEquals(FileKind.PHOTO, FileKind.of(picture))
            assertSameSound(name, resource("picture_$name.wav"), PhotoSound.sonify(picture, keepPhoto = false))
            val sound = PhotoSound.sonify(picture)
            save("sonify-picture_$name.wav", sound)
            assertArrayEquals(picture, PhotoSound.restore(sound))
            assertEquals(".png", PhotoSound.suffix(picture))
        }
        // Other kinds need the platform.
        val rgb = Png.read(resource("picture_rgb.png"))!!
        for (name in listOf("picture_jpeg.jpg", "picture_palette.png")) {
            val picture = resource(name)
            assertEquals(FileKind.PHOTO, FileKind.of(picture))
            assertThrows(Ds2pException::class.java) { PhotoSound.sonify(picture) }
            val sound = PhotoSound.sonify(picture, flac = true, decoder = { rgb })
            assertArrayEquals(picture, PhotoSound.restore(sound))
        }
        assertEquals(".jpg", PhotoSound.suffix(resource("picture_jpeg.jpg")))
        assertEquals(".dng", PhotoSound.suffix(resource("photo_jpeg.dng")))
    }

    @Test
    fun picturesAreRebuiltFromTheirSound() {
        for ((name, mono) in listOf("rgb" to false, "alpha" to true, "grey" to false)) {
            val file = resource("picture_$name.png")
            val expected = Png.read(file)!!
            val sound = DirectSound.fromPicture(file, mono = mono)
            assertArrayEquals(name, resource("direct_$name.wav"), sound)
            assertEquals(FileKind.DIRECT_SOUND, FileKind.of(sound))
            val flac = DirectSound.fromPicture(file, flac = true, mono = !mono)
            assertEquals(FileKind.DIRECT_SOUND, FileKind.of(flac))
            save("direct-$name.wav", sound)
            save("direct-$name.flac", flac)
            for (from in listOf(sound, flac, Sounds.restore(SoundPicture.decode(SoundPicture.encode(sound))).data)) {
                val picture = Png.read(DirectSound.toPicture(from))!!
                assertEquals(listOf(expected.width, expected.height, expected.channels), listOf(picture.width, picture.height, picture.channels))
                assertArrayEquals(name, expected.data, picture.data)
            }
            for (bits in 1..3) for (cover in listOf(sound, flac)) {
                val hidden = steg.hide(cover, "meet at noon".toByteArray(), bits = bits).data
                val picture = DirectSound.toPicture(hidden)
                save("rebuilt-$name$bits${if (cover === flac) "f" else "w"}.png", picture)
                assertEquals("meet at noon", String(steg.reveal(picture).data))
                val inPicture = steg.hide(file, "meet at noon".toByteArray(), bits = bits).data
                assertEquals("meet at noon", String(steg.reveal(DirectSound.fromPicture(inPicture, mono = mono)).data))
            }
        }
        assertArrayEquals(Png.read(resource("picture_rgb.png"))!!.data, Png.read(DirectSound.toPicture(resource("direct_rgb.flac")))!!.data)
        assertThrows(Ds2pException::class.java) { DirectSound.fromPicture(resource("photo_jpeg.dng")) }
        assertThrows(Ds2pException::class.java) { DirectSound.toPicture(resource("pcm16.wav")) }
        assertThrows(Ds2pException::class.java) { steg.reveal(resource("picture_rgb.png")) }
    }

    @Test
    fun editedSoundsBecomePictures() {
        val sound = resource("direct_rgb.wav")
        val expected = Png.read(resource("picture_rgb.png"))!!.data
        val info = Wav.parse(sound)
        val list = Wav.chunks(sound).first { it.id == "LIST" }
        val comment = "LIST" to listOf(sound.copyOfRange(list.start, list.end))
        val count = info.end - info.start
        for ((width, float) in listOf(2 to false, 3 to false, 4 to false, 4 to true, 8 to true)) {
            val data = ByteArray(count * width)
            for (i in 0 until count) {
                val value = sound.u8(info.start + i) - 128
                when {
                    !float -> data[(i + 1) * width - 1] = value.toByte()
                    width == 4 -> data.put32(4 * i, (value / 128f).toRawBits().toLong())
                    else -> (value / 128.0).toRawBits().let { data.put32(8 * i, it); data.put32(8 * i + 4, it ushr 32) }
                }
            }
            val edited = Wav.build(data, float, 2, 48000, width, comment)
            assertArrayEquals("$width $float", expected, Png.read(DirectSound.toPicture(edited))!!.data)
        }
        val samples = sound.copyOfRange(info.start, info.end)
        fun toPicture(data: ByteArray, channels: Int = 2) = Png.read(DirectSound.toPicture(Wav.build(data, false, channels, 48000, 1, comment)))!!
        assertEquals(-128, toPicture(samples.copyOf(count * 6 / 10)).data.last().toInt()) // silence is grey
        assertThrows(Ds2pException::class.java) { toPicture(samples.copyOf(count * 4 / 10)) }
        assertThrows(Ds2pException::class.java) { toPicture(samples, channels = 1) }
    }

    @Test
    fun showsPreviews() {
        val sound = Preview.embedded(resource("flac_picture.dng"), 1024)!!
        assertEquals(1, sound.channels)
        assertTrue(sound.data.distinct().size > 10)
        for (name in listOf("photo_plain.dng", "photo_jpeg.dng", "flac_picture.dng")) {
            val small = Preview.raw(resource(name), 50)!!
            assertTrue(name, maxOf(small.width, small.height) in 20..50)
            assertEquals(name, small.width * small.height, small.data.size)
            assertEquals(name, 0, small.data.minOf { it.toInt() and 0xFF })
            assertEquals(name, 255, small.data.maxOf { it.toInt() and 0xFF })
        }
        val file = resource("flac_picture.dng")
        val random = Random(5)
        repeat(500) {
            val bad = file.copyOf(if (it % 2 == 0) file.size else random.nextInt(file.size))
            repeat(3) { bad[random.nextInt(minOf(bad.size, 600).coerceAtLeast(1)).coerceAtMost(bad.size - 1)] = random.nextInt().toByte() }
            Preview.embedded(bad, 100)
            Preview.raw(bad, 100)
        }
        assertEquals(null, Preview.raw(resource("pcm16.wav"), 100))
    }

    @Test
    fun aiffIsRestoredExactly() {
        for (name in aiffs) {
            val aiff = resource("$name.aiff")
            val wav = Sounds.toWav(aiff, null)
            assertArrayEquals(name, resource("$name.wav"), wav)
            val picture = SoundPicture.encode(wav)
            save("sound-$name.dng", picture)
            val restored = Sounds.restore(SoundPicture.decode(picture))
            assertEquals(".aiff", restored.suffix)
            assertArrayEquals(name, aiff, restored.data)
        }
    }

    @Test
    fun flacKeepsSoundAndTags() {
        for (name in flacs) {
            val flac = resource("$name.flac")
            val wav = Sounds.toWav(flac, null)
            assertArrayEquals(name, resource("$name.wav"), wav)
            val restored = Sounds.restore(wav)
            assertEquals(".flac", restored.suffix)
            save("flac-$name.flac", restored.data)
            assertArrayEquals(name, wav, Sounds.toWav(restored.data, null))
        }
        val restored = Sounds.restore(SoundPicture.decode(resource("flac_picture.dng")))
        assertArrayEquals(resource("flac_PCM_16_2.wav"), Sounds.toWav(restored.data, null))
    }

    @Test
    fun flacHandlesExtremes() {
        val random = Random(4)
        for (bits in listOf(8, 16, 24)) for (channels in listOf(1, 2, 3)) for (frames in listOf(0, 1, 3, 5, 4096, 9001)) {
            val size = frames * channels * bits / 8
            for (data in listOf(
                random.nextBytes(size), ByteArray(size), ByteArray(size) { (it / 500).toByte() },
                ByteArray(size) { if (random.nextInt(9) == 0) 127 else 0 }, ByteArray(size) { if (it % 2 == 0) -128 else 127 },
            )) {
                val pcm = Flac.decode(Flac.encode(Pcm(channels, 44100, bits, data)))
                assertArrayEquals("$bits $channels $frames", data, pcm.data)
            }
        }
        assertThrows(Ds2pException::class.java) { Flac.encode(Pcm(1, 700_000, 16, ByteArray(2))) }
        // Frame numbers get longer after 127 and 2047.
        val long = Pcm(1, 44100, 8, ByteArray(4096 * 2100 + 5))
        assertEquals(long.data.size, Flac.decode(Flac.encode(long)).data.size)
    }

    @Test
    fun flacPhotosAreRestored() {
        val photo = resource("photo_jpeg.dng")
        val flac = PhotoSound.sonify(photo, flac = true)
        save("sonify-photo_jpeg.flac", flac)
        assertArrayEquals(photo, PhotoSound.restore(flac))
        assertEquals(FileKind.SOUND_WITH_PHOTO, FileKind.of(flac))
        val wav = PhotoSound.sonify(photo, keepPhoto = false)
        assertArrayEquals(wav.copyOfRange(44, wav.size), Flac.decode(flac).data)
    }

    @Test
    fun hidesInFlacAndAiff() {
        val secret = resource("secret.wav")
        for (name in listOf("hidden_flac.flac", "hidden_aiff.aiff")) assertArrayEquals(secret, steg.reveal(resource(name)).data)
        for (name in listOf("flac_PCM_16_6.flac", "flac_PCM_24_2.flac", "hidden_aiff.aiff")) {
            val hidden = steg.hide(resource(name), secret, "secret.wav")
            save("hide-$name", hidden.data)
            assertArrayEquals(secret, steg.reveal(hidden.data).data)
            assertArrayEquals(secret, steg.reveal(SoundPicture.encode(Sounds.toWav(hidden.data, null))).data)
        }
    }

    @Test
    fun compressedSoundsUseThePlatformDecoder() {
        val wav = Sounds.wav16(noise(40_000), 2, 44100)
        for (start in listOf("ID3", "0000ftypM4A ")) {
            val file = start.toByteArray() + ByteArray(50)
            assertEquals(FileKind.SOUND, FileKind.of(file))
            assertArrayEquals(wav, Sounds.toWav(file) { wav })
            assertThrows(Ds2pException::class.java) { Sounds.toWav(file, null) }
            val hidden = Steganography(sounds = { wav }).hide(file, "hi".toByteArray())
            assertEquals(".wav", hidden.suffix)
            assertEquals("hi", String(steg.reveal(hidden.data).data))
        }
        assertEquals(FileKind.OTHER, FileKind.of("0000ftypheic".toByteArray() + ByteArray(50)))
    }
}
