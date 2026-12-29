package io.github.ysogabe.hogo.panel

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.view.WindowInsetsController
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
    private var lastRenderKey: String? = null
    private var countdownLabel: TextView? = null
    private var multiDeviceLabel: TextView? = null
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = SharedPrefsPanelPrefs(this)
        bridge = MuseSettingsBridgeHolder.current
        val pad = dp(12)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF18221E.toInt())
            setPadding(pad, pad, pad, pad)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(this@SettingsActivity).apply {
                text = "設定 — Muse 直結"
                textSize = 20f
                setTextColor(0xFFF1FFF5.toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            button("パネルへ戻る") { finish() }
        }
        container.addView(header)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        container.addView(ScrollView(this).apply { addView(body) })
        setContentView(container)
        hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        hideSystemBars()
        bridge = MuseSettingsBridgeHolder.current
        lastRenderKey = null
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

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun render(snapshot: MuseSettingsSnapshot) {
        val state = snapshot.partnerState
        val pairing = state == MusePartnerState.PAIRING
        val route = prefs.voiceRoute
        val keepScreenOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (pairing) window.addFlags(keepScreenOn) else window.clearFlags(keepScreenOn)

        val countdownText = "残り ${snapshot.remainingSeconds} 秒　接続機器 ${snapshot.connectedDeviceCount} 台"
        val renderKey = listOf(
            route, state, prefs.autoDisabledAfterCrash, snapshot.tokenFingerprint,
            snapshot.sdkTokenError ?: prefs.sdkTokenError, snapshot.statusMessage,
            snapshot.advName, snapshot.vmName, snapshot.invalidatedWithin24h,
            snapshot.connectedDeviceCount >= 2,
        ).joinToString("|")

        // カウントダウン秒数だけの更新では View を再構築せず、スクロールやタップ操作を維持する。
        if (pairing && renderKey == lastRenderKey && countdownLabel != null) {
            countdownLabel?.text = countdownText
            return
        }
        lastRenderKey = renderKey
        countdownLabel = null
        multiDeviceLabel = null

        body.removeAllViews()
        val routeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(this@SettingsActivity).apply {
                text = "音声の経路　"
                textSize = 15f
                setTextColor(0xFFF1FFF5.toInt())
            })
            button("off（無効）", route != VoiceRoute.OFF) { changeRoute(VoiceRoute.OFF) }
            button("muse（直結）", route != VoiceRoute.MUSE) { changeRoute(VoiceRoute.MUSE) }
        }
        body.addView(routeRow)
        if (prefs.autoDisabledAfterCrash) {
            body.label("起動時の異常終了が続いたため、音声を無効にしました。", 14f)
        }

        val stateLabel = when (state) {
            MusePartnerState.UNREGISTERED -> "未登録"
            MusePartnerState.TOKEN_SAVED -> "トークン保存済み"
            MusePartnerState.PAIRING -> "ペアリング受付中"
            MusePartnerState.PENDING_CONFIRM -> "相手の確認待ち"
            MusePartnerState.READY -> "接続準備完了"
            MusePartnerState.INVALIDATED -> "無効"
        }
        val statusParts = buildList {
            add("Muse の状態　$stateLabel")
            snapshot.tokenFingerprint?.let { add("トークン指紋　${it.take(8)}") }
        }.joinToString("　/　")
        body.label(statusParts, 15f)
        (snapshot.sdkTokenError ?: prefs.sdkTokenError)?.let { body.label(it, 14f) }
        snapshot.statusMessage?.let { body.label(it, 14f) }

        when (state) {
            MusePartnerState.PAIRING -> {
                val info = buildList {
                    snapshot.advName?.let { add("広告名　$it") }
                }.joinToString("　")
                if (info.isNotEmpty()) body.label(info, 15f)
                countdownLabel = body.label(countdownText, 15f)
                if (snapshot.connectedDeviceCount >= 2) {
                    multiDeviceLabel = body.label("複数の機器が接続しています。", 14f)
                }
            }
            MusePartnerState.PENDING_CONFIRM -> {
                snapshot.vmName?.let {
                    val name = VoiceTextSanitizer.sanitizeVmName(it)
                    if (name.isNotEmpty()) body.label("VM 名　$name", 15f)
                }
                body.label("スマホの Muse アプリでもペアリングが完了したことを確認してください。", 14f)
                body.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    button("この相手でよい") { bridge.confirmPartner(); render(bridge.snapshot()) }
                    button("違う") { bridge.rejectPartner(); render(bridge.snapshot()) }
                })
            }
            MusePartnerState.INVALIDATED -> body.label(
                if (snapshot.invalidatedWithin24h) MuseText.INVALIDATED_24H else MuseText.INVALIDATED,
                14f,
            )
            else -> Unit
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            button(
                "ペアリング開始",
                route == VoiceRoute.MUSE && (state == MusePartnerState.TOKEN_SAVED || state == MusePartnerState.INVALIDATED),
                weight = 1f,
            ) {
                startPairingWithPermissions()
            }
            if (pairing) {
                button("受付を停止", weight = 1f) {
                    bridge.stopPairing()
                    render(bridge.snapshot())
                }
            }
            button("接続テスト", route == VoiceRoute.MUSE && state == MusePartnerState.READY, weight = 1f) {
                bridge.testConnection { _, message ->
                    runOnUiThread {
                        if (resumed) Toast.makeText(this@SettingsActivity, message, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            button("解除", state != MusePartnerState.UNREGISTERED, weight = 1f) {
                AlertDialog.Builder(this@SettingsActivity)
                    .setMessage("Muse とのペアリングを解除しますか？")
                    .setNegativeButton("キャンセル", null)
                    .setPositiveButton("解除") { _, _ ->
                        bridge.unpair()
                        render(bridge.snapshot())
                    }
                    .show()
            }
        }
        body.addView(actions)
        body.label(
            "debug ビルドと Wi-Fi ADB での運用は利用者の承認済みです。漏洩が疑われる場合は、Muse アプリで操作盤を削除し、SDK トークンを再発行してください。",
            13f,
        )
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

    private fun hideSystemBars() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val REQ_BLE_PERMS = 2001
    }

    private fun LinearLayout.label(value: String, size: Float = 15f): TextView =
        TextView(this@SettingsActivity).apply {
            text = value
            textSize = size
            setTextColor(0xFFF1FFF5.toInt())
            setPadding(0, dp(3), 0, dp(3))
        }.also(::addView)

    private fun LinearLayout.button(
        label: String,
        enabled: Boolean = true,
        weight: Float = 0f,
        action: () -> Unit,
    ) {
        addView(Button(this@SettingsActivity).apply {
            text = label
            isAllCaps = false
            isEnabled = enabled
            if (weight > 0f) {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
            }
            setOnClickListener { action() }
        })
    }
}
