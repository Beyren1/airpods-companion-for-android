package dev.podscompanion.data.aap

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.podscompanion.protocol.advertising.ProximityKeys
import dev.podscompanion.protocol.util.Hex
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Ключи рекламы одних наушников; [address] — их постоянный адрес Bluetooth Classic. */
data class OwnPodsKeys(val address: String, val irk: ByteArray?, val encryptionKey: ByteArray?) {
    val keys get() = ProximityKeys(irk, encryptionKey)

    override fun equals(other: Any?) = other is OwnPodsKeys && address == other.address &&
        irk.contentEquals(other.irk) && encryptionKey.contentEquals(other.encryptionKey)
    override fun hashCode() = address.hashCode()
}

private val Context.keyStore by preferencesDataStore(name = "proximity_keys")

/**
 * Ключи рекламы наушников, которые хоть раз подключались к телефону напрямую. Храним, чтобы
 * узнавать свои наушники в рекламе и до прямого подключения. Каждая запись зашифрована ключом
 * Android Keystore; старые незашифрованные записи мигрируют при первом чтении.
 */
@Singleton
class ProximityKeyStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    val keys: Flow<List<OwnPodsKeys>> = context.keyStore.data
        .map { prefs -> prefs[KEY].orEmpty() }
        .map { entries ->
            val decoded = entries.mapNotNull(::decodeStored)
            val legacy = entries.filterNot { it.startsWith(ENCRYPTED_PREFIX) }
            if (legacy.isNotEmpty()) {
                val migrated = entries.filter { it.startsWith(ENCRYPTED_PREFIX) }.toMutableSet()
                legacy.mapNotNull(::decode).forEach { migrated += encode(it) }
                // Пока работал Keystore, новая сессия могла сохранить другую запись.
                context.keyStore.edit { current ->
                    if (current[KEY] == entries) current[KEY] = migrated
                }
            }
            decoded
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    suspend fun save(keys: OwnPodsKeys) {
        context.keyStore.edit { prefs ->
            val entries = prefs[KEY].orEmpty()
            val matching = entries.mapNotNull { line ->
                decodeStored(line)?.takeIf { it.address == keys.address }?.let { line to it }
            }
            val previous = matching.singleOrNull()
            if (previous != null && previous.first.startsWith(ENCRYPTED_PREFIX) && previous.second == keys) return@edit
            prefs[KEY] = (entries - matching.map { it.first }.toSet()) + encode(keys)
        }
    }

    private fun encode(k: OwnPodsKeys): String {
        val plaintext = listOf(k.address, k.irk?.let { Hex.encode(it, "") }.orEmpty(), k.encryptionKey?.let { Hex.encode(it, "") }.orEmpty())
            .joinToString(SEPARATOR)
            .toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = Base64.getEncoder().withoutPadding().encodeToString(cipher.iv)
        val ciphertext = Base64.getEncoder().withoutPadding().encodeToString(cipher.doFinal(plaintext))
        return "$ENCRYPTED_PREFIX$iv$SEPARATOR$ciphertext"
    }

    private fun decodeStored(line: String): OwnPodsKeys? = if (line.startsWith(ENCRYPTED_PREFIX)) {
        runCatching {
            val parts = line.removePrefix(ENCRYPTED_PREFIX).split(SEPARATOR, limit = 2)
            require(parts.size == 2)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, Base64.getDecoder().decode(parts[0])))
            decode(cipher.doFinal(Base64.getDecoder().decode(parts[1])).toString(Charsets.UTF_8))
        }.getOrNull()
    } else {
        decode(line)
    }

    @Synchronized
    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    private fun decode(line: String): OwnPodsKeys? {
        val parts = line.split(SEPARATOR)
        if (parts.size != 3) return null
        fun key(text: String) = text.takeIf { it.isNotEmpty() }?.let { runCatching { Hex.decode(it) }.getOrNull() }
        return OwnPodsKeys(parts[0], key(parts[1]), key(parts[2]))
    }

    private companion object {
        val KEY = stringSetPreferencesKey("keys")
        const val KEY_ALIAS = "pods_companion_proximity_keys"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val SEPARATOR = "|"
        const val ENCRYPTED_PREFIX = "v1$SEPARATOR"
    }
}
