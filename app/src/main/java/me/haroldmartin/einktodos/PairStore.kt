package me.haroldmartin.einktodos

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Log
import me.haroldmartin.todos.sync.Pairing
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val KEYSTORE = "AndroidKeyStore"
private const val ALIAS = "todos-sync"
private const val IV_SIZE = 12
private const val TAG_BITS = 128

internal class PairStore(
    context: Context,
    private val deleteKey: (KeyStore, String) -> Unit = KeyStore::deleteEntry,
) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "pairing"))
    private val keyStore by lazy { KeyStore.getInstance(KEYSTORE).apply { load(null) } }

    private fun key(allowCreation: Boolean = false): SecretKey {
        val existing = keyStore.getKey(ALIAS, null)
        if (existing is SecretKey) return existing
        // Reads never create keys. Only enrollment can replace a missing key
        // while the old encrypted credential is still present.
        check(allowCreation && existing == null && !keyStore.containsAlias(ALIAS))
        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        val spec = KeyGenParameterSpec.Builder(ALIAS, purposes)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    fun read(): Pairing? {
        val bytes = try {
            file.readFully()
        } catch (missing: java.io.FileNotFoundException) {
            // openRead restores a legacy .bak before opening the base file.
            if (!isAbsent()) throw missing
            return null
        }
        return Pairing(decrypt(bytes).decodeToString())
    }

    // A key can still be listed after Android stops allowing encryption or decryption.
    fun verifyKey(renewing: Boolean) {
        val probe = "todos-sync".encodeToByteArray()
        val candidate = key(allowCreation = renewing || isAbsent())
        check(decrypt(encrypt(probe, candidate)).contentEquals(probe))
    }

    private fun decrypt(bytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes.copyOf(IV_SIZE)))
        return cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE)
    }

    private fun encrypt(bytes: ByteArray, key: SecretKey): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv + cipher.doFinal(bytes)
    }

    fun write(pair: Pairing) {
        val encrypted = encrypt(pair.link.encodeToByteArray(), key(allowCreation = isAbsent()))
        val stream = file.startWrite()
        try {
            stream.write(encrypted)
            file.finishWrite(stream)
        } catch (error: java.io.IOException) {
            file.failWrite(stream)
            throw error
        }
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
        runCatching { deleteKey(keyStore, ALIAS) }.onFailure {
            Log.w("PairStore", "Could not delete the unused pairing key. Will retry when unpaired.")
        }
    }
}
