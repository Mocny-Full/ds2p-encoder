package ds2p.core

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.generators.SCrypt

/** Password protection: AES-256-GCM with a key derived by scrypt. */
internal object Crypt {
    private const val SALT = 16
    private const val NONCE = 12
    const val OVERHEAD = SALT + NONCE + 16

    private fun cipher(mode: Int, password: String, salt: ByteArray, nonce: ByteArray): Cipher {
        if (password.isEmpty()) throw Ds2pException("the password is empty")
        // The same letters can be typed as different code points on other systems.
        val secret = Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray()
        // Uses 128 MB on purpose: it makes guessing passwords slow and expensive.
        val key = SCrypt.generate(secret, salt, 1 shl 17, 8, 1, 32)
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        }
    }

    fun encrypt(data: ByteArray, password: String): ByteArray {
        val random = SecureRandom()
        val salt = ByteArray(SALT).also(random::nextBytes)
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        return join(listOf(salt, nonce, cipher(Cipher.ENCRYPT_MODE, password, salt, nonce).doFinal(data)))
    }

    fun decrypt(data: ByteArray, password: String): ByteArray {
        if (data.size < OVERHEAD) throw Ds2pException("the hidden data is damaged")
        val salt = data.copyOf(SALT)
        val nonce = data.copyOfRange(SALT, SALT + NONCE)
        try {
            return cipher(Cipher.DECRYPT_MODE, password, salt, nonce).doFinal(data, SALT + NONCE, data.size - SALT - NONCE)
        } catch (e: AEADBadTagException) {
            throw PasswordException("wrong password")
        } catch (e: GeneralSecurityException) {
            throw Ds2pException("cannot decrypt the hidden data", e)
        }
    }
}
