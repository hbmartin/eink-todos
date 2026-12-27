package me.haroldmartin.einktodos

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Log
import me.haroldmartin.todos.sync.Pairing
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val KEYSTORE = "AndroidKeyStore"
private const val ALIAS = "todos-sync"
private const val ALTERNATE = "todos-sync-renewal"
private const val IV_SIZE = 12
private const val TAG_BITS = 128

// Legacy credentials start with a random IV and use the original alias.
// Keep the key choice in the same atomic file as the credential it protects.
private val alternateHeader = "todos-sync-renewal-v1".encodeToByteArray()

private fun aliasFor(bytes: ByteArray?) =
    if (bytes != null && bytes.copyOf(alternateHeader.size).contentEquals(alternateHeader)) ALTERNATE else ALIAS

internal class PairingKey(private val alias: String, private val key: SecretKey) {
    private val header get() = if (alias == ALTERNATE) alternateHeader else byteArrayOf()

    fun verify(): PairingKey {
        val probe = ALIAS.encodeToByteArray()
        check(decrypt(encrypt(probe)).contentEquals(probe))
        return this
    }

    fun decrypt(bytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, header.size, IV_SIZE))
        val start = header.size + IV_SIZE
        return cipher.doFinal(bytes, start, bytes.size - start)
    }

    fun encrypt(bytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return header + cipher.iv + cipher.doFinal(bytes)
    }
}

internal class PairStore(
    context: Context,
    private val deleteKey: (KeyStore, String) -> Unit = KeyStore::deleteEntry,
) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "pairing"))
    private val keyStore by lazy { KeyStore.getInstance(KEYSTORE).apply { load(null) } }

    private fun key(alias: String, allowCreation: Boolean = false): PairingKey {
        val existing = keyStore.getKey(alias, null)
        if (existing is SecretKey) return PairingKey(alias, existing)
        check(allowCreation && existing == null && !keyStore.containsAlias(alias))
        return generate(alias)
    }

    private fun generate(alias: String): PairingKey {
        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        val spec = KeyGenParameterSpec.Builder(alias, purposes)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(spec)
            PairingKey(alias, generateKey())
        }
    }

    private fun credential(): ByteArray? = try {
        file.readFully()
    } catch (missing: java.io.FileNotFoundException) {
        // openRead restores a legacy .bak before opening the base file.
        if (!isAbsent()) throw missing
        null
    }

    fun read(): Pairing? {
        val bytes = credential() ?: return null
        return Pairing(key(aliasFor(bytes)).decrypt(bytes).decodeToString())
    }

    // PIN preflight needs only the alias marker, even for a very large damaged file.
    private fun savedAlias(): String? {
        if (isAbsent()) return null
        val header = ByteArray(alternateHeader.size)
        return try {
            DataInputStream(file.openRead()).use { it.readFully(header) }
            aliasFor(header)
        } catch (_: EOFException) {
            ALIAS
        }
    }

    // Without a readable header either alias could protect the old pairing.
    // Probe existing keys or create an absent one. Never replace a listed key.
    private fun renewalKey(): PairingKey {
        for (alias in listOf(ALIAS, ALTERNATE)) {
            val probe = runCatching { key(alias, allowCreation = true).verify() }
            probe.exceptionOrNull()?.let { if (it !is Exception) throw it }
            probe.getOrNull()?.let { return it }
        }
        throw IOException("Cannot identify a safe pairing key")
    }

    // A listed key can fail lookup, encryption or decryption. Only verified
    // renewal may replace it. Never overwrite the alias used by the saved PIN response.
    fun verifyKey(renewing: Boolean): PairingKey {
        val base = file.baseFile
        if (base.isDirectory || File(base.path + ".new").isDirectory || base.parentFile?.canWrite() != true) {
            throw IOException("Cannot replace the saved pairing")
        }
        val lookup = runCatching { savedAlias() }
        val failure = lookup.exceptionOrNull()
        if (renewing && (failure is IOException || failure is SecurityException)) return renewalKey()
        val saved = lookup.getOrThrow()
        val alias = saved ?: ALIAS
        return runCatching { key(alias, allowCreation = saved == null).verify() }.getOrElse { failure ->
            if (!renewing || failure !is Exception) throw failure
            generate(if (alias == ALIAS) ALTERNATE else ALIAS).verify()
        }
    }

    fun write(pair: Pairing, candidate: PairingKey = verifyKey(renewing = false)) {
        val encrypted = candidate.encrypt(pair.link.encodeToByteArray())
        val stream = file.startWrite()
        try {
            stream.write(encrypted)
            file.finishWrite(stream)
        } catch (error: java.io.IOException) {
            file.failWrite(stream)
            throw error
        }
        check(file.readFully().contentEquals(encrypted))
    }

    @Suppress("AvoidMutableCollections") // java.nio.file.Path
    private fun isAbsent(): Boolean {
        val base = file.baseFile
        return Files.notExists(base.toPath()) && Files.notExists(File(base.path + ".bak").toPath())
    }

    fun removeCredential() {
        file.delete()
        check(isAbsent())
    }

    // Key cleanup may fail independently after the credential is gone.
    fun clearKey() {
        check(isAbsent())
        // A refused alias deletion must not strand the journal or block a
        // fresh pairing. Unpaired startup and PIN preflight both try again.
        for (alias in listOf(ALIAS, ALTERNATE)) {
            runCatching { deleteKey(keyStore, alias) }.onFailure {
                Log.w("PairStore", "Could not delete the unused pairing key. Will retry when unpaired.")
            }
        }
    }
}
