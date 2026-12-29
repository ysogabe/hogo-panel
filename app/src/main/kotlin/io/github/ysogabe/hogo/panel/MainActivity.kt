package io.github.ysogabe.hogo.panel

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import io.github.ysogabe.hogo.panel.muse.MuseRuntimeController
import io.github.ysogabe.hogo.panel.muse.bluetoothNameGuard
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * 通常はホーム、3 分の無操作か時計ボタンで時計。全画面で照度センサーに合わせた輝度。
 * 接続設定（`files/api-config.json`。`adb shell run-as` で置く）が無ければ、架空データだけの操作モック（通信しない）。
 * あれば API モードで、debug ビルドだけが 127.0.0.1 の Mock API から投薬予定を取る。
 */
class MainActivity : Activity() {
    private lateinit var prefs: PanelPrefs
    private val handler = Handler(Looper.getMainLooper())
    private val markStable = Runnable { MuseCrashGuard.markStable(prefs) }
    private lateinit var root: PanelRoot

    private var muse: MuseRuntimeController? = null
    private var activityResumed = false
    private var pendingMicPermissionRequest = false
    private var pendingRecordPermissionResult: Boolean? = null
    private val activateMuse: () -> MuseSettingsBridge = ::ensureMuseRuntime
    private val deactivateMuse: () -> Unit = ::teardownMuseRuntime

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = SharedPrefsPanelPrefs(this)
        val museAllowed = MuseCrashGuard.onAppStart(prefs)
        root = PanelRoot(this, ApiConfig.load(filesDir), prefs) { level -> applyBrightness(level) }
        MuseSettingsBridgeHolder.activator = activateMuse
        MuseSettingsBridgeHolder.deactivator = deactivateMuse
        if (museAllowed && !prefs.autoDisabledAfterCrash) {
            ensureMuseRuntime()
            handler.postDelayed(markStable, MuseCrashGuard.STABLE_WINDOW_MS)
        }
        if (muse == null) {
            runOffMaintenance()
        }
        setContentView(root)
        hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        hideSystemBars()
        root.resume()
        if (prefs.voiceRoute == VoiceRoute.MUSE && !prefs.autoDisabledAfterCrash) {
            ensureMuseRuntime()
            muse?.onPanelResume()
            pendingRecordPermissionResult?.let { granted ->
                pendingRecordPermissionResult = null
                muse?.onRecordPermissionResult(granted)
            }
        } else {
            teardownMuseRuntime()
            runOffMaintenance()
            root.setMicVisible(false)
        }
    }

    override fun onPause() {
        activityResumed = false
        handler.removeCallbacks(markStable)
        MuseCrashGuard.onCleanPause(prefs)
        muse?.onPanelPause()
        root.pause()
        super.onPause()
    }

    override fun onDestroy() {
        if (MuseSettingsBridgeHolder.activator === activateMuse) MuseSettingsBridgeHolder.activator = null
        if (MuseSettingsBridgeHolder.deactivator === deactivateMuse) MuseSettingsBridgeHolder.deactivator = null
        root.voiceCallbacks = null
        // Keep shared MuseStore/MuseTokenKeeper intact across Activity recreation while route is muse.
        muse?.detachPanel()
        muse = null
        super.onDestroy()
    }

    private fun ensureMuseRuntime(): MuseSettingsBridge = runCatching {
        if (prefs.voiceRoute != VoiceRoute.MUSE || prefs.autoDisabledAfterCrash) return NoOpMuseSettingsBridge
        muse ?: MuseRuntimeController.acquireShared(applicationContext, prefs).also { runtime ->
            muse = runtime
            runtime.attachPanel(root::applyVoiceState, root::setMicVisible)
            root.voiceCallbacks = object : PanelVoiceCallbacks {
                override fun onMicTapped() = runtime.onMicTapped(
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
                ) {
                    pendingMicPermissionRequest = true
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
                }
                override fun onVoiceOverlayTapped() = runtime.onVoiceOverlayTapped()
                override fun onVoiceEndTapped() = runtime.onVoiceEndTapped()
                override fun onVoiceStopRequired() = runtime.onVoiceStopRequired()
                override fun onNoticeDrawn(token: Long) = runtime.onNoticeDrawn(token)
            }
            MuseSettingsBridgeHolder.current = runtime
        }
    }.getOrDefault(NoOpMuseSettingsBridge)

    private fun teardownMuseRuntime() {
        pendingMicPermissionRequest = false
        pendingRecordPermissionResult = null
        val hadRuntime = muse != null
        muse?.detachPanel()
        muse = null
        root.voiceCallbacks = null
        MuseSettingsBridgeHolder.current = NoOpMuseSettingsBridge
        if (hadRuntime || prefs.voiceRoute == VoiceRoute.OFF || prefs.autoDisabledAfterCrash) {
            MuseRuntimeController.shutdownShared()
        }
    }

    /** Plain file/BT cleanup without instantiating MuseRuntimeController/MuseStore when off. */
    private fun runOffMaintenance() {
        deletePendingSdkTokenFiles(filesDir)
        if (prefs.btNameBackup != null) {
            runCatching { bluetoothNameGuard(applicationContext, prefs).restoreIfNeeded() }
        }
    }

    private fun deletePendingSdkTokenFiles(filesDir: File) {
        val museDir = File(filesDir, "muse")
        for (name in listOf("sdk_token.in", "sdk_token.in.tmp")) {
            runCatching {
                val file = File(museDir, name)
                val path = file.toPath()
                if (Files.isSymbolicLink(path) || !Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(path)
                } else {
                    file.deleteRecursively()
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode != REQ_RECORD_AUDIO || !pendingMicPermissionRequest) return
        pendingMicPermissionRequest = false
        val granted = results.firstOrNull() == PackageManager.PERMISSION_GRANTED
        if (activityResumed) {
            muse?.onRecordPermissionResult(granted)
        } else {
            pendingRecordPermissionResult = granted
        }
    }

    private companion object {
        const val REQ_RECORD_AUDIO = 2002
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!root.handleBack()) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    /** アプリのウィンドウ輝度。null は端末の明るさ設定に戻す。同じ値では更新しない。 */
    private fun applyBrightness(level: Float?) {
        val target = level ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (window.attributes.screenBrightness == target) return
        window.attributes = window.attributes.also { it.screenBrightness = target }
    }

    private fun hideSystemBars() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
