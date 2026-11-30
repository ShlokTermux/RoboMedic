package com.msj.proj.one.hardware

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.util.concurrent.Executors

class UsbSerialController(
    private val context: Context,
    private val onLineReceived: (String) -> Unit,
    private val onTxLogged: (String) -> Unit,
    private val onConnectionChanged: (Boolean, String) -> Unit
) : SerialInputOutputManager.Listener {

    companion object {
        const val ACTION_USB_PERMISSION = "com.msj.proj.one.USB_PERMISSION"
        const val BAUD_RATE = 115200
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var serialPort: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null
    private val lineBuffer = StringBuilder()
    @Volatile
    var isConnected: Boolean = false
        private set

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    if (granted && device != null) {
                        openDevice()
                    } else {
                        onConnectionChanged(false, "USB Permission Denied")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    disconnect()
                }
            }
        }
    }

    fun register() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(usbReceiver, filter)
        }
    }

    fun unregister() {
        try {
            context.unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
        disconnect()
    }

    fun connect() {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isEmpty()) {
            onConnectionChanged(false, "No Arduino USB OTG found")
            return
        }
        val driver = drivers[0]
        val device = driver.device
        if (!usbManager.hasPermission(device)) {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_USB_PERMISSION), flags)
            usbManager.requestPermission(device, pi)
            onConnectionChanged(false, "Requesting USB Permission")
            return
        }
        openDevice()
    }

    private fun openDevice() {
        try {
            val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
            if (drivers.isEmpty()) {
                onConnectionChanged(false, "No driver found")
                return
            }
            val driver = drivers[0]
            val connection = usbManager.openDevice(driver.device)
            if (connection == null) {
                onConnectionChanged(false, "Failed to open USB device")
                return
            }
            val port = driver.ports[0]
            port.open(connection)
            port.setParameters(BAUD_RATE, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port.dtr = true
            port.rts = true

            serialPort = port
            ioManager = SerialInputOutputManager(port, this).also {
                Executors.newSingleThreadExecutor().submit(it)
            }
            isConnected = true
            onConnectionChanged(true, "Arduino Connected @ 115200")
        } catch (e: Exception) {
            isConnected = false
            onConnectionChanged(false, "USB Error: ${e.message}")
        }
    }

    fun sendCommand(cmd: Char) {
        val port = serialPort ?: return
        if (!isConnected) return
        try {
            port.write(byteArrayOf(cmd.code.toByte()), 200)
            onTxLogged("TX: $cmd")
        } catch (e: Exception) {
            onConnectionChanged(false, "TX failed: ${e.message}")
            disconnect()
        }
    }

    fun disconnect() {
        isConnected = false
        try {
            ioManager?.listener = null
            ioManager?.stop()
        } catch (_: Exception) {
        }
        try {
            serialPort?.close()
        } catch (_: Exception) {
        }
        ioManager = null
        serialPort = null
        onConnectionChanged(false, "Arduino Disconnected")
    }

    override fun onNewData(data: ByteArray) {
        val text = String(data, Charsets.UTF_8)
        synchronized(lineBuffer) {
            lineBuffer.append(text)
            var idx = lineBuffer.indexOf("\n")
            while (idx >= 0) {
                val line = lineBuffer.substring(0, idx).trim()
                lineBuffer.delete(0, idx + 1)
                if (line.isNotEmpty()) {
                    onLineReceived(line)
                }
                idx = lineBuffer.indexOf("\n")
            }
        }
    }

    override fun onRunError(e: Exception) {
        disconnect()
    }
}
