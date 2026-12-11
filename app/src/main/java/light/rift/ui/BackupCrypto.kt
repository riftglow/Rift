package light.rift.ui

import android.util.Base64
import light.rift.database.DataStore
import light.rift.ktx.Logs
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Optional backup passphrase encryption (181).
 *
 * No passphrase set (the default): backups stay plain JSON, byte for
 * byte what older versions write and read. Passphrase set: local
 * export, share, manual WebDAV upload and auto backup all write an
 * encrypted envelope instead; restore detects the envelope, asks for
 * the passphrase and decrypts back to the same JSON before the
 * existing import logic runs. The backup content itself is never
 * restructured — encryption wraps the finished JSON string.
 *
 * Envelope (still a .json file, so the name and MIME stay honest):
 *   {"rift_backup_encrypted":1,"kdf":"PBKDF2-HMAC-SHA256",
 *    "iterations":600000,"salt":"<b64>","iv":"<b64>","data":"<b64>"}
 * An old version opening an envelope finds no "version" key and
 * rejects it as an invalid backup file instead of importing garbage.
 *
 * Key derivation is PBKDF2-HMAC-SHA256 (600k iterations, OWASP 2023
 * strength), implemented by hand over Mac/HmacSHA256 because
 * SecretKeyFactory's PBKDF2WithHmacSHA256 only exists on API 26+
 * and minSdk is 21. The manual construction is byte-identical on
 * every device (verified against the RFC 7914 test vectors), which
 * cross-device restore depends on. Cipher is AES-256-GCM with a
 * random 12-byte IV; the GCM tag makes a wrong passphrase and a
 * corrupted file fail the same clear way.
 *
 * The passphrase itself is stored only as AndroidKeyStore-encrypted
 * ciphertext in DataStore, reusing the WebDAV password mechanism
 * (WebDavBackup.encryptPassword). It is filtered out of the backup
 * settings section and dropped on import, so a backup never carries
 * it. Forgotten passphrase = encrypted backups cannot be restored;
 * there is no recovery path by design.
 */
object BackupCrypto {

    private const val MARKER = "rift_backup_encrypted"
    private const val FORMAT_VERSION = 1
    private const val KDF_NAME = "PBKDF2-HMAC-SHA256"
    private const val ITERATIONS = 600_000
    // A crafted envelope must not hang restore with an absurd
    // iteration count; anything outside this range is rejected
    // before any key derivation runs.
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 2_000_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BYTES = 32
    private const val GCM_TAG_BITS = 128

    /** Wrong passphrase, corrupted/truncated file, or unsupported envelope. */
    class DecryptException(message: String) : Exception(message)

    fun hasPassphrase(): Boolean = DataStore.backupPassphraseEncrypted.isNotBlank()

    /**
     * The stored passphrase, or null when none is set or the stored
     * ciphertext cannot be read on this device (dead KeyStore key).
     */
    fun storedPassphrase(): String? {
        val encoded = DataStore.backupPassphraseEncrypted
        if (encoded.isBlank()) return null
        return WebDavBackup.decryptPassword(encoded)?.takeIf { it.isNotEmpty() }
    }

    fun setPassphrase(plain: String) {
        DataStore.backupPassphraseEncrypted = WebDavBackup.encryptPassword(plain)
    }

    fun clearPassphrase() {
        DataStore.backupPassphraseEncrypted = ""
    }

    /**
     * Encrypt a finished backup JSON for storage when a passphrase is
     * set; return it unchanged when none is. If a passphrase is set
     * but cannot be read back, this throws instead of silently
     * writing plaintext — a silent downgrade is exactly what the
     * passphrase exists to prevent. Callers run on background
     * dispatchers (key derivation is deliberately expensive).
     */
    fun encryptIfNeeded(json: String): String {
        if (!hasPassphrase()) return json
        val passphrase = storedPassphrase()
            ?: throw IllegalStateException(
                "Stored backup passphrase cannot be read; backup aborted " +
                    "to avoid saving it unencrypted"
            )
        return encrypt(json, passphrase)
    }

    fun encrypt(json: String, passphrase: String): String {
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val key = deriveKey(passphrase, salt, ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, iv)
        )
        val data = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        return JSONObject().apply {
            put(MARKER, FORMAT_VERSION)
            put("kdf", KDF_NAME)
            put("iterations", ITERATIONS)
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("data", Base64.encodeToString(data, Base64.NO_WRAP))
        }.toString()
    }

    /** True when [text] is an encrypted envelope. Never throws. */
    fun isEncrypted(text: String): Boolean {
        return try {
            JSONObject(text).has(MARKER)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Decrypt an envelope back to the backup JSON. Throws
     * [DecryptException] on a wrong passphrase or any malformed,
     * truncated or unsupported envelope; never returns partial data.
     */
    fun decrypt(text: String, passphrase: String): String {
        val envelope = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw DecryptException("Not an encrypted backup envelope")
        }
        if (envelope.optInt(MARKER, -1) != FORMAT_VERSION) {
            throw DecryptException("Unsupported encrypted backup format")
        }
        if (envelope.optString("kdf") != KDF_NAME) {
            throw DecryptException("Unsupported backup key derivation")
        }
        val iterations = envelope.optInt("iterations", -1)
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            throw DecryptException("Invalid backup iteration count")
        }
        val salt = decodeField(envelope, "salt")
        val iv = decodeField(envelope, "iv")
        val data = decodeField(envelope, "data")
        if (salt.size !in 8..64 || iv.size != IV_BYTES || data.size <= GCM_TAG_BITS / 8) {
            throw DecryptException("Corrupted encrypted backup")
        }
        val key = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, iv)
        )
        val plain = try {
            cipher.doFinal(data)
        } catch (e: Exception) {
            // GCM tag mismatch: wrong passphrase or tampered/corrupt
            // ciphertext. One clear error for both, no partial data.
            Logs.w(e)
            throw DecryptException("Wrong passphrase or corrupted backup")
        }
        return String(plain, Charsets.UTF_8)
    }

    private fun decodeField(envelope: JSONObject, name: String): ByteArray {
        val encoded = envelope.optString(name)
        if (encoded.isEmpty()) throw DecryptException("Corrupted encrypted backup")
        return try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (e: Exception) {
            throw DecryptException("Corrupted encrypted backup")
        }
    }

    /**
     * PBKDF2-HMAC-SHA256 (RFC 8018) over Mac, passphrase as UTF-8.
     * 32-byte key = one SHA-256 block, but the block loop is written
     * generally so the construction stays the textbook one.
     */
    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(passphrase.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val out = ByteArray(KEY_BYTES)
        var offset = 0
        var block = 1
        while (offset < KEY_BYTES) {
            mac.update(salt)
            mac.update(
                byteArrayOf(
                    (block ushr 24).toByte(),
                    (block ushr 16).toByte(),
                    (block ushr 8).toByte(),
                    block.toByte()
                )
            )
            var u = mac.doFinal()
            val t = u.copyOf()
            repeat(iterations - 1) {
                u = mac.doFinal(u)
                for (i in t.indices) {
                    t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
                }
            }
            val take = minOf(t.size, KEY_BYTES - offset)
            System.arraycopy(t, 0, out, offset, take)
            offset += take
            block++
        }
        return out
    }
}
