package io.github.ysogabe.hogo.panel.muse

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.ysogabe.hogo.panel.MusePartnerState
import io.github.ysogabe.hogo.panel.VoiceTextSanitizer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

interface MuseCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(blob: ByteArray): ByteArray
    fun deleteKey()
}

class KeystoreMuseCipher(private val alias: String = "hogo-panel-muse-v1") : MuseCipher {
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun encrypt(plain: ByteArray): ByteArray {
        val key = keyStore().getKey(alias, null) ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setUserAuthenticationRequired(false)
                    .setKeySize(256)
                    .build())
                generateKey()
            }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == 12)
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size >= 29 && blob[0] == 1.toByte())
        val key = checkNotNull(keyStore().getKey(alias, null))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(1, 13)))
        return cipher.doFinal(blob, 13, blob.size - 13)
    }

    override fun deleteKey() = keyStore().deleteEntry(alias)
}

data class StoredPairingRecord(
    val pairing: SavedPairing,
    val vmName: String,
    val confirmed: Boolean,
    val confirmedAtMs: Long,
    val invalidated: Boolean,
    val invalidatedAtMs: Long,
) {
    override fun toString() = "StoredPairingRecord([redacted])"
}

class MuseStore(
    private val baseDir: File,
    private val cipher: MuseCipher = KeystoreMuseCipher(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) : MusePairingStore {
    private val lock = lockFor(baseDir)
    private val identity = File(baseDir, "identity.json")
    private val pairingFile = File(baseDir, "pairing.bin")
    private val sdkFile = File(baseDir, "sdk_token.bin")
    private val pending = File(baseDir, "sdk_token.in")
    private val pendingTemp = File(baseDir, "sdk_token.in.tmp")
    private val rotation = File(baseDir, "rotation.json")

    fun importPendingSdkToken(onError: (String?) -> Unit): Boolean = synchronized(lock) {
        val path = pending.toPath()
        val hasPending = Files.exists(path, NOFOLLOW_LINKS) || Files.isSymbolicLink(path)
        val hasTemp = Files.exists(pendingTemp.toPath(), NOFOLLOW_LINKS) || Files.isSymbolicLink(pendingTemp.toPath())
        if (!hasPending) {
            if (hasTemp) deleteSafely(pendingTemp)
            return false
        }
        val saved = try {
            check(Files.isRegularFile(path, NOFOLLOW_LINKS))
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(257)
                var count = 0
                while (count < buffer.size) {
                    val read = input.read(buffer, count, buffer.size - count)
                    if (read < 0) break
                    count += read
                }
                check(count <= 256)
                buffer.copyOf(count)
            }
            val token = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().trim()
            check(SDK_TOKEN.matches(token))
            writeEncrypted(sdkFile, token)
            true
        } catch (_: Exception) {
            false
        } finally {
            deleteSafely(pending)
            deleteSafely(pendingTemp)
        }
        onError(if (saved) null else "SDK トークンを取り込めませんでした。")
        saved
    }

    private fun deleteSafely(file: File) {
        runCatching {
            val path = file.toPath()
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, NOFOLLOW_LINKS)) {
                Files.deleteIfExists(path)
            } else {
                file.deleteRecursively()
            }
        }
    }

    override fun loadSdkToken(): String? = synchronized(lock) {
        runCatching { decrypt(sdkFile).takeIf(SDK_TOKEN::matches) }.getOrNull()
    }

    fun sdkTokenFingerprint(): String? = synchronized(lock) {
        loadSdkToken()?.let { sha256Hex(it).take(8) }
    }

    override fun loadOrCreateIdentity(): GadgetIdentity = synchronized(lock) {
        val mac = runCatching { JSONObject(identity.readText()).getString("mac") }.getOrNull()
            ?.takeIf(GadgetIdentity::isValidMac) ?: GadgetIdentity.generateMac().also {
            writeAtomic(identity, JSONObject().put("mac", it).toString().toByteArray())
        }
        GadgetIdentity(mac, loadRecord()?.pairing?.nodeId)
    }

    fun saveNewPairing(pairing: SavedPairing) = saveNewPairing(pairing, "")

    override fun saveNewPairing(pairing: SavedPairing, vmName: String): Unit = synchronized(lock) {
        val saved = pairing.copy(
            pairingId = pairing.pairingId.ifEmpty { UUID.randomUUID().toString() },
            sdkTokenHint = "none",
        )
        require(SavedPairing.fromJson(saved.toJson()) != null) { "Invalid Muse pairing" }
        save(StoredPairingRecord(saved, VoiceTextSanitizer.sanitizeVmName(vmName), false, 0L, false, 0L))
        Files.deleteIfExists(rotation.toPath())
    }

    fun loadRecord(): StoredPairingRecord? = synchronized(lock) {
        runCatching {
            val json = JSONObject(decrypt(pairingFile))
            val pairing = SavedPairing.fromJson(json) ?: return null
            StoredPairingRecord(pairing, VoiceTextSanitizer.sanitizeVmName(json.getString("vm_name")),
                json.getBoolean("confirmed"), json.getLong("confirmed_at_ms"),
                json.getBoolean("invalidated"), json.getLong("invalidated_at_ms"))
        }.getOrNull()
    }

    fun confirmPartner(): StoredPairingRecord? = synchronized(lock) {
        val record = loadRecord()?.takeUnless { it.invalidated } ?: return null
        if (record.confirmed) return record
        record.copy(confirmed = true, confirmedAtMs = nowMs()).also(::save)
    }

    fun rejectPartner(): Unit = synchronized(lock) {
        Files.deleteIfExists(pairingFile.toPath())
        Files.deleteIfExists(rotation.toPath())
    }

    fun beginRotation(refreshToken: String) = synchronized(lock) {
        writeAtomic(rotation, JSONObject().put("refresh_hash", sha256Hex(refreshToken)).toString().toByteArray())
    }

    internal fun beginRotationIfCurrent(record: StoredPairingRecord, sdkToken: String): GadgetIdentity? = synchronized(lock) {
        if (loadRecord() != record || loadSdkToken() != sdkToken) return null
        val gadget = loadOrCreateIdentity()
        beginRotation(record.pairing.refreshToken)
        gadget
    }

    fun applyRefreshSuccess(
        expectedPairingId: String, expectedRefreshHash: String, newAccess: String, newRefresh: String,
    ): Boolean = synchronized(lock) {
        if (!validCredential(newAccess) || !validCredential(newRefresh)) return false
        val record = matching(expectedPairingId, expectedRefreshHash) ?: return false
        save(record.copy(pairing = record.pairing.copy(
            accessToken = newAccess, refreshToken = newRefresh, accessTokenSavedAt = nowMs(),
        )))
        Files.deleteIfExists(rotation.toPath())
        true
    }

    fun applyRefreshUnauthorized(expectedPairingId: String, expectedRefreshHash: String): Boolean = synchronized(lock) {
        val record = matching(expectedPairingId, expectedRefreshHash) ?: return false
        save(record.copy(invalidated = true, invalidatedAtMs = nowMs()))
        Files.deleteIfExists(rotation.toPath())
        true
    }

    fun invalidatedWithin24h(): Boolean = synchronized(lock) {
        val record = loadRecord() ?: return false
        val confirmedAt = record.confirmedAtMs
        val now = nowMs()
        record.invalidated && confirmedAt > 0L && (now < confirmedAt || now - confirmedAt <= 86_400_000L)
    }

    fun unpair(): Unit = synchronized(lock) {
        try {
            baseDir.listFiles()?.forEach { Files.deleteIfExists(it.toPath()) }
        } finally {
            cipher.deleteKey()
        }
    }

    fun partnerState(): MusePartnerState = synchronized(lock) {
        val record = loadRecord()
        when {
            record == null && loadSdkToken() != null -> MusePartnerState.TOKEN_SAVED
            record == null -> MusePartnerState.UNREGISTERED
            record.invalidated -> MusePartnerState.INVALIDATED
            record.confirmed -> MusePartnerState.READY
            else -> MusePartnerState.PENDING_CONFIRM
        }
    }

    private fun matching(id: String, hash: String) = loadRecord()?.takeIf {
        !it.invalidated && it.pairing.pairingId == id && sha256Hex(it.pairing.refreshToken) == hash
    }

    private fun save(record: StoredPairingRecord) {
        val json = record.pairing.toJson()
            .put("vm_name", record.vmName)
            .put("confirmed", record.confirmed)
            .put("confirmed_at_ms", record.confirmedAtMs)
            .put("invalidated", record.invalidated)
            .put("invalidated_at_ms", record.invalidatedAtMs)
        writeEncrypted(pairingFile, json.toString())
    }

    private fun decrypt(file: File) = cipher.decrypt(file.readBytes()).toString(Charsets.UTF_8)

    private fun writeEncrypted(file: File, plain: String) {
        val blob = try {
            cipher.encrypt(plain.toByteArray())
        } catch (_: Exception) {
            throw IOException("Muse encryption failed")
        }
        writeAtomic(file, blob)
    }

    private fun writeAtomic(file: File, bytes: ByteArray) {
        Files.createDirectories(baseDir.toPath())
        val temp = Files.createTempFile(baseDir.toPath(), ".muse-", ".tmp")
        try {
            Files.write(temp, bytes)
            Files.move(temp, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        private val SDK_TOKEN = Regex("^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$")
        private val DIR_LOCKS = ConcurrentHashMap<String, Any>()

        internal fun lockFor(dir: File): Any {
            val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            return DIR_LOCKS.computeIfAbsent(key) { Any() }
        }

        fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
