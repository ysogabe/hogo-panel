package io.github.ysogabe.hogo.panel.muse

import io.github.ysogabe.hogo.panel.MusePartnerState
import io.github.ysogabe.hogo.panel.PanelPrefs
import io.github.ysogabe.hogo.panel.VoiceRoute
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class FakeMuseCipher(key: Byte = 1) : MuseCipher {
    private val secret = SecretKeySpec(ByteArray(32) { key }, "AES")
    var failEncrypt = false
    var deleted = false

    override fun encrypt(plain: ByteArray): ByteArray {
        check(!failEncrypt && !deleted)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        check(!deleted)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return cipher.doFinal(blob, 12, blob.size - 12)
    }

    override fun deleteKey() { deleted = true }
}

internal val stage3SdkToken = "mgst_" + "A".repeat(43)
internal fun stage3Pairing(savedAt: Long = 100L) = SavedPairing(
    "test-access-secret", "test-refresh-secret", "device", "", "", "", savedAt,
    "hint", "gadget-abcdef", pairingId = "pair-one",
)

class MuseStoreAndGuardTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun pendingTokenAlwaysRemoved() {
        val dir = temp.newFolder()
        val cipher = FakeMuseCipher()
        val store = MuseStore(dir, cipher)
        val pending = dir.resolve("sdk_token.in")
        var error: String? = "unset"
        assertFalse(store.importPendingSdkToken { fail("Missing input invoked callback") })
        pending.writeText("  $stage3SdkToken\n")
        assertTrue(store.importPendingSdkToken { error = it })
        assertNull(error)
        assertFalse(pending.exists())
        assertEquals(stage3SdkToken, store.loadSdkToken())
        assertEquals(MuseStore.sha256Hex(stage3SdkToken).take(8), store.sdkTokenFingerprint())
        assertFalse(dir.resolve("sdk_token.bin").readBytes().decodeToString().contains(stage3SdkToken))

        for (input in listOf("invalid", stage3SdkToken.padEnd(257))) {
            pending.writeText(input)
            assertFalse(store.importPendingSdkToken { error = it })
            assertNotNull(error)
            assertFalse(pending.exists())
        }

        val target = temp.newFile().apply { writeText(stage3SdkToken) }
        Files.createSymbolicLink(pending.toPath(), target.toPath())
        assertFalse(store.importPendingSdkToken { error = it })
        assertFalse(Files.isSymbolicLink(pending.toPath()))
        assertEquals(stage3SdkToken, target.readText())

        cipher.failEncrypt = true
        pending.writeText(stage3SdkToken)
        assertFalse(store.importPendingSdkToken { error = it })
        assertNotNull(error)
        assertFalse(pending.exists())
        assertEquals(stage3SdkToken, store.loadSdkToken())

        val pendingTemp = dir.resolve("sdk_token.in.tmp").apply { writeText("partial-secret") }
        assertFalse(store.importPendingSdkToken { fail("Temp-only cleanup invoked callback") })
        assertFalse(pendingTemp.exists())

        val nonEmptyDir = pending.apply { mkdirs() }
        nonEmptyDir.resolve("nested").writeText("junk")
        error = null
        assertFalse(store.importPendingSdkToken { error = it })
        assertNotNull(error)
        assertFalse(pending.exists())
    }

    @Test fun storesForSameDirectoryShareLock() {
        val dir = temp.newFolder()
        val a = MuseStore(dir, FakeMuseCipher())
        val b = MuseStore(dir.resolve(".").canonicalFile, FakeMuseCipher())
        assertSame(MuseStore.lockFor(dir), MuseStore.lockFor(dir.resolve(".").canonicalFile))
        a.saveNewPairing(stage3Pairing())
        assertNotNull(b.loadRecord())
    }

    @Test fun encryptedPairingRejectsCorruptionWrongKeyAndDisallowedHost() {
        val dir = temp.newFolder()
        val cipher = FakeMuseCipher()
        val store = MuseStore(dir, cipher)
        val pairing = stage3Pairing()
        store.saveNewPairing(pairing, " private-vm\n")
        val record = checkNotNull(store.loadRecord())
        assertEquals("private-vm", record.vmName)
        val file = dir.resolve("pairing.bin")
        for (secret in listOf(pairing.accessToken, pairing.refreshToken, record.vmName)) {
            assertFalse(record.toString().contains(secret))
            assertFalse(file.readBytes().decodeToString().contains(secret))
        }
        assertEquals(MusePartnerState.UNREGISTERED, MuseStore(dir, FakeMuseCipher(2)).partnerState())
        file.writeText("broken")
        assertNull(store.loadRecord())
        file.writeBytes(cipher.encrypt(pairing.copy(noiseHost = "untrusted.example").toJson().toString().toByteArray()))
        assertNull(store.loadRecord())
    }

    @Test fun confirmationRefreshAndUnpair() {
        val dir = temp.newFolder()
        val cipher = FakeMuseCipher()
        var now = 100L
        val store = MuseStore(dir, cipher) { now }
        val pairing = stage3Pairing()
        val id = pairing.pairingId
        val hash = MuseStore.sha256Hex(pairing.refreshToken)
        val originalIdentity = store.loadOrCreateIdentity()
        dir.resolve("sdk_token.in").writeText(stage3SdkToken)
        assertTrue(store.importPendingSdkToken {})
        store.saveNewPairing(pairing)
        assertEquals(MusePartnerState.PENDING_CONFIRM, store.partnerState())
        assertEquals(now, store.confirmPartner()?.confirmedAtMs)
        store.beginRotation(pairing.refreshToken)
        assertFalse(store.applyRefreshSuccess("wrong", hash, "next-access", "next-refresh"))
        assertFalse(store.applyRefreshSuccess(id, "wrong", "next-access", "next-refresh"))
        assertFalse(store.applyRefreshUnauthorized("wrong", hash))
        assertFalse(store.applyRefreshUnauthorized(id, "wrong"))
        assertTrue(store.applyRefreshSuccess(id, hash, "next-access", "next-refresh"))
        assertFalse(dir.resolve("rotation.json").exists())
        assertFalse(store.applyRefreshUnauthorized(id, hash))
        assertTrue(store.applyRefreshUnauthorized(id, MuseStore.sha256Hex("next-refresh")))
        assertTrue(store.invalidatedWithin24h())
        now += 86_400_001
        assertFalse(store.invalidatedWithin24h())
        now = 1L
        assertTrue(store.invalidatedWithin24h())
        store.rejectPartner()
        assertEquals(MusePartnerState.TOKEN_SAVED, store.partnerState())
        assertEquals(originalIdentity, store.loadOrCreateIdentity())
        store.unpair()
        assertTrue(dir.listFiles()!!.isEmpty())
        assertTrue(cipher.deleted)
    }

    @Test fun bluetoothRestoreRequiresReadbackAndPreservesBackup() {
        val prefs = object : PanelPrefs {
            override var voiceRoute = VoiceRoute.OFF
            override var btNameBackup: String? = null
            override var crashCount = 0
            override var autoDisabledAfterCrash = false
            override var sdkTokenError: String? = null
        }
        var name: String? = null
        var writes = 0
        var apply = true
        var success = true
        val guard = BtNameGuard(prefs, { name }) {
            writes++
            if (apply && success) name = it
            success
        }
        assertFalse(guard.prepareForPairing("MuseGadget1"))
        assertEquals(0, writes)
        name = "original"
        assertTrue(guard.prepareForPairing("MuseGadget1"))
        assertTrue(guard.prepareForPairing("MuseGadget2"))
        assertEquals("original", prefs.btNameBackup)
        apply = false
        assertFalse(guard.restoreIfNeeded())
        success = false
        assertFalse(guard.restoreIfNeeded())
        assertEquals("original", prefs.btNameBackup)
        apply = true
        success = true
        assertTrue(guard.restoreIfNeeded())
        assertEquals("original", name)
        assertNull(prefs.btNameBackup)
        prefs.btNameBackup = name
        val before = writes
        assertTrue(guard.restoreIfNeeded())
        assertEquals(before, writes)
    }
}
