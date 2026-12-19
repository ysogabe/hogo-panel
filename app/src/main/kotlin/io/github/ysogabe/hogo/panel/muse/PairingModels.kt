// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45), MIT License.
// Copyright (c) 2026 Atsushi Nakamura. Adapted for hogo-panel.
package io.github.ysogabe.hogo.panel.muse

import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

data class GadgetIdentity(
    val mac: String,
    val pairedNodeId: String? = null,
) {
    val suffix: String
        get() = mac.replace(":", "").takeLast(6)

    val setupNodeId: String
        get() = "gadget-$suffix"

    val nodeId: String
        get() = pairedNodeId ?: setupNodeId

    val deviceId: String
        get() = "hatch-link:$mac"

    val bleName: String
        get() = "MuseGadget${suffix.uppercase()}"

    companion object {
        private val MAC_RE = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")
        val NODE_ID_RE = Regex("^[a-z]+-[0-9a-f]{6}$")

        fun isValidMac(mac: String): Boolean = MAC_RE.matches(mac)

        fun generateMac(random: SecureRandom = SecureRandom()): String {
            val octets = ByteArray(6)
            random.nextBytes(octets)
            octets[0] = ((octets[0].toInt() and 0xFC) or 0x02).toByte() // unicast, locally administered
            return octets.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
        }
    }
}

data class SavedPairing(
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String,
    val apiUrl: String,
    val apiUrlV2: String,
    val noiseHost: String,
    val accessTokenSavedAt: Long,
    val sdkTokenHint: String,
    val nodeId: String,
    val preferredVmId: String = "",
    val pairingId: String = "",
) {
    override fun toString() = "SavedPairing([redacted])"

    fun toJson(): JSONObject = JSONObject().apply {
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("token_type", tokenType)
        put("api_url", apiUrl)
        put("api_url_v2", apiUrlV2)
        put("noise_host", noiseHost)
        put("access_token_saved_at", accessTokenSavedAt)
        put("sdk_token_hint", sdkTokenHint)
        put("node_id", nodeId)
        if (preferredVmId.isNotEmpty()) put("preferred_vm_id", preferredVmId)
        if (pairingId.isNotEmpty()) put("pairing_id", pairingId)
    }

    fun ownerKey(): String {
        if (pairingId.isNotEmpty()) return pairingId
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(refreshToken.toByteArray(Charsets.UTF_8))
        return "legacy:" + digest.take(16).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    companion object {
        fun fromJson(obj: JSONObject): SavedPairing? {
            val access = obj.optStringSafe("access_token")
            val refresh = obj.optStringSafe("refresh_token")
            val nodeId = obj.optStringSafe("node_id").trim()
            val apiUrl = obj.optStringSafe("api_url")
            val apiUrlV2 = obj.optStringSafe("api_url_v2")
            val noiseHost = obj.optStringSafe("noise_host")
            val preferredVmId = obj.optStringSafe("preferred_vm_id")
            if (!validCredential(access) || !validCredential(refresh) ||
                !ServerHosts.apiAllowed(apiUrl) ||
                !ServerHosts.apiAllowed(apiUrlV2) ||
                !ServerHosts.noiseAllowed(noiseHost) ||
                !validVmId(preferredVmId, optional = true) || !GadgetIdentity.NODE_ID_RE.matches(nodeId)) {
                return null
            }
            return SavedPairing(
                accessToken = access,
                refreshToken = refresh,
                tokenType = obj.optStringSafe("token_type").ifEmpty { "device" },
                apiUrl = apiUrl,
                apiUrlV2 = apiUrlV2,
                noiseHost = noiseHost,
                accessTokenSavedAt = obj.optLong("access_token_saved_at", 0L),
                sdkTokenHint = obj.optStringSafe("sdk_token_hint").ifEmpty { "none" },
                nodeId = nodeId,
                preferredVmId = preferredVmId,
                pairingId = obj.optStringSafe("pairing_id"),
            )
        }
    }
}


interface MusePairingStore {
    fun loadSdkToken(): String?
    fun loadOrCreateIdentity(): GadgetIdentity
    fun saveNewPairing(pairing: SavedPairing, vmName: String = "")
}

internal fun validCredential(value: String): Boolean =
    value.length in 1..8192 && value.all { it in '!'..'~' }

internal fun validVmId(value: String, optional: Boolean = false): Boolean =
    (optional && value.isEmpty()) || (value.length in 1..64 && value.all { it in '!'..'~' })

internal fun parseMuseJson(input: String): JSONObject = try {
    JSONObject(input)
} catch (_: org.json.JSONException) {
    MuseLog.invalidJson(input.length)
    throw IllegalArgumentException("Invalid Muse JSON")
}

object MuseLog {
    @Volatile var sink: ((level: String, msg: String) -> Unit)? = null

    internal fun invalidJson(characters: Int) {
        runCatching { sink?.invoke("warn", "Invalid Muse JSON ($characters characters)") }
    }
}
