package dev.podscompanion.protocol.link

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Same wire format as LinkCipher.cs. UDP: nonce[12], AES-GCM(unix seconds BE + message), tag[16]. */
class LinkCipher(code: String) {
    private fun key(label: String, code: String) =
        MessageDigest.getInstance("SHA-256").digest("pods/$label/$code".toByteArray())
    private val aes = SecretKeySpec(key("udp", code), "AES")
    private val ble = SecretKeySpec(key("ble", code), "HmacSHA256")
    private val seen = LinkedHashSet<List<Byte>>()

    fun seal(message: ByteArray, now: Long = System.currentTimeMillis() / 1000): ByteArray {
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aes, GCMParameterSpec(128, nonce))
        return nonce + cipher.doFinal(ByteBuffer.allocate(8 + message.size).putLong(now).put(message).array())
    }

    @Synchronized
    fun open(packet: ByteArray, now: Long = System.currentTimeMillis() / 1000): ByteArray? {
        if (packet.size !in 37..2048) return null
        val nonce = packet.copyOf(12)
        val content = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, nonce))
            ByteBuffer.wrap(cipher.doFinal(packet, 12, packet.size - 12))
        }.getOrNull() ?: return null
        if (content.long !in now-60..now+60 || !seen.add(nonce.toList())) return null
        if (seen.size > 512) seen.remove(seen.first())
        return ByteArray(content.remaining()).also { content.get(it) }
    }

    // Compact BLE handoff: original 12 bytes, Unix seconds BE and 8 bytes of HMAC.
    @Synchronized
    fun verifySignal(data: ByteArray, now: Long = System.currentTimeMillis() / 1000): ByteArray? {
        if (data.size != 24 || ByteBuffer.wrap(data, 12, 4).int.toLong() !in now-60..now+60) return null
        val mac = Mac.getInstance("HmacSHA256").apply { init(ble) }
        val tag = mac.doFinal(data.copyOf(16)).copyOf(8)
        if (!MessageDigest.isEqual(tag, data.copyOfRange(16, 24)) || !seen.add(tag.toList())) return null
        if (seen.size > 512) seen.remove(seen.first())
        return data.copyOf(12)
    }

    companion object { private val random = SecureRandom() }
}
