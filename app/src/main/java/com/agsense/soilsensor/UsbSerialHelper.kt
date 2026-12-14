package com.agsense.soilsensor

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber

/**
 * Manages the USB connection to the soil sensor and polls it periodically
 * using Modbus RTU "Read Holding Registers" requests.
 *
 * Usage: create one instance, call register() in onCreate/onResume and
 * unregister() in onDestroy/onPause. Call findAndConnect() to (re)attempt
 * a connection, e.g. from a "Connect" button.
 */
class UsbSerialHelper(
    private val context: Context,
    private val slaveAddress: Int = 1,
    private val baudRate: Int = 9600,
    initialPollIntervalMs: Long = 2000L,
    private val onReadingReceived: (SoilSensorReading) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onDeviceInfo: (deviceKey: String, displayInfo: String) -> Unit = { _, _ -> }
) {
    /** Mutable so Plot Mode can speed up/slow down sampling (seconds..hours) without reconnecting. */
    private var pollIntervalMs: Long = initialPollIntervalMs
    companion object {
        private const val ACTION_USB_PERMISSION = "com.agsense.soilsensor.USB_PERMISSION"
        private const val REGISTER_COUNT = 8
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var serialPort: UsbSerialPort? = null
    private val handler = Handler(Looper.getMainLooper())
    private var pollRunnable: Runnable? = null
    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device: UsbDevice? = getDeviceExtra(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && device != null) {
                        openDevice(device)
                    } else {
                        onStatus("הרשאת USB נדחתה")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    onStatus("חיישן חובר, מתחבר...")
                    findAndConnect()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    onStatus("החיישן נותק")
                    onDeviceInfo("", "")
                    stopPolling()
                    serialPort?.close()
                    serialPort = null
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun getDeviceExtra(intent: Intent): UsbDevice? =
        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    fun register() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
    }

    fun unregister() {
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(usbReceiver)
            } catch (_: IllegalArgumentException) {
                // already unregistered
            }
            receiverRegistered = false
        }
        stopPolling()
        serialPort?.close()
        serialPort = null
    }

    /** Looks for a connected USB-serial device, requesting permission if needed. */
    fun findAndConnect() {
        val availableDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (availableDrivers.isEmpty()) {
            onStatus("לא נמצא חיישן USB מחובר")
            return
        }
        val device = availableDrivers[0].device
        if (usbManager.hasPermission(device)) {
            openDevice(device)
        } else {
            // Android 14+ (targetSdk 34) forbids a mutable PendingIntent around an implicit Intent,
            // so the intent is made explicit with setPackage(). It must stay mutable: the system
            // adds the UsbDevice / permission-granted extras to it.
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val permissionIntent = PendingIntent.getBroadcast(
                context, 0,
                Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
                flags
            )
            usbManager.requestPermission(device, permissionIntent)
        }
    }

    private fun openDevice(device: UsbDevice) {
        val driver = UsbSerialProber.getDefaultProber().probeDevice(device)
        if (driver == null) {
            onStatus("שבב ה-USB של החיישן אינו נתמך")
            return
        }
        val connection = usbManager.openDevice(driver.device)
        if (connection == null) {
            onStatus("לא ניתן לפתוח חיבור לחיישן (נסה לנתק ולחבר שוב)")
            return
        }
        try {
            val port = driver.ports[0]
            port.open(connection)
            port.setParameters(
                baudRate,
                UsbSerialPort.DATABITS_8,
                UsbSerialPort.STOPBITS_1,
                UsbSerialPort.PARITY_NONE
            )
            serialPort = port
            onStatus("מחובר לחיישן")
            val (deviceKey, displayInfo) = buildDeviceIdentity(device, connection)
            onDeviceInfo(deviceKey, displayInfo)
            startPolling()
        } catch (e: Exception) {
            onStatus("שגיאה בפתיחת החיבור: ${e.message}")
        }
    }

    /**
     * Builds two things for the connected sensor:
     * - a stable key (VID:PID + serial number, or VID:PID alone if the chip
     *   reports no serial) used to remember a per-sensor name across
     *   reconnects and across different physical sensors plugged in;
     * - a human-readable display string with the same info plus Android's
     *   internal device ID (which is NOT stable across reconnects, shown
     *   only for troubleshooting).
     *
     * Caveat: many CH340 clones report no real serial number, in which case
     * two identical sensors would share the same key/name - there is no way
     * to tell them apart at the protocol level without a real serial.
     */
    private fun buildDeviceIdentity(device: UsbDevice, connection: UsbDeviceConnection): Pair<String, String> {
        val vendorProduct = String.format("VID:%04X PID:%04X", device.vendorId, device.productId)
        val serial = try {
            connection.serial
        } catch (_: Exception) {
            null
        }
        val key = if (!serial.isNullOrBlank()) "$vendorProduct:$serial" else vendorProduct
        val serialPart = if (!serial.isNullOrBlank()) " · S/N: $serial" else ""
        val display = "מזהה חיישן: $vendorProduct (Android ID: ${device.deviceId})$serialPart"
        return key to display
    }

    /**
     * Changes how often the sensor is polled while already connected (e.g. switching into/out
     * of Plot Mode, or the user changing its sampling-rate setting). Takes effect immediately
     * if a poll loop is currently running; otherwise it's just remembered for the next connect.
     */
    fun setPollIntervalMs(newIntervalMs: Long) {
        pollIntervalMs = newIntervalMs.coerceAtLeast(200L)
        if (pollRunnable != null) {
            startPolling()
        }
    }

    private fun startPolling() {
        stopPolling()
        val runnable = object : Runnable {
            override fun run() {
                requestReading()
                handler.postDelayed(this, pollIntervalMs)
            }
        }
        pollRunnable = runnable
        handler.post(runnable)
    }

    private fun stopPolling() {
        pollRunnable?.let { handler.removeCallbacks(it) }
        pollRunnable = null
    }

    private fun requestReading() {
        val port = serialPort ?: return
        try {
            val request = ModbusRtu.buildReadHoldingRegistersRequest(slaveAddress, 0x0000, REGISTER_COUNT)
            port.write(request, 500)

            val response = ByteArray(64)
            val length = port.read(response, 500)
            if (length <= 0) {
                onStatus("אין תגובה מהחיישן")
                return
            }

            val registers = ModbusRtu.parseReadHoldingRegistersResponse(response.copyOf(length))
            if (registers == null) {
                onStatus("תגובה לא תקינה מהחיישן (ייתכן שכתובת/baud rate שונים מברירת המחדל)")
                return
            }

            SoilSensorReading.fromRegisters(registers)?.let { reading ->
                onStatus("מחובר לחיישן")
                onReadingReceived(reading)
            }
        } catch (e: Exception) {
            onStatus("שגיאת תקשורת: ${e.message}")
        }
    }
}
