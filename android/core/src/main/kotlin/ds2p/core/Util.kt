package ds2p.core

import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** The input cannot be converted. */
open class Ds2pException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The decoded file is not identical to the original. */
class ChecksumException(message: String) : Ds2pException(message)

/** A password is needed or wrong. */
class PasswordException(message: String) : Ds2pException(message)

/** The DNG was not made by ds2p. */
class NoSoundException : Ds2pException("this DNG contains no ds2p sound data")

internal fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

internal fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF

internal fun ByteArray.u16(at: Int, big: Boolean = false) =
    if (big) u8(at) shl 8 or u8(at + 1) else u8(at + 1) shl 8 or u8(at)

internal fun ByteArray.u32(at: Int, big: Boolean = false): Long =
    if (big) (u16(at, true).toLong() shl 16) or u16(at + 2, true).toLong()
    else (u16(at + 2).toLong() shl 16) or u16(at).toLong()

internal fun ByteArray.put16(at: Int, value: Int, big: Boolean = false) {
    this[if (big) at + 1 else at] = value.toByte()
    this[if (big) at else at + 1] = (value shr 8).toByte()
}

internal fun ByteArray.put32(at: Int, value: Long, big: Boolean = false) {
    put16(if (big) at + 2 else at, value.toInt(), big)
    put16(if (big) at else at + 2, (value shr 16).toInt(), big)
}

internal fun ByteArray.hasAt(at: Int, text: String) =
    at + text.length <= size && text.indices.all { this[at + it] == text[it].code.toByte() }

internal fun ceilDiv(a: Int, b: Int) = if (a == 0) 0 else (a - 1) / b + 1

/** Joins arrays, refusing results that do not fit into one. */
internal fun join(parts: List<ByteArray>): ByteArray {
    val size = parts.sumOf { it.size.toLong() }
    if (size > Int.MAX_VALUE - 16) throw Ds2pException("the file would be too large")
    val out = ByteArray(size.toInt())
    var at = 0
    for (part in parts) {
        part.copyInto(out, at)
        at += part.size
    }
    return out
}

/** Runs [work] for 0 until [count] on all processor cores and returns the results in order. */
internal fun <T> parallel(count: Int, work: (Int) -> T): List<T> {
    val threads = minOf(8, Runtime.getRuntime().availableProcessors(), count)
    if (threads <= 1) return List(count, work)
    val pool = Executors.newFixedThreadPool(threads)
    try {
        return List(count) { pool.submit<T> { work(it) } }.map {
            try {
                it.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }
    } finally {
        pool.shutdownNow()
    }
}
