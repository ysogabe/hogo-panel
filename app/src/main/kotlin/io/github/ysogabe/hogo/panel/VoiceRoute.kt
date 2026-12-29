package io.github.ysogabe.hogo.panel

import android.annotation.SuppressLint
import android.content.Context

enum class VoiceRoute {
    OFF, MUSE;

    fun toStored(): String = if (this == MUSE) "muse" else "off"

    companion object {
        fun fromStored(raw: String?): VoiceRoute = if (raw == "muse") MUSE else OFF
    }
}

interface PanelPrefs {
    var voiceRoute: VoiceRoute
    var btNameBackup: String?
    var crashCount: Int
    var autoDisabledAfterCrash: Boolean
    var sdkTokenError: String?
}

@SuppressLint("ApplySharedPref") // 強制終了・クラッシュ退避・BT名復元の直前に同期永続化するため commit() を使う。
class SharedPrefsPanelPrefs(context: Context) : PanelPrefs {
    private val store = context.getSharedPreferences("hogo_panel", Context.MODE_PRIVATE)

    override var voiceRoute: VoiceRoute
        get() = VoiceRoute.fromStored(store.getString(KEY_VOICE_ROUTE, null))
        set(value) { store.edit().putString(KEY_VOICE_ROUTE, value.toStored()).commit() }

    override var btNameBackup: String?
        get() = store.getString(KEY_BT_NAME_BACKUP, null)
        set(value) { store.edit().putString(KEY_BT_NAME_BACKUP, value).commit() }

    override var crashCount: Int
        get() = store.getInt(KEY_CRASH_COUNT, 0)
        set(value) { store.edit().putInt(KEY_CRASH_COUNT, value).commit() }

    override var autoDisabledAfterCrash: Boolean
        get() = store.getBoolean(KEY_AUTO_DISABLED_AFTER_CRASH, false)
        set(value) { store.edit().putBoolean(KEY_AUTO_DISABLED_AFTER_CRASH, value).commit() }

    override var sdkTokenError: String?
        get() = store.getString(KEY_SDK_TOKEN_ERROR, null)
        set(value) { store.edit().putString(KEY_SDK_TOKEN_ERROR, value).apply() }

    companion object {
        const val KEY_VOICE_ROUTE = "voice_route"
        const val KEY_BT_NAME_BACKUP = "muse_bt_name_backup"
        const val KEY_CRASH_COUNT = "crash_count"
        const val KEY_AUTO_DISABLED_AFTER_CRASH = "auto_disabled_after_crash"
        const val KEY_SDK_TOKEN_ERROR = "sdk_token_error"
    }
}
