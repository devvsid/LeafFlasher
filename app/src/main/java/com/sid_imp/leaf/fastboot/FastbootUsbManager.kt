package com.sid_imp.leaf.fastboot

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.mtp.MtpDevice
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

class FastbootUsbManager(private val context: Context) {

    companion object {
        private const val TAG = "LeafUsbManager"
        const val ACTION_USB_PERMISSION = "com.sid_imp.leaf.USB_PERMISSION"
        private const val PERMISSION_COOLDOWN_MS = 15000L
        private const val PERMISSION_REQUEST_DEDUPE_MS = 4000L
        private const val RETRY_COOLDOWN_MS = 2500L
        private const val FASTBOOT_HANDSHAKE_ATTEMPTS = 3

        private val MTK_NON_FASTBOOT_PIDS = setOf(
            0x0003, // MediaTek BootROM (BROM)
            0x2000, // MediaTek Preloader USB VCOM
            0x2001, // MediaTek Preloader
            0x2006, // MediaTek DA Composite
            0x2007, // MediaTek DA
            0x200A, // MediaTek Preloader/VCOM
            0x20FF  // MediaTek Service/Meta
        )

        /**
         * Strictly matches Google AOSP Bootloader & Userspace Fastbootd interfaces only
         * (Class 255 / Subclass 66 / Protocol 3) and rejects ADB (protocol 1), MediaTek BROM,
         * and MediaTek Preloader devices.
         */
        fun isStrictFastbootInterface(
            vendorId: Int,
            productId: Int,
            intfClass: Int,
            intfSubclass: Int,
            intfProtocol: Int
        ): Boolean {
            if (vendorId == 0x0E8D && productId in MTK_NON_FASTBOOT_PIDS) {
                return false
            }
            return intfClass == FastbootConstants.USB_CLASS_VENDOR_SPECIFIC &&
                intfSubclass == FastbootConstants.USB_SUBCLASS_FASTBOOT &&
                intfProtocol == FastbootConstants.USB_PROTOCOL_FASTBOOT
        }

        /**
         * Strictly matches Android ADB / Recovery / Recovery ADB Sideload interfaces
         * (Class 255 / Subclass 66 / Protocol 1), excluding MediaTek BROM/Preloader devices.
         */
        fun isStrictAdbInterface(
            vendorId: Int,
            productId: Int,
            intfClass: Int,
            intfSubclass: Int,
            intfProtocol: Int
        ): Boolean {
            if (vendorId == 0x0E8D && productId in MTK_NON_FASTBOOT_PIDS) {
                return false
            }
            return intfClass == FastbootConstants.USB_CLASS_VENDOR_SPECIFIC &&
                intfSubclass == FastbootConstants.USB_SUBCLASS_FASTBOOT &&
                intfProtocol == FastbootConstants.USB_PROTOCOL_ADB
        }
    }

    private data class UsbInterfaceMatch(
        val usbInterface: UsbInterface,
        val inEndpoint: UsbEndpoint,
        val outEndpoint: UsbEndpoint,
        val configurationToSelect: UsbConfiguration? = null
    )

    private val usbManager: UsbManager =
        context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val packageUsbPermissionAction = "${context.packageName}.USB_PERMISSION"

    private val _deviceFlow = MutableStateFlow<FastbootDevice?>(null)
    val deviceFlow: StateFlow<FastbootDevice?> = _deviceFlow.asStateFlow()

    private val _adbDeviceFlow = MutableStateFlow<AdbUsbDevice?>(null)
    val adbDeviceFlow: StateFlow<AdbUsbDevice?> = _adbDeviceFlow.asStateFlow()

    private val _adbAwaitingAuthFlow = MutableStateFlow(false)
    val adbAwaitingAuthFlow: StateFlow<Boolean> = _adbAwaitingAuthFlow.asStateFlow()

    private val _mtpDeviceFlow = MutableStateFlow<MtpDevice?>(null)
    val mtpDeviceFlow: StateFlow<MtpDevice?> = _mtpDeviceFlow.asStateFlow()
    @Volatile private var connectedMtpUsbDeviceId: Int? = null

    private val _deviceInfoFlow = MutableStateFlow<DeviceInfo?>(null)
    val deviceInfoFlow: StateFlow<DeviceInfo?> = _deviceInfoFlow.asStateFlow()

    private val _modeFlow = MutableStateFlow(FastbootMode.DISCONNECTED)
    val modeFlow: StateFlow<FastbootMode> = _modeFlow.asStateFlow()

    var onDiagnosticLog: ((String) -> Unit)? = null

    private var activityRef: WeakReference<Activity>? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var isReceiverRegistered = false
    private val lock = Any()
    private val connectMutex = Mutex()
    private val permissionCooldownUntil = ConcurrentHashMap<Int, Long>()
    private val retryCooldownUntil = ConcurrentHashMap<Int, Long>()
    private var connectionProbeJob: Job? = null
    @Volatile private var pendingProbeDeviceId: Int? = null
    @Volatile private var pendingProbeDeviceName: String? = null
    @Volatile private var probeGeneration: Long = 0L
    @Volatile private var pendingPermissionDeviceId: Int? = null
    @Volatile private var pendingPermissionDeviceName: String? = null
    @Volatile private var pendingPermissionRequestedAt: Long = 0L
    @Volatile private var isReconnectionWaitActive: Boolean = false
    private var missingPollCount = 0
    private var lastDiagMessage = ""
    private var lastDiagTimeMs = 0L

    fun attachActivity(activity: Activity) {
        activityRef = WeakReference(activity)
    }

    private fun logDiag(message: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && message == lastDiagMessage && now - lastDiagTimeMs < 8000L) return
        lastDiagMessage = message
        lastDiagTimeMs = now
        onDiagnosticLog?.invoke(message)
    }

    private fun readUsbDeviceExtra(intent: Intent): UsbDevice? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            }
        } catch (_: Exception) {
            try {
                @Suppress("DEPRECATION")
                val fallback: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                fallback
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Checks the live UsbManager list instead of trusting a stale connection flag. */
    private fun isUsbDevicePresent(device: UsbDevice): Boolean {
        return try {
            usbManager.deviceList?.values?.any {
                it.deviceId == device.deviceId && it.deviceName == device.deviceName
            } == true
        } catch (_: Exception) {
            false
        }
    }

    private fun isSameUsbIdentity(a: UsbDevice, b: UsbDevice): Boolean {
        return a.deviceId == b.deviceId && a.deviceName == b.deviceName
    }

    private fun preferredUsbDevice(devices: Collection<UsbDevice>): UsbDevice? {
        return devices.firstOrNull { isFastbootDevice(it) }
            ?: devices.firstOrNull { isAdbDevice(it) }
            ?: devices.firstOrNull { isMtpDevice(it) }
    }

    private fun clearPendingPermission(deviceId: Int? = null) {
        if (deviceId == null || pendingPermissionDeviceId == deviceId) {
            pendingPermissionDeviceId = null
            pendingPermissionDeviceName = null
            pendingPermissionRequestedAt = 0L
        }
    }

    /** Must be called while holding [lock]. */
    private fun cancelConnectionProbeLocked() {
        probeGeneration++
        connectionProbeJob?.cancel()
        connectionProbeJob = null
        pendingProbeDeviceId = null
        pendingProbeDeviceName = null
        _adbAwaitingAuthFlow.value = false
    }

    private fun isPendingProbeFor(device: UsbDevice): Boolean {
        return pendingProbeDeviceId == device.deviceId &&
            (pendingProbeDeviceName == null || pendingProbeDeviceName == device.deviceName)
    }

    /** Must be called while holding [lock]. Closes all transports before opening a new session. */
    private fun closeAllActiveTransportsLocked(setDisconnectedMode: Boolean) {
        val fb = _deviceFlow.value
        val adb = _adbDeviceFlow.value
        val mtp = _mtpDeviceFlow.value
        _deviceFlow.value = null
        _adbDeviceFlow.value = null
        _mtpDeviceFlow.value = null
        connectedMtpUsbDeviceId = null
        _adbAwaitingAuthFlow.value = false
        _deviceInfoFlow.value = null
        try { fb?.close() } catch (_: Exception) {}
        try { adb?.close() } catch (_: Exception) {}
        try { mtp?.close() } catch (_: Exception) {}
        if (setDisconnectedMode) {
            _modeFlow.value = FastbootMode.DISCONNECTED
        }
    }

    private fun isFastbootTransportAliveLocked(device: FastbootDevice): Boolean {
        val usb = (device as? FastbootUsbDevice)?.usbDevice ?: return false
        return device.isConnected && isUsbDevicePresent(usb)
    }

    private fun isAdbTransportAliveLocked(device: AdbUsbDevice): Boolean {
        return device.isConnected && isUsbDevicePresent(device.usbDevice)
    }

    private fun isMtpTransportAliveLocked(deviceId: Int?): Boolean {
        if (deviceId == null) return false
        return try {
            usbManager.deviceList?.values?.any { it.deviceId == deviceId } == true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Must be called while holding [lock]. Releases stale handles (and an old MTP session before
     * probing Fastboot/ADB) so a claimed USB interface can never block the next probe. A live
     * connection for another transport is kept until a replacement is actually verified.
     */
    private fun prepareForNewProbeLocked(keepReconnectingOnFail: Boolean, closeMtp: Boolean = true) {
        val preserveReconnectingMode = keepReconnectingOnFail || _modeFlow.value == FastbootMode.RECONNECTING
        var closedAny = false

        val fb = _deviceFlow.value
        if (fb != null && !isFastbootTransportAliveLocked(fb)) {
            _deviceFlow.value = null
            try { fb.close() } catch (_: Exception) {}
            closedAny = true
        }

        val adb = _adbDeviceFlow.value
        if (adb != null && !isAdbTransportAliveLocked(adb)) {
            _adbDeviceFlow.value = null
            try { adb.close() } catch (_: Exception) {}
            closedAny = true
        }

        val mtp = _mtpDeviceFlow.value
        val mtpId = connectedMtpUsbDeviceId
        if (mtp != null && (closeMtp || !isMtpTransportAliveLocked(mtpId))) {
            _mtpDeviceFlow.value = null
            connectedMtpUsbDeviceId = null
            try { mtp.close() } catch (_: Exception) {}
            closedAny = true
        }

        if (closedAny && _deviceFlow.value == null && _adbDeviceFlow.value == null && _mtpDeviceFlow.value == null) {
            _deviceInfoFlow.value = null
            _adbAwaitingAuthFlow.value = false
            if (!preserveReconnectingMode) {
                _modeFlow.value = FastbootMode.DISCONNECTED
            }
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                packageUsbPermissionAction, ACTION_USB_PERMISSION -> {
                    synchronized(lock) {
                        try {
                            val device = readUsbDeviceExtra(intent)
                            val callbackGranted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                            val intendedId = pendingPermissionDeviceId
                            val intendedName = pendingPermissionDeviceName
                            if (intendedId == null || device == null || device.deviceId == intendedId) {
                                clearPendingPermission()
                            }

                            val deviceList = try { usbManager.deviceList } catch (_: Exception) { null }
                            val targetDev = (if (device != null && isSupportedUsbDevice(device)) device else null)
                                ?: device?.let { cb ->
                                    deviceList?.values?.firstOrNull {
                                        it.deviceId == cb.deviceId && it.deviceName == cb.deviceName && isSupportedUsbDevice(it)
                                    }
                                }
                                ?: intendedId?.let { id ->
                                    deviceList?.values?.firstOrNull {
                                        it.deviceId == id &&
                                            (intendedName == null || it.deviceName == intendedName) &&
                                            isSupportedUsbDevice(it)
                                    }
                                }
                                ?: intendedId?.let { id ->
                                    deviceList?.values?.firstOrNull { it.deviceId == id && isSupportedUsbDevice(it) }
                                }
                                ?: device?.let { cb ->
                                    deviceList?.values?.firstOrNull {
                                        it.deviceId == cb.deviceId && isSupportedUsbDevice(it)
                                    }
                                }
                                ?: deviceList?.values?.let { preferredUsbDevice(it) }
                            val isGranted = callbackGranted || (targetDev != null && usbManager.hasPermission(targetDev))
                            Log.d(TAG, "USB permission callback: granted=$isGranted (extra=$callbackGranted), device=${targetDev?.deviceName}")

                            if (isGranted && targetDev != null) {
                                permissionCooldownUntil.remove(targetDev.deviceId)
                                retryCooldownUntil.remove(targetDev.deviceId)
                                if (!isReconnectionWaitActive) {
                                    connectToUsbDevice(targetDev)
                                }
                                Unit
                            } else if (isGranted) {
                                if (!isReconnectionWaitActive) {
                                    scanForConnectedDevices(userTriggered = false)
                                }
                                Unit
                            } else {
                                Log.w(TAG, "USB permission denied for ${device?.deviceName}")
                                logDiag("Note: USB permission denied — tap status card to retry", force = true)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error handling USB permission result", e)
                        }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    synchronized(lock) {
                        try {
                            val device = readUsbDeviceExtra(intent)
                            device?.let {
                                if (!isReconnectionWaitActive) {
                                    permissionCooldownUntil.remove(it.deviceId)
                                    retryCooldownUntil.remove(it.deviceId)
                                    handleDeviceAttached(it)
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error in device attach", e)
                        }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    synchronized(lock) {
                        try {
                            handleDeviceDetached(readUsbDeviceExtra(intent))
                        } catch (e: Exception) {
                            Log.e(TAG, "Error in device detach", e)
                        }
                    }
                }
            }
        }
    }

    private var continuousDetectionJob: Job? = null

    fun start() {
        synchronized(lock) {
            if (!isReceiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(packageUsbPermissionAction)
                    addAction(ACTION_USB_PERMISSION)
                    addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        context.registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
                    } else {
                        context.registerReceiver(usbReceiver, filter)
                    }
                    isReceiverRegistered = true
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to register receiver", e)
                }
            }
        }
        scanForConnectedDevices(userTriggered = false)
        startContinuousDetection()
    }

    fun stop() {
        synchronized(lock) {
            continuousDetectionJob?.cancel()
            continuousDetectionJob = null
            if (isReceiverRegistered) {
                try {
                    context.unregisterReceiver(usbReceiver)
                } catch (_: Exception) {}
                isReceiverRegistered = false
            }
            disconnect()
        }
    }

    /**
     * Polling fallback loop ensuring OnePlus, Samsung, and all custom ROM host devices discover
     * plugged-in Fastboot & ADB/Sideload targets without delay.
     */
    private fun startContinuousDetection() {
        continuousDetectionJob?.cancel()
        continuousDetectionJob = CoroutineScope(Dispatchers.IO).launch {
            while (isActive) {
                try {
                    synchronized(lock) {
                        if (!isReconnectionWaitActive && _modeFlow.value != FastbootMode.RECONNECTING) {
                            val currentFb = _deviceFlow.value
                            val currentAdb = _adbDeviceFlow.value
                            val currentMtp = _mtpDeviceFlow.value
                            val mtpDevId = connectedMtpUsbDeviceId
                            val deviceList = try { usbManager.deviceList } catch (_: Exception) { null }

                            if (deviceList != null) {
                                val devices = deviceList.values
                                // A Fastboot/ADB handle can outlive a missed DETACH broadcast. Always
                                // verify it against the live USB list instead of trusting isConnected.
                                val fbAlive = currentFb != null &&
                                    isFastbootTransportAliveLocked(currentFb)
                                val adbAlive = currentAdb != null &&
                                    isAdbTransportAliveLocked(currentAdb)
                                val mtpAlive = currentMtp != null && mtpDevId != null &&
                                    isMtpTransportAliveLocked(mtpDevId)
                                val hasStaleTransport = currentFb != null || currentAdb != null || currentMtp != null
                                val probeActiveForAttachedDevice = connectionProbeJob?.isActive == true &&
                                    pendingProbeDeviceId?.let { pid ->
                                        pendingProbeDeviceName?.let { pname ->
                                            devices.any { it.deviceId == pid && it.deviceName == pname }
                                        } ?: devices.any { it.deviceId == pid }
                                    } == true

                                if (!fbAlive && !adbAlive && !mtpAlive) {
                                    if (hasStaleTransport) {
                                        missingPollCount++
                                        if (missingPollCount >= 2) {
                                            missingPollCount = 0
                                            logDiag("Note: Stale USB session cleared — rescanning")
                                            // Keep an in-flight probe for a newly attached device alive;
                                            // only cancel probes whose device has disappeared.
                                            disconnect(cancelProbe = !probeActiveForAttachedDevice)
                                        }
                                    } else {
                                        missingPollCount = 0
                                    }
                                    // Prioritize Fastboot -> ADB -> OS File Transfer (MTP)
                                    val matchDev = preferredUsbDevice(devices)
                                    if (matchDev != null) {
                                        handleDeviceAttached(matchDev)
                                    }
                                } else if (mtpAlive && !fbAlive && !adbAlive) {
                                    missingPollCount = 0
                                    // Upgrade immediately if target enables USB Debugging or reboots to Fastboot/Recovery
                                    val upgradeDev = devices.firstOrNull { isFastbootDevice(it) }
                                        ?: devices.firstOrNull { isAdbDevice(it) }
                                    if (upgradeDev != null) {
                                        handleDeviceAttached(upgradeDev)
                                    }
                                } else {
                                    missingPollCount = 0
                                }
                            }
                        } else {
                            missingPollCount = 0
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error in continuous USB detection loop", e)
                }
                delay(400) // Snappy plug-in fallback polling; plug-in broadcasts still fire immediately
            }
        }
    }

    fun scanForConnectedDevices(userTriggered: Boolean = false) {
        if (isReconnectionWaitActive) {
            if (userTriggered) {
                // Reconnection wait owns probing; a manual refresh only clears cooldowns so its
                // next poll can re-prompt/connect without racing a second probe.
                permissionCooldownUntil.clear()
                retryCooldownUntil.clear()
                logDiag("Note: Reconnection in progress — checking USB devices...", force = true)
            }
            return
        }
        try {
            if (userTriggered) {
                // Only manual scans reset cooldowns; passive onResume() must not cancel an active
                // handshake/dialog. An in-flight probe is allowed to finish instead of being restarted.
                permissionCooldownUntil.clear()
                retryCooldownUntil.clear()
                if (_modeFlow.value == FastbootMode.ADB_RECOVERY || _modeFlow.value == FastbootMode.ADB) {
                    // Re-handshake in case recovery switched from adbd -> minadbd Sideload on the same USB deviceId
                    disconnect()
                }
            }
            val deviceList = try { usbManager.deviceList } catch (_: Exception) { null }
            if (deviceList.isNullOrEmpty()) {
                if (userTriggered) {
                    logDiag("Note: OS reports 0 USB devices — enable OTG in ROM Settings / check cable", force = true)
                }
                return
            }

            val matchDev = preferredUsbDevice(deviceList.values)
            if (matchDev != null) {
                handleDeviceAttached(matchDev, forcePermissionPrompt = userTriggered)
                return
            }

            if (userTriggered) {
                logDiag("Note: ${deviceList.size} USB device(s) seen, waiting for Fastboot or ADB", force = true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error scanning USB devices", e)
            if (userTriggered) {
                logDiag("✗ USB scan failed: ${e.message}", force = true)
            }
        }
    }

    private fun handleDeviceAttached(device: UsbDevice, forcePermissionPrompt: Boolean = false) {
        synchronized(lock) {
            if (!isSupportedUsbDevice(device)) return
            val now = System.currentTimeMillis()
            if (!forcePermissionPrompt && now < (retryCooldownUntil[device.deviceId] ?: 0L)) return

            val isFb = isFastbootDevice(device)
            val isAdb = !isFb && isAdbDevice(device)
            val currentFbObj = (_deviceFlow.value as? FastbootUsbDevice)?.takeIf {
                it.isConnected && isUsbDevicePresent(it.usbDevice)
            }
            val currentAdbObj = _adbDeviceFlow.value?.takeIf {
                it.isConnected && isUsbDevicePresent(it.usbDevice)
            }
            val currentMtpId = connectedMtpUsbDeviceId
            val currentMtpAlive = _mtpDeviceFlow.value != null && currentMtpId != null &&
                try {
                    usbManager.deviceList?.values?.any { it.deviceId == currentMtpId } == true
                } catch (_: Exception) {
                    false
                }
            if ((isFb && currentFbObj != null && isSameUsbIdentity(currentFbObj.usbDevice, device)) ||
                (isAdb && currentAdbObj != null && isSameUsbIdentity(currentAdbObj.usbDevice, device)) ||
                (!isFb && !isAdb && currentMtpAlive && currentMtpId == device.deviceId)
            ) {
                return
            }

            if (usbManager.hasPermission(device)) {
                connectToUsbDevice(device)
            } else {
                requestUsbPermission(device, force = forcePermissionPrompt)
            }
        }
    }

    private fun handleDeviceDetached(device: UsbDevice?) {
        if (device != null) {
            permissionCooldownUntil.remove(device.deviceId)
            retryCooldownUntil.remove(device.deviceId)
            if (pendingPermissionDeviceId == device.deviceId &&
                (pendingPermissionDeviceName == null || pendingPermissionDeviceName == device.deviceName)
            ) {
                clearPendingPermission(device.deviceId)
            }
            if (isPendingProbeFor(device)) {
                cancelConnectionProbeLocked()
            }
        }
        val currentFb = (_deviceFlow.value as? FastbootUsbDevice)?.usbDevice
        val currentAdb = _adbDeviceFlow.value?.usbDevice
        val activeDevice = currentFb ?: currentAdb
        val mtpDevId = connectedMtpUsbDeviceId
        val activeUsbId = activeDevice?.deviceId ?: mtpDevId

        if (device == null) {
            // A null DETACH intent is ambiguous on some OTG stacks. Drop a pending probe only
            // when its device really disappeared; otherwise keep it and just clear stale state.
            val pendingId = pendingProbeDeviceId
            val pendingName = pendingProbeDeviceName
            if (pendingId != null) {
                val stillPresent = try {
                    usbManager.deviceList?.values?.any {
                        it.deviceId == pendingId && (pendingName == null || it.deviceName == pendingName)
                    } == true
                } catch (_: Exception) {
                    false
                }
                if (!stillPresent) {
                    cancelConnectionProbeLocked()
                    clearPendingPermission(pendingId)
                }
            }
        }

        if (activeUsbId == null) return

        if (device != null) {
            val isOurDevice = if (activeDevice != null) {
                isSameUsbIdentity(activeDevice, device)
            } else {
                mtpDevId != null && device.deviceId == mtpDevId
            }
            if (!isOurDevice) {
                Log.d(TAG, "Unrelated USB device detached (${device.deviceName}), ignoring")
                return
            }
        } else {
            try {
                val list = usbManager.deviceList
                val stillExists = list != null && (
                    (activeDevice != null && list.values.any { isSameUsbIdentity(it, activeDevice) }) ||
                        (activeDevice == null && list.values.any { it.deviceId == activeUsbId })
                    )
                if (stillExists) {
                    Log.d(TAG, "Spurious null detach event while device is still active in deviceList, ignoring")
                    return
                }
            } catch (_: Exception) {}
        }
        val isReconnecting = _modeFlow.value == FastbootMode.RECONNECTING
        permissionCooldownUntil.clear()
        retryCooldownUntil.clear()
        // A probe for the detached device was cancelled above; a probe for another attached
        // device is intentionally preserved.
        disconnect(keepReconnectingState = isReconnecting, cancelProbe = false)
    }

    fun onDeviceAttached(device: UsbDevice) {
        if (isReconnectionWaitActive) return
        handleDeviceAttached(device, forcePermissionPrompt = !usbManager.hasPermission(device))
    }

    private fun requestUsbPermission(device: UsbDevice, force: Boolean = false) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (!force && now < (permissionCooldownUntil[device.deviceId] ?: 0L)) return
            if (pendingPermissionDeviceId == device.deviceId &&
                now - pendingPermissionRequestedAt < PERMISSION_REQUEST_DEDUPE_MS
            ) {
                return
            }
            permissionCooldownUntil[device.deviceId] = now + PERMISSION_COOLDOWN_MS
            pendingPermissionDeviceId = device.deviceId
            pendingPermissionDeviceName = device.deviceName
            pendingPermissionRequestedAt = now
        }

        mainHandler.post {
            try {
                if (usbManager.hasPermission(device)) {
                    permissionCooldownUntil.remove(device.deviceId)
                    synchronized(lock) {
                        clearPendingPermission(device.deviceId)
                    }
                    connectToUsbDevice(device)
                    return@post
                }
                val hostCtx: Context = activityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: context
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val intent = Intent(packageUsbPermissionAction).apply {
                    setPackage(context.packageName)
                }
                val permissionIntent = PendingIntent.getBroadcast(
                    hostCtx,
                    device.deviceId,
                    intent,
                    flags
                )
                usbManager.requestPermission(device, permissionIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to request USB permission", e)
                synchronized(lock) {
                    clearPendingPermission(device.deviceId)
                }
                permissionCooldownUntil.remove(device.deviceId)
            }
        }
    }

    /**
     * Strict Fastboot interface identification matching Bootloader and Fastbootd ONLY
     * (Class 255, Subclass 66, Protocol 3). Excludes ADB, MediaTek BROM, Preloader, CDC, and MTP.
     */
    private fun findFastbootInterface(device: UsbDevice): UsbInterfaceMatch? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (isStrictFastbootInterface(
                    vendorId = device.vendorId,
                    productId = device.productId,
                    intfClass = intf.interfaceClass,
                    intfSubclass = intf.interfaceSubclass,
                    intfProtocol = intf.interfaceProtocol
                )
            ) {
                val eps = findBulkEndpoints(intf)
                if (eps != null) return UsbInterfaceMatch(intf, eps.first, eps.second, null)
            }
        }

        // Fallback scan across alternate configurations on composite descriptors
        for (c in 0 until device.configurationCount) {
            val cfg = device.getConfiguration(c)
            for (i in 0 until cfg.interfaceCount) {
                val intf = cfg.getInterface(i)
                if (isStrictFastbootInterface(
                        vendorId = device.vendorId,
                        productId = device.productId,
                        intfClass = intf.interfaceClass,
                        intfSubclass = intf.interfaceSubclass,
                        intfProtocol = intf.interfaceProtocol
                    )
                ) {
                    val eps = findBulkEndpoints(intf)
                    if (eps != null) return UsbInterfaceMatch(intf, eps.first, eps.second, cfg)
                }
            }
        }
        return null
    }

    /**
     * Strict ADB interface identification matching Android ADB / Recovery / Recovery Sideload
     * (Class 255, Subclass 66, Protocol 1).
     */
    private fun findAdbInterface(device: UsbDevice): UsbInterfaceMatch? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (isStrictAdbInterface(
                    vendorId = device.vendorId,
                    productId = device.productId,
                    intfClass = intf.interfaceClass,
                    intfSubclass = intf.interfaceSubclass,
                    intfProtocol = intf.interfaceProtocol
                )
            ) {
                val eps = findBulkEndpoints(intf)
                if (eps != null) return UsbInterfaceMatch(intf, eps.first, eps.second, null)
            }
        }

        for (c in 0 until device.configurationCount) {
            val cfg = device.getConfiguration(c)
            for (i in 0 until cfg.interfaceCount) {
                val intf = cfg.getInterface(i)
                if (isStrictAdbInterface(
                        vendorId = device.vendorId,
                        productId = device.productId,
                        intfClass = intf.interfaceClass,
                        intfSubclass = intf.interfaceSubclass,
                        intfProtocol = intf.interfaceProtocol
                    )
                ) {
                    val eps = findBulkEndpoints(intf)
                    if (eps != null) return UsbInterfaceMatch(intf, eps.first, eps.second, cfg)
                }
            }
        }
        return null
    }

    fun isFastbootDevice(device: UsbDevice): Boolean {
        return findFastbootInterface(device) != null
    }

    fun isAdbDevice(device: UsbDevice): Boolean {
        return findAdbInterface(device) != null
    }

    fun isMtpDevice(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            val isMtpClass = intf.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE && intf.interfaceSubclass == 1
            val isMtpName = intf.name?.contains("MTP", ignoreCase = true) == true
            if ((isMtpClass || isMtpName) && findBulkEndpoints(intf) != null) return true
        }
        for (c in 0 until device.configurationCount) {
            val cfg = device.getConfiguration(c)
            for (i in 0 until cfg.interfaceCount) {
                val intf = cfg.getInterface(i)
                val isMtpClass = intf.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE && intf.interfaceSubclass == 1
                val isMtpName = intf.name?.contains("MTP", ignoreCase = true) == true
                if ((isMtpClass || isMtpName) && findBulkEndpoints(intf) != null) return true
            }
        }
        return false
    }

    fun isSupportedUsbDevice(device: UsbDevice): Boolean {
        return findFastbootInterface(device) != null || findAdbInterface(device) != null || isMtpDevice(device)
    }

    private fun findBulkEndpoints(intf: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        var inEndpoint: UsbEndpoint? = null
        var outEndpoint: UsbEndpoint? = null

        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) {
                    inEndpoint = ep
                } else if (ep.direction == UsbConstants.USB_DIR_OUT) {
                    outEndpoint = ep
                }
            }
        }

        return if (inEndpoint != null && outEndpoint != null) {
            Pair(inEndpoint, outEndpoint)
        } else null
    }

    fun connectToUsbDevice(device: UsbDevice): Boolean {
        synchronized(lock) {
            val isFb = findFastbootInterface(device) != null
            val isAdb = !isFb && findAdbInterface(device) != null
            val isMtp = !isFb && !isAdb && isMtpDevice(device)
            if (!isFb && !isAdb && !isMtp) return false

            val currentFb = _deviceFlow.value as? FastbootUsbDevice
            if (isFb && currentFb != null && currentFb.isConnected &&
                isSameUsbIdentity(currentFb.usbDevice, device) && isUsbDevicePresent(device)
            ) {
                return true
            }
            val currentAdb = _adbDeviceFlow.value
            if (isAdb && currentAdb != null && currentAdb.isConnected &&
                isSameUsbIdentity(currentAdb.usbDevice, device) && isUsbDevicePresent(device)
            ) {
                return true
            }
            if (isMtp && _mtpDeviceFlow.value != null && connectedMtpUsbDeviceId == device.deviceId &&
                isUsbDevicePresent(device)
            ) {
                return true
            }

            if (connectionProbeJob?.isActive == true && isPendingProbeFor(device)) {
                return true
            }

            // Cancel any probe for an older enumeration before launching a fresh one. Its
            // generation token makes sure a late blocking USB call can never publish stale state.
            cancelConnectionProbeLocked()
            val generation = probeGeneration
            pendingProbeDeviceId = device.deviceId
            pendingProbeDeviceName = device.deviceName
            val job = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
                try {
                    when {
                        isFb -> connectAndVerifyDevice(device, probeToken = generation)
                        isAdb -> connectAndVerifyAdbDevice(device, probeToken = generation)
                        else -> connectAndOpenMtpDevice(device, probeToken = generation)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.e(TAG, "USB connection probe failed for ${device.deviceName}", e)
                } finally {
                    synchronized(lock) {
                        if (probeGeneration == generation) {
                            connectionProbeJob = null
                            pendingProbeDeviceId = null
                            pendingProbeDeviceName = null
                            _adbAwaitingAuthFlow.value = false
                        }
                    }
                }
            }
            connectionProbeJob = job
            job.start()
            return true
        }
    }

    private suspend fun connectAndVerifyDevice(
        device: UsbDevice,
        keepReconnectingOnFail: Boolean = false,
        probeToken: Long? = null
    ): FastbootUsbDevice? = connectMutex.withLock {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()

        val existing = _deviceFlow.value as? FastbootUsbDevice
        if (existing != null && existing.isConnected &&
            isSameUsbIdentity(existing.usbDevice, device) && isUsbDevicePresent(existing.usbDevice)
        ) {
            return@withLock existing
        }

        // Free stale handles before opening the device. An old claimed interface left open
        // (missed detach, cancelled probe, or re-enumeration) makes the next claim fail.
        synchronized(lock) {
            prepareForNewProbeLocked(keepReconnectingOnFail, closeMtp = true)
        }

        val match = findFastbootInterface(device) ?: return@withLock null
        val intf = match.usbInterface
        var lastFailure = "handshake"

        for (attempt in 0 until FASTBOOT_HANDSHAKE_ATTEMPTS) {
            ctx.ensureActive()
            if (probeToken != null && probeToken != probeGeneration) {
                throw CancellationException("Fastboot probe superseded")
            }
            if (attempt > 0) {
                delay(if (attempt == 1) 200L else 400L)
                ctx.ensureActive()
            }

            var rawConnection: UsbDeviceConnection? = null
            var fastbootUsb: FastbootUsbDevice? = null
            var published = false
            try {
                var connection = usbManager.openDevice(device)
                if (connection == null) {
                    delay(150)
                    ctx.ensureActive()
                    connection = usbManager.openDevice(device)
                }
                if (connection == null) {
                    lastFailure = "open"
                    continue
                }
                rawConnection = connection

                if (match.configurationToSelect != null) {
                    try {
                        connection.setConfiguration(match.configurationToSelect)
                    } catch (_: Exception) {}
                }

                var claimed = connection.claimInterface(intf, true)
                if (!claimed) {
                    delay(150)
                    ctx.ensureActive()
                    claimed = connection.claimInterface(intf, true)
                }
                if (!claimed) {
                    lastFailure = "claim"
                    continue
                }

                val candidate = FastbootUsbDevice(
                    usbDevice = device,
                    connection = connection,
                    usbInterface = intf,
                    inEndpoint = match.inEndpoint,
                    outEndpoint = match.outEndpoint
                )
                fastbootUsb = candidate
                rawConnection = null // connection ownership moved to candidate

                val info = candidate.fetchDeviceInfo(
                    FastbootConstants.HANDSHAKE_QUERY_TIMEOUT_MS,
                    failFast = true
                )
                ctx.ensureActive()
                if (!info.isVerifiedFastboot ||
                    !info.mode.isBootloaderOrFastbootd ||
                    !isUsbDevicePresent(device)
                ) {
                    lastFailure = "handshake"
                    continue
                }

                synchronized(lock) {
                    ctx.ensureActive()
                    if (probeToken != null && probeToken != probeGeneration) {
                        throw CancellationException("Fastboot probe superseded")
                    }
                    if (!isUsbDevicePresent(device)) return@withLock null
                    retryCooldownUntil.remove(device.deviceId)
                    permissionCooldownUntil.remove(device.deviceId)
                    _adbAwaitingAuthFlow.value = false
                    _adbDeviceFlow.value?.close()
                    _adbDeviceFlow.value = null
                    _deviceFlow.value?.takeIf { it !== candidate }?.close()
                    _deviceFlow.value = candidate
                    _deviceInfoFlow.value = info
                    _modeFlow.value = info.mode
                    published = true
                }
                return@withLock candidate
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastFailure = "handshake"
                Log.w(TAG, "Fastboot handshake attempt ${attempt + 1} failed: ${e.message}")
            } finally {
                if (!published) {
                    try { fastbootUsb?.close() } catch (_: Exception) {}
                    if (fastbootUsb == null) {
                        try { rawConnection?.close() } catch (_: Exception) {}
                    }
                }
            }
        }

        if (probeToken != null && probeToken != probeGeneration) {
            throw CancellationException("Fastboot probe superseded")
        }
        retryCooldownUntil[device.deviceId] = System.currentTimeMillis() + RETRY_COOLDOWN_MS
        synchronized(lock) {
            prepareForNewProbeLocked(keepReconnectingOnFail = keepReconnectingOnFail, closeMtp = false)
            _adbAwaitingAuthFlow.value = false
        }
        if (!keepReconnectingOnFail) {
            when (lastFailure) {
                "open" -> logDiag("Note: Cannot open USB device (check OTG permission or replug)")
                "claim" -> logDiag("Note: USB interface busy — close Termux or other USB app and replug OTG")
                else -> logDiag("Note: Fastboot handshake timed out — retrying automatically")
            }
        }
        null
    }

    private suspend fun connectAndVerifyAdbDevice(
        device: UsbDevice,
        keepReconnectingOnFail: Boolean = false,
        probeToken: Long? = null
    ): AdbUsbDevice? = connectMutex.withLock {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()

        val existing = _adbDeviceFlow.value
        if (existing != null && existing.isConnected &&
            isSameUsbIdentity(existing.usbDevice, device) && isUsbDevicePresent(existing.usbDevice)
        ) {
            return@withLock existing
        }
        synchronized(lock) {
            prepareForNewProbeLocked(keepReconnectingOnFail, closeMtp = true)
        }

        val match = findAdbInterface(device) ?: return@withLock null
        val intf = match.usbInterface

        val connection = try {
            var conn = usbManager.openDevice(device)
            if (conn == null) {
                delay(150)
                ctx.ensureActive()
                conn = usbManager.openDevice(device)
            }
            conn
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
        if (connection == null) {
            retryCooldownUntil[device.deviceId] = System.currentTimeMillis() + RETRY_COOLDOWN_MS
            logDiag("Note: Cannot open ADB USB device (check OTG permission or replug)")
            return@withLock null
        }

        if (match.configurationToSelect != null) {
            try {
                connection.setConfiguration(match.configurationToSelect)
            } catch (_: Exception) {}
        }

        val claimed = try {
            var ok = connection.claimInterface(intf, true)
            if (!ok) {
                delay(150)
                ctx.ensureActive()
                ok = connection.claimInterface(intf, true)
            }
            ok
        } catch (ce: CancellationException) {
            try { connection.close() } catch (_: Exception) {}
            throw ce
        } catch (_: Exception) {
            false
        }
        if (!claimed) {
            try { connection.close() } catch (_: Exception) {}
            retryCooldownUntil[device.deviceId] = System.currentTimeMillis() + RETRY_COOLDOWN_MS
            logDiag("Note: ADB USB interface busy — close other USB apps and replug OTG")
            return@withLock null
        }

        val keyDir = File(context.filesDir, "adb_keys")
        val adbUsb = AdbUsbDevice(
            usbDevice = device,
            connection = connection,
            usbInterface = intf,
            inEndpoint = match.inEndpoint,
            outEndpoint = match.outEndpoint,
            keyStorageDir = keyDir,
            isDevicePresent = {
                try {
                    usbManager.deviceList?.values?.any {
                        it.deviceId == device.deviceId && it.deviceName == device.deviceName
                    } == true
                } catch (_: Exception) {
                    false
                }
            }
        )

        var published = false
        try {
            val waitMs = if (keepReconnectingOnFail) 6_000L else 8_000L
            val banner = adbUsb.connectHandshake(waitForUserAuthMs = waitMs) { awaiting ->
                _adbAwaitingAuthFlow.value = awaiting
                if (awaiting && !keepReconnectingOnFail) {
                    logDiag("Note: Allow USB Debugging in OS, or open 'Apply from ADB / Sideload' in Recovery", force = true)
                }
            }
            ctx.ensureActive()
            if (probeToken != null && probeToken != probeGeneration) {
                throw CancellationException("ADB probe superseded")
            }

            val authRequested = adbUsb.lastAuthRequestedByTarget
            if (banner == null || !isUsbDevicePresent(device)) {
                retryCooldownUntil[device.deviceId] = System.currentTimeMillis() + if (authRequested) 1200L else RETRY_COOLDOWN_MS
                if (!keepReconnectingOnFail) {
                    if (authRequested) {
                        logDiag("Note: Target recovery/adbd requested RSA key — open 'Apply from ADB' on device or authorize once in OS", force = true)
                    } else {
                        logDiag("Note: ADB handshake timed out — check Sideload/Recovery mode and tap Status card")
                    }
                }
                return@withLock null
            }

            val info = DeviceInfo(
                productName = banner.productName,
                bootloaderVersion = when (banner.mode) {
                    FastbootMode.ADB_SIDELOAD -> "Recovery Sideload"
                    FastbootMode.ADB_RECOVERY -> "Recovery ADB"
                    else -> "ADB Authorized"
                },
                currentSlot = "unknown",
                slotCount = 0,
                isUserspace = false,
                isAdbMode = true,
                maxDownloadSize = 0L,
                serialNumber = "USB",
                isVerifiedFastboot = false,
                adbSubMode = banner.mode,
                isAdbAuthorized = true
            )

            synchronized(lock) {
                ctx.ensureActive()
                if (probeToken != null && probeToken != probeGeneration) {
                    throw CancellationException("ADB probe superseded")
                }
                if (!isUsbDevicePresent(device)) return@withLock null
                retryCooldownUntil.remove(device.deviceId)
                permissionCooldownUntil.remove(device.deviceId)
                _adbAwaitingAuthFlow.value = false
                _deviceFlow.value?.close()
                _deviceFlow.value = null
                _adbDeviceFlow.value?.takeIf { it !== adbUsb }?.close()
                _adbDeviceFlow.value = adbUsb
                _deviceInfoFlow.value = info
                _modeFlow.value = banner.mode
                published = true
            }
            val modeLabel = when (banner.mode) {
                FastbootMode.ADB_SIDELOAD -> "Recovery ADB Sideload"
                FastbootMode.ADB_RECOVERY -> "ADB Recovery"
                else -> "ADB"
            }
            logDiag("✓ Connected ($modeLabel): ${banner.productName}", force = true)
            return@withLock adbUsb
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.e(TAG, "ADB connection probe failed", e)
            retryCooldownUntil[device.deviceId] = System.currentTimeMillis() + RETRY_COOLDOWN_MS
            if (!keepReconnectingOnFail) {
                logDiag("Note: ADB handshake error — retrying automatically")
            }
            return@withLock null
        } finally {
            if (!published) {
                try { adbUsb.close() } catch (_: Exception) {}
                _adbAwaitingAuthFlow.value = false
            }
        }
    }

    private suspend fun connectAndOpenMtpDevice(
        device: UsbDevice,
        probeToken: Long? = null
    ): MtpDevice? = connectMutex.withLock {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        val existing = _mtpDeviceFlow.value
        if (existing != null && connectedMtpUsbDeviceId == device.deviceId && isUsbDevicePresent(device)) {
            return@withLock existing
        }
        synchronized(lock) {
            prepareForNewProbeLocked(keepReconnectingOnFail = false, closeMtp = false)
        }

        var rawConnection: UsbDeviceConnection? = null
        var mtp: MtpDevice? = null
        var published = false
        try {
            var conn = usbManager.openDevice(device)
            if (conn == null) {
                delay(150)
                ctx.ensureActive()
                conn = usbManager.openDevice(device)
            }
            if (conn == null) {
                retryCooldownUntil[device.deviceId] = System.currentTimeMillis() + RETRY_COOLDOWN_MS
                return@withLock null
            }
            rawConnection = conn
            val candidate = MtpDevice(device)
            mtp = candidate
            var opened = candidate.open(conn)
            if (!opened) {
                delay(180)
                ctx.ensureActive()
                opened = candidate.open(conn)
            }
            if (!opened) {
                retryCooldownUntil[device.deviceId] = System.currentTimeMillis() + RETRY_COOLDOWN_MS
                logDiag("Note: MTP File Transfer detected — unlock target phone or allow access to browse files")
                return@withLock null
            }
            ctx.ensureActive()
            if (probeToken != null && probeToken != probeGeneration) {
                throw CancellationException("MTP probe superseded")
            }
            val devName = try {
                candidate.deviceInfo?.model?.takeIf { it.isNotBlank() } ?: device.productName ?: "Android MTP"
            } catch (_: Exception) {
                device.productName ?: "Android MTP"
            }
            synchronized(lock) {
                ctx.ensureActive()
                if (probeToken != null && probeToken != probeGeneration) {
                    throw CancellationException("MTP probe superseded")
                }
                if (!isUsbDevicePresent(device)) return@withLock null
                retryCooldownUntil.remove(device.deviceId)
                permissionCooldownUntil.remove(device.deviceId)
                _adbAwaitingAuthFlow.value = false
                _deviceFlow.value?.close()
                _deviceFlow.value = null
                _adbDeviceFlow.value?.close()
                _adbDeviceFlow.value = null
                _mtpDeviceFlow.value?.takeIf { it !== candidate }?.close()
                _mtpDeviceFlow.value = candidate
                connectedMtpUsbDeviceId = device.deviceId
                _deviceInfoFlow.value = DeviceInfo(
                    productName = devName,
                    serialNumber = "MTP",
                    isAdbMode = false,
                    adbSubMode = FastbootMode.OS_MTP
                )
                _modeFlow.value = FastbootMode.OS_MTP
                published = true
            }
            logDiag("✓ Connected (OS File Transfer MTP): $devName", force = true)
            return@withLock candidate
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.e(TAG, "MTP connection probe failed", e)
            return@withLock null
        } finally {
            if (!published) {
                try { mtp?.close() } catch (_: Exception) {}
                try { rawConnection?.close() } catch (_: Exception) {}
            }
        }
    }

    fun disconnect(keepReconnectingState: Boolean = false, cancelProbe: Boolean = true) {
        synchronized(lock) {
            if (cancelProbe) {
                cancelConnectionProbeLocked()
            }
            closeAllActiveTransportsLocked(setDisconnectedMode = !keepReconnectingState)
        }
    }

    suspend fun refreshDeviceInfo(): DeviceInfo? = withContext(Dispatchers.IO) {
        val current = _deviceFlow.value ?: return@withContext _deviceInfoFlow.value
        try {
            val info = current.fetchDeviceInfo()
            if (info.isVerifiedFastboot && info.mode.isBootloaderOrFastbootd) {
                _deviceInfoFlow.value = info
                _modeFlow.value = info.mode
                info
            } else {
                disconnect()
                null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "Error refreshing device info: ${e.message}")
            null
        }
    }

    suspend fun waitForReconnection(
        timeoutMs: Long = FastbootConstants.RECONNECT_TIMEOUT_MS,
        minResettleDelayMs: Long = 3500L,
        expectedMode: FastbootMode? = null,
        onStatusUpdate: (String) -> Unit = {}
    ): FastbootDevice? = withContext(Dispatchers.IO) {
        val previousDeviceId = synchronized(lock) {
            val prev = (_deviceFlow.value as? FastbootUsbDevice)?.usbDevice?.deviceId
                ?: _adbDeviceFlow.value?.usbDevice?.deviceId
            isReconnectionWaitActive = true
            _modeFlow.value = FastbootMode.RECONNECTING
            permissionCooldownUntil.clear()
            retryCooldownUntil.clear()
            disconnect(keepReconnectingState = true)
            prev
        }

        val startTime = System.currentTimeMillis()
        try {

        // Allow previous bootloader/recovery USB session to drop cleanly before grabbing new enumeration
        while (System.currentTimeMillis() - startTime < minResettleDelayMs) {
            val stillPresent = previousDeviceId != null && try {
                usbManager.deviceList?.values?.any { it.deviceId == previousDeviceId } == true
            } catch (_: Exception) { false }
            if (!stillPresent && (System.currentTimeMillis() - startTime) >= 2200L) {
                break
            }
            delay(200)
        }

        var lastNotifiedSec = -1
        var previousDropped = previousDeviceId == null
        while (System.currentTimeMillis() - startTime < timeoutMs) {
            val elapsedSec = ((System.currentTimeMillis() - startTime) / 1000).toInt()
            if (elapsedSec != lastNotifiedSec) {
                lastNotifiedSec = elapsedSec
                onStatusUpdate("Waiting for device (${elapsedSec}s)...")
            }

            try {
                val deviceList = usbManager.deviceList
                if (deviceList != null) {
                    if (!previousDropped && previousDeviceId != null &&
                        deviceList.values.none { it.deviceId == previousDeviceId }
                    ) {
                        previousDropped = true
                    }
                    for (device in deviceList.values) {
                        if (isFastbootDevice(device)) {
                            // Avoid latching back onto the pre-reboot USB session while it is still tearing down
                            if (!previousDropped && previousDeviceId != null &&
                                device.deviceId == previousDeviceId &&
                                (System.currentTimeMillis() - startTime) < 10000L
                            ) {
                                continue
                            }
                            if (usbManager.hasPermission(device)) {
                                val verified = connectAndVerifyDevice(device, keepReconnectingOnFail = true)
                                if (verified != null) {
                                    var info = _deviceInfoFlow.value ?: verified.fetchDeviceInfo()
                                    // If expecting FASTBOOTD / BOOTLOADER transition, poll until target state settles
                                    if (expectedMode != null && info.mode != expectedMode) {
                                        val settleDeadline = minOf(timeoutMs + startTime, System.currentTimeMillis() + 10000L)
                                        while (System.currentTimeMillis() < settleDeadline && verified.isConnected) {
                                            val pollSec = ((System.currentTimeMillis() - startTime) / 1000).toInt()
                                            if (pollSec != lastNotifiedSec) {
                                                lastNotifiedSec = pollSec
                                                onStatusUpdate("Waiting for device (${pollSec}s)...")
                                            }
                                            delay(450)
                                            info = verified.fetchDeviceInfo()
                                            if (info.isVerifiedFastboot && info.mode == expectedMode) {
                                                _deviceInfoFlow.value = info
                                                _modeFlow.value = info.mode
                                                break
                                            }
                                        }
                                        // Still in wrong mode (e.g. bootloader still rebooting): release and keep waiting
                                        if (!info.isVerifiedFastboot || info.mode != expectedMode) {
                                            Log.w(TAG, "Connected in ${info.mode}, still waiting for $expectedMode")
                                            synchronized(lock) {
                                                disconnect(keepReconnectingState = true)
                                            }
                                            delay(500)
                                            continue
                                        }
                                    }
                                    if (verified.isConnected && _deviceFlow.value === verified) {
                                        return@withContext verified
                                    }
                                }
                            } else {
                                requestUsbPermission(device, force = false)
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "Polling check exception: ${e.message}")
            }
            delay(250)
        }

        null
        } finally {
            synchronized(lock) {
                if (_modeFlow.value == FastbootMode.RECONNECTING) {
                    _modeFlow.value = FastbootMode.DISCONNECTED
                }
                isReconnectionWaitActive = false
            }
        }
    }

    suspend fun waitForAnyReconnection(
        timeoutMs: Long = FastbootConstants.RECONNECT_TIMEOUT_MS,
        minResettleDelayMs: Long = 2800L,
        expectedMode: FastbootMode? = null,
        onStatusUpdate: (String) -> Unit = {}
    ): FastbootMode = withContext(Dispatchers.IO) {
        val previousDeviceId = synchronized(lock) {
            val prev = (_deviceFlow.value as? FastbootUsbDevice)?.usbDevice?.deviceId
                ?: _adbDeviceFlow.value?.usbDevice?.deviceId
            isReconnectionWaitActive = true
            _modeFlow.value = FastbootMode.RECONNECTING
            permissionCooldownUntil.clear()
            retryCooldownUntil.clear()
            disconnect(keepReconnectingState = true)
            prev
        }

        val startTime = System.currentTimeMillis()
        try {

        while (System.currentTimeMillis() - startTime < minResettleDelayMs) {
            val stillPresent = previousDeviceId != null && try {
                usbManager.deviceList?.values?.any { it.deviceId == previousDeviceId } == true
            } catch (_: Exception) { false }
            if (!stillPresent && (System.currentTimeMillis() - startTime) >= 1800L) {
                break
            }
            delay(200)
        }

        var lastNotifiedSec = -1
        while (System.currentTimeMillis() - startTime < timeoutMs) {
            val elapsedSec = ((System.currentTimeMillis() - startTime) / 1000).toInt()
            if (elapsedSec != lastNotifiedSec) {
                lastNotifiedSec = elapsedSec
                onStatusUpdate("Waiting for device (${elapsedSec}s)...")
            }

            try {
                val deviceList = usbManager.deviceList
                if (deviceList != null) {
                    val preferAdb = expectedMode?.isAdbConnected == true
                    val preferFastboot = expectedMode?.isBootloaderOrFastbootd == true

                    for (device in deviceList.values) {
                        if (!preferAdb && isFastbootDevice(device)) {
                            if (usbManager.hasPermission(device)) {
                                val verified = connectAndVerifyDevice(device, keepReconnectingOnFail = true)
                                if (verified != null) {
                                    var info = _deviceInfoFlow.value ?: verified.fetchDeviceInfo()
                                    if (expectedMode != null && expectedMode.isBootloaderOrFastbootd && info.mode != expectedMode) {
                                        val settleDeadline = minOf(timeoutMs + startTime, System.currentTimeMillis() + 8000L)
                                        while (System.currentTimeMillis() < settleDeadline && verified.isConnected) {
                                            delay(400)
                                            info = verified.fetchDeviceInfo()
                                            if (info.isVerifiedFastboot && info.mode == expectedMode) {
                                                _deviceInfoFlow.value = info
                                                _modeFlow.value = info.mode
                                                break
                                            }
                                        }
                                    }
                                    if (verified.isConnected && _deviceFlow.value === verified) {
                                        return@withContext _modeFlow.value
                                    }
                                }
                            } else {
                                requestUsbPermission(device, force = false)
                            }
                        } else if (!preferFastboot && isAdbDevice(device)) {
                            if (usbManager.hasPermission(device)) {
                                val verified = connectAndVerifyAdbDevice(device, keepReconnectingOnFail = true)
                                if (verified != null && verified.isConnected && _adbDeviceFlow.value === verified) {
                                    return@withContext verified.detectedMode
                                }
                            } else {
                                requestUsbPermission(device, force = false)
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "Reconnect poll error: ${e.message}")
            }
            delay(250)
        }

        FastbootMode.DISCONNECTED
        } finally {
            synchronized(lock) {
                if (_modeFlow.value == FastbootMode.RECONNECTING) {
                    _modeFlow.value = FastbootMode.DISCONNECTED
                }
                isReconnectionWaitActive = false
            }
        }
    }
}
