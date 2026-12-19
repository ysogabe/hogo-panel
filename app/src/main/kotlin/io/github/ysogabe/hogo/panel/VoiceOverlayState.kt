package io.github.ysogabe.hogo.panel

enum class VoicePhase { IDLE, NOTICE_WAIT, CONNECTING, LISTENING, WAITING, REPLYING, ERROR }

class VoiceOverlayState(
    val phase: VoicePhase = VoicePhase.IDLE,
    val userText: String = "",
    val replyText: String = "",
    val errorText: String? = null,
    val noticeToken: Long = 0L,
) {
    val active: Boolean get() = phase != VoicePhase.IDLE

    override fun toString(): String = "VoiceOverlayState(phase=$phase, active=$active)"
}

object VoiceTextSanitizer {
    const val MAX_USER_CHARS = 300
    const val MAX_REPLY_CHARS = 2000

    fun sanitize(raw: String, maxCodePoints: Int): String = buildString {
        var index = 0
        var count = 0
        while (index < raw.length && count < maxCodePoints) {
            val point = raw.codePointAt(index)
            index += Character.charCount(point)
            when (Character.getType(point)) {
                Character.CONTROL.toInt(),
                Character.FORMAT.toInt(),
                Character.SURROGATE.toInt(),
                Character.LINE_SEPARATOR.toInt(),
                Character.PARAGRAPH_SEPARATOR.toInt(),
                Character.PRIVATE_USE.toInt(),
                Character.UNASSIGNED.toInt(),
                -> continue
            }
            appendCodePoint(point)
            count++
        }
    }

    fun sanitizeVmName(raw: String): String = sanitize(raw, 40).trim()
}

object MuseText {
    const val CLOUD_NOTICE = "音声は Meta のクラウドへ送信されます"
    const val UNREGISTERED = "Muse が未登録です。"
    const val PENDING_CONFIRM = "設定で接続相手を確認してください。"
    const val INVALIDATED = "Muse との接続が無効です。再ペアリングしてください。"
    const val INVALIDATED_24H = "確認後24時間以内に接続が無効になりました。再ペアリングしてください。"
    const val OFF = "音声は無効です。"
    const val CONNECTION_FAILED = "Muse に接続できませんでした。"
    const val TIMEOUT = "接続がタイムアウトしました。"
    const val MIC_UNAVAILABLE = "マイクを使えません。"
    const val DISCONNECTED = "Muse との接続が切れました。"
    const val END = "終了"

    fun errorLabel(text: String?): String = when (text) {
        UNREGISTERED, PENDING_CONFIRM, INVALIDATED, INVALIDATED_24H,
        OFF, CONNECTION_FAILED, TIMEOUT, MIC_UNAVAILABLE, DISCONNECTED -> text
        else -> CONNECTION_FAILED
    }

    fun phaseLabel(phase: VoicePhase): String = when (phase) {
        VoicePhase.IDLE -> "待機"
        VoicePhase.NOTICE_WAIT -> "送信先の案内"
        VoicePhase.CONNECTING -> "接続中"
        VoicePhase.LISTENING -> "聞き取り中"
        VoicePhase.WAITING -> "返答待ち"
        VoicePhase.REPLYING -> "返答中"
        VoicePhase.ERROR -> "エラー"
    }
}
