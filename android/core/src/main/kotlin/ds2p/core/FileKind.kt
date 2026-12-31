package ds2p.core

/** What can be done with a file. */
enum class FileKind {
    SOUND, // can become a picture
    SOUND_WITH_PHOTO, // made from a photo, which can be restored
    DIRECT_SOUND, // made from a picture, which can be rebuilt from the sound itself
    SOUND_PICTURE, // a DNG made from a sound, which can be restored
    PHOTO, // any other DNG, a JPEG or a PNG, which can become a sound
    OTHER;

    companion object {
        fun of(file: ByteArray): FileKind = try {
            when {
                PhotoSound.hasPhoto(file) -> SOUND_WITH_PHOTO
                DirectSound.isDirect(file) -> DIRECT_SOUND
                Sounds.isSound(file) -> SOUND
                PhotoSound.isPicture(file) -> PHOTO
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
