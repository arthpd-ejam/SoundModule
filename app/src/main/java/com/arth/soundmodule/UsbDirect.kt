package com.arth.soundmodule

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.max

/**
 * Reads a USB MIDI keyboard directly through the USB host API, bypassing
 * Android's MIDI service. Used for keyboards that Android detects but
 * never delivers notes from.
 */
class UsbDirect(
    private val ctx: Context,
    private val onMidi: (status: Int, d1: Int, d2: Int) -> Unit,
    private val onRaw: (bytes: ByteArray, count: Int) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private class Target(val intf: UsbInterface, val ep: UsbEndpoint, val isMidiClass: Boolean)

    private val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    private val main = Handler(Looper.getMainLooper())
    private val permissionAction = ctx.packageName + ".USB_PERMISSION"

    private var device: UsbDevice? = null
    private var conn: UsbDeviceConnection? = null
    private var claimed: UsbInterface? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                permissionAction -> {
                    val d = intent.usbDevice()
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && d != null) open(d)
                    else status("USB access was not allowed. Tap USB direct again to retry.")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> main.postDelayed({ start() }, 500)
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val d = intent.usbDevice()
                    if (d != null && d.deviceName == device?.deviceName) {
                        stop()
                        status("USB keyboard unplugged")
                    }
                }
            }
        }
    }

    fun enable() {
        if (!registered) {
            val filter = IntentFilter().apply {
                addAction(permissionAction)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else ctx.registerReceiver(receiver, filter)
            registered = true
        }
        start()
    }

    fun disable() {
        if (registered) {
            try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}
            registered = false
        }
        stop()
    }

    fun start() {
        if (running) return
        val candidates = usb.deviceList.values.mapNotNull { d -> findTarget(d)?.let { d to it } }
        if (candidates.isEmpty()) {
            status("no USB keyboard found (plug it in with the OTG adapter)")
            return
        }
        // Prefer a real USB-MIDI class interface.
        val (d, _) = candidates.firstOrNull { it.second.isMidiClass } ?: candidates.first()
        if (!usb.hasPermission(d)) {
            status("tap OK on the \"Allow access\" popup for ${label(d)}")
            val intent = Intent(permissionAction).setPackage(ctx.packageName)
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            usb.requestPermission(d, PendingIntent.getBroadcast(ctx, 0, intent, flags))
            return
        }
        open(d)
    }

    private fun open(d: UsbDevice) {
        if (running) return
        val t = findTarget(d) ?: run { status("${label(d)} has no input endpoint"); return }
        val c = usb.openDevice(d) ?: run { status("couldn't open ${label(d)}"); return }
        // force = true detaches the system's own MIDI driver from this interface.
        if (!c.claimInterface(t.intf, true)) {
            c.close()
            status("couldn't take over ${label(d)} (close other music apps)")
            return
        }
        device = d
        conn = c
        claimed = t.intf
        running = true
        val desc = "iface ${t.intf.id} class ${t.intf.interfaceClass}/${t.intf.interfaceSubclass}, " +
            "EP 0x%02X %s".format(t.ep.address, if (t.ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) "bulk" else "int")
        status("${label(d)} ✓  ($desc)")
        thread = Thread({ readLoop(c, t) }, "usb-midi-in").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun readLoop(c: UsbDeviceConnection, t: Target) {
        val buf = ByteArray(max(64, t.ep.maxPacketSize))
        val streamParser = MidiParser(onMidi)
        var errors = 0
        while (running) {
            val started = SystemClock.uptimeMillis()
            val n = c.bulkTransfer(t.ep, buf, buf.size, 250)
            if (n > 0) {
                errors = 0
                onRaw(buf, n)
                if (t.isMidiClass) parseUsbMidi(buf, n) else streamParser.feed(buf, 0, n)
            } else if (n < 0 && SystemClock.uptimeMillis() - started < 20) {
                // Immediate failure (not a timeout): device is probably gone.
                if (++errors > 50) {
                    running = false
                    main.post { status("lost connection to the USB keyboard") }
                    break
                }
                SystemClock.sleep(10)
            }
        }
    }

    /** USB-MIDI 1.0 event packets: 4 bytes each, low nibble of byte 0 = code index. */
    private fun parseUsbMidi(b: ByteArray, n: Int) {
        var i = 0
        while (i + 3 < n) {
            val cin = b[i].toInt() and 0x0F
            val s = b[i + 1].toInt() and 0xFF
            val d1 = b[i + 2].toInt() and 0x7F
            val d2 = b[i + 3].toInt() and 0x7F
            when (cin) {
                0x8, 0x9, 0xA, 0xB, 0xE -> onMidi(s, d1, d2)
                0xC, 0xD -> onMidi(s, d1, 0)
            }
            i += 4
        }
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
        try { claimed?.let { conn?.releaseInterface(it) } } catch (_: Exception) {}
        try { conn?.close() } catch (_: Exception) {}
        conn = null
        claimed = null
        device = null
    }

    private fun findTarget(d: UsbDevice): Target? {
        var fallback: Target? = null
        for (i in 0 until d.interfaceCount) {
            val intf = d.getInterface(i)
            val ep = (0 until intf.endpointCount).map { intf.getEndpoint(it) }.firstOrNull {
                it.direction == UsbConstants.USB_DIR_IN &&
                    (it.type == UsbConstants.USB_ENDPOINT_XFER_BULK || it.type == UsbConstants.USB_ENDPOINT_XFER_INT)
            } ?: continue
            val isMidi = intf.interfaceClass == UsbConstants.USB_CLASS_AUDIO && intf.interfaceSubclass == 3
            if (isMidi) return Target(intf, ep, true)
            // Skip mass storage / hubs; anything else with an IN endpoint is a fallback guess.
            if (fallback == null && intf.interfaceClass != UsbConstants.USB_CLASS_MASS_STORAGE &&
                intf.interfaceClass != UsbConstants.USB_CLASS_HUB) {
                fallback = Target(intf, ep, false)
            }
        }
        return fallback
    }

    private fun label(d: UsbDevice): String =
        d.productName?.takeIf { it.isNotBlank() }
            ?: "USB device %04X:%04X".format(d.vendorId, d.productId)

    private fun status(s: String) = main.post { onStatus(s) }

    @Suppress("DEPRECATION")
    private fun Intent.usbDevice(): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else getParcelableExtra(UsbManager.EXTRA_DEVICE)
}
