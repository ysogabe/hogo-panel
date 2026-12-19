// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45), MIT License.
// Copyright (c) 2026 Atsushi Nakamura. Adapted for hogo-panel.
package io.github.ysogabe.hogo.panel.muse

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

@SuppressLint("MissingPermission")
class BleGattPairingServer(
    private val context: Context,
    private val store: MusePairingStore,
    private val version: String = MuseApi.APP_VERSION,
    private val onStatusUpdate: (String) -> Unit,
    private val onPairedSuccess: (SavedPairing) -> Unit,
    private val onClosed: (PairingEnd) -> Unit,
    private val changeName: (BluetoothAdapter, String) -> Boolean = { bt, name -> bt.setName(name) },
    private val restoreName: (BluetoothAdapter, String) -> Boolean = changeName,
    private val onPeerCountChanged: (Int) -> Unit = {},
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = btManager.adapter
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null
    private var savedAdapterName: String? = null

    @Volatile
    private var activeDevice: BluetoothDevice? = null

    @Volatile
    private var negotiatedMtu: Int = BleFraming.MAX_PACKET_BYTES + 3

    @Volatile
    private var notifying: Boolean = false

    @Volatile
    private var lastTxValue: ByteArray = ByteArray(0)

    private val state = BlePairingGate()
    private val setupNet = object : BleSetupNetwork {
        override fun isOnlineNow(): Boolean = runCatching {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val capabilities = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }.getOrDefault(false)

        override fun cachedOnline(): Boolean = isOnlineNow()
    }
    private var controller: BleSetupController? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var timeoutRunnable: Runnable? = null

    private fun mtu(): Int = negotiatedMtu

    private fun sendPacketsFor(generation: Long, packets: List<ByteArray>) {
        val srv = gattServer ?: return
        val dev = activeDevice ?: return
        val ch = txCharacteristic ?: return
        for ((idx, pkt) in packets.withIndex()) {
            if (idx > 0) {
                try {
                    Thread.sleep(BleFraming.CHUNK_STAGGER_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
            if (!state.canSend(generation)) return
            lastTxValue = pkt
            if (notifying) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        srv.notifyCharacteristicChanged(dev, ch, false, pkt)
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = pkt
                        @Suppress("DEPRECATION")
                        srv.notifyCharacteristicChanged(dev, ch, false)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    @Synchronized
    fun start(): GadgetIdentity {
        check(controller == null) { "Pairing already active" }
        val bt = adapter ?: error("Bluetoothアダプターが見つかりません")
        check(bt.isEnabled) { "Bluetooth を有効にしてください" }
        val generation = state.start()
        try {
            return startGatt(bt, generation)
        } catch (_: Exception) {
            stop(PairingEnd.START_FAILED)
            throw IllegalStateException("BLE ペアリングを開始できませんでした")
        }
    }

    private fun startGatt(bt: BluetoothAdapter, generation: Long): GadgetIdentity {
        var saved: SavedPairing? = null
        val successNotified = java.util.concurrent.atomic.AtomicBoolean(false)
        fun notifySavedOnce(record: SavedPairing) {
            if (successNotified.compareAndSet(false, true)) {
                mainHandler.post { onPairedSuccess(record) }
            }
        }
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                if (state.isActive(generation)) onStatusUpdate("BLEペアリング待機中")
            }

            override fun onStartFailure(errorCode: Int) {
                finish(generation, PairingEnd.START_FAILED)
            }
        }
        advertiseCallback = callback
        val adv = bt.bluetoothLeAdvertiser
            ?: throw IllegalStateException("この端末ではBLE Peripheralアドバタイズが利用できません")
        advertiser = adv

        val sdkToken = store.loadSdkToken()
        val identity = store.loadOrCreateIdentity()

        savedAdapterName = try { bt.name } catch (_: Exception) { null }
        if (savedAdapterName == null) {
            throw IllegalStateException("Bluetooth名を取得できませんでした")
        }
        val renamed = try { changeName(bt, identity.bleName) } catch (_: Exception) { false }
        if (!renamed) {
            throw IllegalStateException("Bluetooth名の変更に失敗しました")
        }

        val pairingSession = PairingSession(
            nodeId = identity.setupNodeId,
            deviceId = identity.deviceId,
            mac = identity.mac,
            firmwareVersion = version,
            sdkToken = sdkToken,
        )

        val ctrl = BleSetupController(
            pairing = pairingSession,
            identity = identity,
            version = version,
            transport = object : BleSetupTransport {
                override fun mtu() = this@BleGattPairingServer.mtu()
                override fun sendPackets(packets: List<ByteArray>) {
                    if (state.canSend(generation)) sendPacketsFor(generation, packets)
                }
                override fun disconnect(delayMs: Long) {
                    mainHandler.postDelayed({ finish(generation, PairingEnd.PROTOCOL_ERROR) }, delayMs)
                }
            },
            network = setupNet,
            onStatusLog = onStatusUpdate,
            provision = { creds, commit ->
                val (record, vmName) = verifyProvision(creds, identity.setupNodeId, sdkToken)
                check(commit {
                    state.save(generation) {
                        store.saveNewPairing(record, vmName)
                        saved = record
                    }
                }) { "Pairing closed before save" }
                runCatching { adv.stopAdvertising(callback) }
                saved?.let(::notifySavedOnce)
            },
            onComplete = {
                mainHandler.post {
                    synchronized(this) {
                        if (state.isComplete(generation)) {
                            stop(PairingEnd.COMPLETE)
                            saved?.let(::notifySavedOnce)
                        }
                    }
                }
            },
            onConfirmed = { state.confirm(generation) },
            onQueueOverflow = { finish(generation, PairingEnd.QUEUE_OVERFLOW) },
        )
        controller = ctrl

        var callbackServer: BluetoothGattServer? = null
        data class PeerSettings(
            var mtu: Int = BleFraming.MAX_PACKET_BYTES + 3,
            var notifying: Boolean = false,
        )
        val connectedAddresses = mutableSetOf<String>()
        val peers = mutableMapOf<String, PeerSettings>()
        fun peer(address: String): PeerSettings? = peers[address] ?: if (peers.size < 4) {
            PeerSettings().also { peers[address] = it }
        } else {
            null
        }
        fun currentPeerCount(): Int = if (activeDevice != null) 1 else connectedAddresses.size
        val gattCallback = object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                mainHandler.post {
                    synchronized(this@BleGattPairingServer) {
                        if (!state.isActive(generation)) return@post
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            stop(PairingEnd.START_FAILED)
                            return@post
                        }
                    }
                    Thread({
                        var matched = false
                        val deadline = System.currentTimeMillis() + 800L
                        while (state.isActive(generation)) {
                            val currentName = try { bt.name } catch (_: Exception) { null }
                            if (currentName == identity.bleName) {
                                matched = true
                                break
                            }
                            if (System.currentTimeMillis() >= deadline) break
                            try { Thread.sleep(50L) } catch (_: InterruptedException) { break }
                        }
                        mainHandler.post {
                            synchronized(this@BleGattPairingServer) {
                                if (!state.isActive(generation)) return@post
                                if (!matched) {
                                    stop(PairingEnd.START_FAILED)
                                    return@post
                                }
                                if (runCatching { startAdvertising(adv, callback) }.isFailure) {
                                    stop(PairingEnd.START_FAILED)
                                }
                            }
                        }
                    }, "muse-ble-name-wait").apply { isDaemon = true }.start()
                }
            }

            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                synchronized(this@BleGattPairingServer) {
                    if (!state.isCurrent(generation)) return
                    when (newState) {
                        BluetoothProfile.STATE_DISCONNECTED -> {
                            peers.remove(device.address)
                            if (connectedAddresses.remove(device.address)) {
                                publishPeerCount(generation, currentPeerCount())
                            }
                        }
                        BluetoothProfile.STATE_CONNECTED -> {
                            if (connectedAddresses.size < 16 && connectedAddresses.add(device.address)) {
                                publishPeerCount(generation, currentPeerCount())
                            }
                        }
                    }
                    if (newState == BluetoothProfile.STATE_DISCONNECTED &&
                        state.owns(generation, device.address)
                    ) {
                        val reason = state.disconnect(generation, device.address)
                        activeDevice = null
                        notifying = false
                        lastTxValue = ByteArray(0)
                        negotiatedMtu = BleFraming.MAX_PACKET_BYTES + 3
                        if (reason != null) stop(reason) else ctrl.onDisconnect()
                    }
                }
            }

            override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
                synchronized(this@BleGattPairingServer) {
                    if (state.owns(generation, device.address) || state.isUnbound(generation)) {
                        peer(device.address)?.mtu = mtu
                        if (state.owns(generation, device.address)) negotiatedMtu = mtu
                    }
                }
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) {
                synchronized(this@BleGattPairingServer) {
                    val allowed = state.owns(generation, device.address) && offset in 0..lastTxValue.size
                    callbackServer?.sendResponse(device, requestId,
                        if (allowed) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                        offset, if (allowed) lastTxValue.copyOfRange(offset, lastTxValue.size) else null)
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                synchronized(this@BleGattPairingServer) {
                    if (characteristic.uuid != UUID.fromString(BleSetupController.RX_UUID)) {
                        if (responseNeeded) callbackServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                        return
                    }
                    if (preparedWrite || offset != 0 || value == null) {
                        if (responseNeeded) callbackServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                        return
                    }
                    val decision = state.receive(generation, device.address)
                    val accepted = decision == BlePairingGate.Rx.ACCEPT
                    if (responseNeeded) callbackServer?.sendResponse(device, requestId,
                        if (accepted) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
                    if (decision == BlePairingGate.Rx.SECOND_DEVICE) stop(PairingEnd.SECOND_DEVICE)
                    if (accepted) {
                        activeDevice = device
                        val settings = peers[device.address] ?: PeerSettings()
                        notifying = settings.notifying
                        negotiatedMtu = settings.mtu
                        peers.keys.retainAll(setOf(device.address))
                        publishPeerCount(generation, 1)
                        ctrl.onWrite(value)
                    }
                }
            }

            override fun onDescriptorReadRequest(
                device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor,
            ) {
                synchronized(this@BleGattPairingServer) {
                    val allowed = state.owns(generation, device.address)
                    val bytes = if (notifying) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                    callbackServer?.sendResponse(device, requestId,
                        if (allowed) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                        0, if (allowed) bytes else null)
                }
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
            ) {
                synchronized(this@BleGattPairingServer) {
                    val enabled = value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true
                    val disabled = value?.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) == true
                    val address = device.address
                    val owns = state.owns(generation, address)
                    val pending = state.isUnbound(generation) && (address in peers || peers.size < 4)
                    val allowed = (owns || pending) && !preparedWrite && offset == 0 &&
                        (enabled || disabled) && descriptor.uuid == UUID.fromString(BleSetupController.CCCD_UUID)
                    if (allowed) {
                        peer(address)?.notifying = enabled
                        if (owns) notifying = enabled
                    }
                    if (responseNeeded) callbackServer?.sendResponse(device, requestId,
                        if (allowed) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
                }
            }
        }

        val srv = btManager.openGattServer(context, gattCallback)
            ?: throw IllegalStateException("GATTサーバーの起動に失敗しました")
        callbackServer = srv
        gattServer = srv

        val service = BluetoothGattService(
            UUID.fromString(BleSetupController.SERVICE_UUID),
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        val rxChar = BluetoothGattCharacteristic(
            UUID.fromString(BleSetupController.RX_UUID),
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val txChar = BluetoothGattCharacteristic(
            UUID.fromString(BleSetupController.TX_UUID),
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        val cccd = BluetoothGattDescriptor(
            UUID.fromString(BleSetupController.CCCD_UUID),
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        txChar.addDescriptor(cccd)
        service.addCharacteristic(rxChar)
        service.addCharacteristic(txChar)
        txCharacteristic = txChar
        check(srv.addService(service)) { "GATT service setup failed" }
        val timeout = Runnable { finish(generation, PairingEnd.TIMEOUT) }
        timeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 180_000L)
        return identity
    }

    private fun startAdvertising(adv: BluetoothLeAdvertiser, callback: AdvertiseCallback) {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(180_000)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()

        // Split LocalName + ManufacturerData (26 bytes) and 128-bit Service UUID (18 bytes) across
        // AdvertiseData and ScanResponse so neither exceeds the 31-byte BLE legacy packet limit!
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(BleSetupController.PAIRED_FLAG_COMPANY_ID, byteArrayOf(0x00))
            .build()

        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid.fromString(BleSetupController.SERVICE_UUID))
            .build()

        adv.startAdvertising(settings, advData, scanResp, callback)
    }

    private fun verifyProvision(
        creds: BleProvisionCredentials,
        setupNodeId: String,
        sdkToken: String?,
    ): Pair<SavedPairing, String> {
        val apiUrl = creds.apiUrl.takeIf { it.startsWith("https://") } ?: ""
        val apiUrlV2 = creds.apiUrlV2.takeIf { it.startsWith("https://") } ?: ""
        val (vms, _) = MuseApi.fetchVmsWithStatus(creds.accessToken, ServerHosts.apiRoot(apiUrlV2.ifEmpty { apiUrl }))
        val vm = MuseApi.selectVm(vms, creds.preferredVmId) ?: throw ProvisionFailedException("auth_failed")
        return SavedPairing(
            accessToken = creds.accessToken,
            refreshToken = creds.refreshToken,
            tokenType = "device",
            apiUrl = apiUrl,
            apiUrlV2 = apiUrlV2,
            noiseHost = creds.noiseHost,
            accessTokenSavedAt = System.currentTimeMillis(),
            sdkTokenHint = if (sdkToken.isNullOrEmpty()) "none" else "configured",
            nodeId = setupNodeId,
            preferredVmId = creds.preferredVmId,
        ) to vm.vmName
    }

    @Synchronized
    private fun finish(generation: Long, reason: PairingEnd) {
        if (state.isCurrent(generation) && !state.isComplete(generation)) stop(reason)
    }

    private fun publishPeerCount(generation: Long, count: Int) {
        mainHandler.post { if (state.isCurrent(generation)) onPeerCountChanged(count) }
    }

    @Synchronized
    fun stop(reason: PairingEnd = PairingEnd.STOPPED) {
        state.stop()
        if (Looper.myLooper() == mainHandler.looper) onPeerCountChanged(0)
        else mainHandler.post { onPeerCountChanged(0) }
        timeoutRunnable?.let(mainHandler::removeCallbacks)
        timeoutRunnable = null
        val callback = advertiseCallback
        advertiseCallback = null
        if (callback != null) runCatching { advertiser?.stopAdvertising(callback) }
        advertiser = null
        val server = gattServer
        gattServer = null
        txCharacteristic = null
        runCatching { server?.close() }
        val previous = controller
        controller = null
        previous?.close()
        activeDevice = null
        notifying = false
        lastTxValue = ByteArray(0)
        negotiatedMtu = BleFraming.MAX_PACKET_BYTES + 3
        savedAdapterName?.let { original -> adapter?.let { runCatching { restoreName(it, original) } } }
        savedAdapterName = null
        if (previous != null) onClosed(reason)
    }
}
