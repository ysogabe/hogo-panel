package io.github.ysogabe.hogo.panel

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

@SuppressLint("SetTextI18n") // パネルと同じく日本語専用の画面。
class SettingsActivity : Activity() {
    private lateinit var prefs: PanelPrefs
    private lateinit var bridge: MuseSettingsBridge
    private lateinit var body: LinearLayout
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = SharedPrefsPanelPrefs(this)
        bridge = MuseSettingsBridgeHolder.current
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF18221E.toInt())
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        container.label("設定 — Muse 直結", 24f)
        container.button("パネルへ戻る") { finish() }
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        container.addView(ScrollView(this).apply { addView(body) })
        setContentView(container)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        bridge = MuseSettingsBridgeHolder.current
        attachBridgeListener()
        render(bridge.snapshot())
    }

    override fun onPause() {
        resumed = false
        bridge.stopPairing()
        bridge.setListener(null)
        if (prefs.voiceRoute == VoiceRoute.OFF) {
            MuseSettingsBridgeHolder.teardownIfOff()
            bridge = MuseSettingsBridgeHolder.current
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onPause()
    }

    private fun render(snapshot: MuseSettingsSnapshot) {
        val state = snapshot.partnerState
        val pairing = state == MusePartnerState.PAIRING
        val route = prefs.voiceRoute
        val keepScreenOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (pairing) window.addFlags(keepScreenOn) else window.clearFlags(keepScreenOn)

        body.removeAllViews()
        body.label("音声の経路")
        body.addView(LinearLayout(this).apply {
            button("off（無効）", route != VoiceRoute.OFF) { changeRoute(VoiceRoute.OFF) }
            button("muse（直結）", route != VoiceRoute.MUSE) { changeRoute(VoiceRoute.MUSE) }
        })
        if (prefs.autoDisabledAfterCrash) {
            body.label("起動時の異常終了が続いたため、音声を無効にしました。")
        }

        val stateLabel = when (state) {
            MusePartnerState.UNREGISTERED -> "未登録"
            MusePartnerState.TOKEN_SAVED -> "トークン保存済み"
            MusePartnerState.PAIRING -> "ペアリング受付中"
            MusePartnerState.PENDING_CONFIRM -> "相手の確認待ち"
            MusePartnerState.READY -> "接続準備完了"
            MusePartnerState.INVALIDATED -> "無効"
        }
        body.label("Muse の状態　$stateLabel")
        snapshot.tokenFingerprint?.let { body.label("トークン指紋　${it.take(8)}") }
        (snapshot.sdkTokenError ?: prefs.sdkTokenError)?.let { body.label(it) }
        snapshot.statusMessage?.let { body.label(it) }

        when (state) {
            MusePartnerState.PAIRING -> {
                snapshot.advName?.let { body.label("広告名　$it") }
                body.label("残り ${snapshot.remainingSeconds} 秒　接続機器 ${snapshot.connectedDeviceCount} 台")
                if (snapshot.connectedDeviceCount >= 2) body.label("複数の機器が接続しています。")
            }
            MusePartnerState.PENDING_CONFIRM -> {
                snapshot.vmName?.let {
                    val name = VoiceTextSanitizer.sanitizeVmName(it)
                    if (name.isNotEmpty()) body.label("VM 名　$name")
                }
                body.label("スマホの Muse アプリでもペアリングが完了したことを確認してください。")
                body.button("この相手でよい") { bridge.confirmPartner(); render(bridge.snapshot()) }
                body.button("違う") { bridge.rejectPartner(); render(bridge.snapshot()) }
            }
            MusePartnerState.INVALIDATED -> body.label(
                if (snapshot.invalidatedWithin24h) MuseText.INVALIDATED_24H else MuseText.INVALIDATED,
            )
            else -> Unit
        }

        body.button(
            "ペアリング開始",
            route == VoiceRoute.MUSE && (state == MusePartnerState.TOKEN_SAVED || state == MusePartnerState.INVALIDATED),
        ) {
            startPairingWithPermissions()
        }
        if (pairing) body.button("受付を停止") {
            bridge.stopPairing()
            render(bridge.snapshot())
        }
        body.button("接続テスト", route == VoiceRoute.MUSE && state == MusePartnerState.READY) {
            bridge.testConnection { _, message ->
                runOnUiThread {
                    if (resumed) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
        body.button("解除", state != MusePartnerState.UNREGISTERED) {
            AlertDialog.Builder(this)
                .setMessage("Muse とのペアリングを解除しますか？")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("解除") { _, _ ->
                    bridge.unpair()
                    render(bridge.snapshot())
                }
                .show()
        }
        body.label("debug ビルドと Wi-Fi ADB での運用は利用者の承認済みです。漏洩が疑われる場合は、Muse アプリで操作盤を削除し、SDK トークンを再発行してください。")
    }

    private fun changeRoute(route: VoiceRoute) {
        prefs.voiceRoute = route
        prefs.autoDisabledAfterCrash = false
        if (route == VoiceRoute.MUSE && bridge === NoOpMuseSettingsBridge) {
            bridge = MuseSettingsBridgeHolder.activate()
            attachBridgeListener()
        }
        bridge.onRouteChanged(route)
        render(bridge.snapshot())
    }

    private fun attachBridgeListener() {
        bridge.setListener { snapshot -> runOnUiThread { if (resumed) render(snapshot) } }
    }

    private fun startPairingWithPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val required = arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
            if (required.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
                requestPermissions(required, REQ_BLE_PERMS)
                return
            }
        }
        bridge.startPairing()
        render(bridge.snapshot())
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode != REQ_BLE_PERMS) return
        if (results.size == 2 && results.all { it == PackageManager.PERMISSION_GRANTED }) {
            bridge.startPairing()
            render(bridge.snapshot())
        } else Toast.makeText(this, "Bluetooth の許可が必要です。", Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val REQ_BLE_PERMS = 2001
    }

    private fun LinearLayout.label(value: String, size: Float = 16f) {
        addView(TextView(this@SettingsActivity).apply {
            text = value
            textSize = size
            setTextColor(0xFFF1FFF5.toInt())
        })
    }

    private fun LinearLayout.button(label: String, enabled: Boolean = true, action: () -> Unit) {
        addView(Button(this@SettingsActivity).apply {
            text = label
            isAllCaps = false
            isEnabled = enabled
            setOnClickListener { action() }
        })
    }
}
