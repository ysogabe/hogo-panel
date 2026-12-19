package io.github.ysogabe.hogo.panel.muse

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import io.github.ysogabe.hogo.panel.PanelPrefs

class BtNameGuard(
    private val prefs: PanelPrefs,
    private val readName: () -> String?,
    private val writeName: (String) -> Boolean,
) {
    @Synchronized
    fun prepareForPairing(advertisingName: String): Boolean = runCatching {
        val current = readName() ?: return false
        if (prefs.btNameBackup == null) prefs.btNameBackup = current
        writeName(advertisingName)
    }.getOrDefault(false)

    @Synchronized
    fun restoreIfNeeded(): Boolean = runCatching {
        val backup = prefs.btNameBackup ?: return true
        if (readName() != backup && (!writeName(backup) || readName() != backup)) return false
        prefs.btNameBackup = null
        true
    }.getOrDefault(false)
}


@SuppressLint("MissingPermission")
internal fun bluetoothNameGuard(context: Context, prefs: PanelPrefs): BtNameGuard {
    val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    return BtNameGuard(prefs, { adapter?.name }, { adapter?.setName(it) == true })
}
