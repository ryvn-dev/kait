@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.random.RandomGenerator

/**
 * A codec for tests, which can be undone and protects nothing. A random nonce gives one content other bytes each time, and
 * a check over [key], the place and the content refuses bytes that were moved, changed or made with another [key].
 */
internal class ScramblingCodec(override val name: String = "scrambled", private val key: Long = 7) : StoredContentCodec {
    /** The columns something was encoded for, as `table.column`. */
    val encoded: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun encode(content: ByteArray, place: StoredPlace): ByteArray {
        encoded += "${place.table}.${place.column}"
        val nonce = ByteArray(NONCE).also(RandomGenerator.getDefault()::nextBytes)
        return nonce + check(nonce, content, place) + scrambled(nonce, content)
    }

    override fun decode(encoded: ByteArray, place: StoredPlace): ByteArray {
        require(encoded.size >= NONCE + CHECK) { "too short" }
        val nonce = encoded.copyOf(NONCE)
        val content = scrambled(nonce, encoded.copyOfRange(NONCE + CHECK, encoded.size))
        require(encoded.copyOfRange(NONCE, NONCE + CHECK).contentEquals(check(nonce, content, place))) { "not what this codec made at $place" }
        return content
    }

    private fun check(nonce: ByteArray, content: ByteArray, place: StoredPlace): ByteArray =
        MessageDigest.getInstance("SHA-256").run {
            update(nonce)
            update("$key ${place.id}".toByteArray())
            digest(content).copyOf(CHECK)
        }

    private fun scrambled(nonce: ByteArray, bytes: ByteArray): ByteArray {
        val stream = ByteArray(bytes.size)
        java.util.Random(nonce.contentHashCode() + key).nextBytes(stream)
        return ByteArray(bytes.size) { (bytes[it].toInt() xor stream[it].toInt()).toByte() }
    }

    private companion object {
        const val NONCE = 8
        const val CHECK = 8
    }
}
