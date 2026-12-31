package ds2p.core

/** What can be done with a file. */
enum class FileKind {
    SOUND, // a WAV that can become a picture
    SOUND_WITH_PHOTO, // made from a photo, which can be restored
    SOUND_PICTURE, // a DNG made from a sound, which can be restored
    PHOTO, // any other DNG, which can become a sound
    OTHER;

    companion object {
        fun of(file: ByteArray): FileKind = try {
            when {
                PhotoSound.hasPhoto(file) -> SOUND_WITH_PHOTO
                Wav.isWav(file) -> SOUND
                !Tiff.isTiff(file) -> OTHER
                else -> Tiff(file).let {
                    when {
                        Tiff.DNG_VERSION !in it.directories[0] -> OTHER
                        SoundPicture.privateData(it) != null -> SOUND_PICTURE
                        else -> PHOTO
                    }
                }
            }
        } catch (_: Ds2pException) {
            OTHER
        }
    }
}
