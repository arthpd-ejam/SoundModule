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

    private val claimedList = mutableListOf<UsbInterface>()
    private val okReads = java.util.concurrent.atomic.AtomicInteger(0)
    private val zeroReads = java.util.concurrent.atomic.AtomicInteger(0)
    private val timeouts = java.util.concurrent.atomic.AtomicInteger(0)
    private var baseStatus = ""
    private val statsTick = object : Runnable {
        override fun run() {
            if (!running) return
            onStatus("$baseStatus\nreads: ${okReads.get()} data, ${zeroReads.get()} empty, ${timeouts.get()} waits")
            main.postDelayed(this, 1000)
        }
    }

    /** Sends a harmless message to the keyboard; some firmwares only start talking after the host does. */
    private fun wake(c: UsbDeviceConnection, d: UsbDevice) {
        for (i in 0 until d.interfaceCount) {
            val f = d.getInterface(i)
            if (f.id !in claimedList.map { it.id }) continue
            val out = (0 until f.endpointCount).map { f.getEndpoint(it) }.firstOrNull {
                it.direction == UsbConstants.USB_DIR_OUT &&
                    (it.type == UsbConstants.USB_ENDPOINT_XFER_BULK || it.type == UsbConstants.USB_ENDPOINT_XFER_INT)
            } ?: continue
            // USB-MIDI packets: Control Change 123 (all notes off) on ch.1, then Active Sensing.
            val pkt = byteArrayOf(0x0B, 0xB0.toByte(), 123, 0, 0x0F, 0xFE.toByte(), 0, 0)
            val sent = c.bulkTransfer(out, pkt, pkt.size, 200)
            baseStatus += "\nwake → EP 0x%02X: %s".format(out.address, if (sent >= 0) "sent" else "failed")
            return
        }
    }
    private val threads = mutableListOf<Thread>()

    private fun open(d: UsbDevice) {
        if (running) return
        val targets = allTargets(d)
        if (targets.isEmpty()) { status("${label(d)} has no input endpoint\n${describe(d)}"); return }
        val c = usb.openDevice(d) ?: run { status("couldn't open ${label(d)}"); return }
        device = d
        conn = c
        running = true
        val notes = mutableListOf<String>()
        for (t in targets) {
            // force = true detaches the system's own driver from this interface.
            if (!c.claimInterface(t.intf, true)) {
                notes.add("if${t.intf.id}: claim failed")
                continue
            }
            claimedList.add(t.intf)
            // Select the alternate setting that actually has the endpoint.
            val alt = c.setInterface(t.intf)
            notes.add("if${t.intf.id}/alt${t.intf.alternateSetting} ${if (alt) "" else "(setInterface failed) "}EP 0x%02X".format(t.ep.address))
            threads.add(Thread({ readLoop(c, t) }, "usb-midi-in-${t.ep.address}").apply {
                priority = Thread.MAX_PRIORITY
                start()
            })
        }
        if (threads.isEmpty()) {
            stop()
            status("couldn't take over ${label(d)} (close other music apps)")
            return
        }
        baseStatus = "${label(d)} ✓ reading ${threads.size} input(s): ${notes.joinToString("; ")}\n${describe(d)}"
        wake(c, d)
        okReads.set(0); zeroReads.set(0); timeouts.set(0)
        main.removeCallbacks(statsTick)
        main.post(statsTick)
    }

    private fun readLoop(c: UsbDeviceConnection, t: Target) {
        val buf = ByteArray(max(64, t.ep.maxPacketSize))
        val streamParser = MidiParser(onMidi)
        var errors = 0
        while (running) {
            val started = SystemClock.uptimeMillis()
            val n = c.bulkTransfer(t.ep, buf, buf.size, 250)
            if (n == 0) zeroReads.incrementAndGet()
            if (n < 0) timeouts.incrementAndGet()
            if (n > 0) {
                okReads.incrementAndGet()
                errors = 0
                onRaw(buf, n)
                if (t.isMidiClass) parseUsbMidi(buf, n) else streamParser.feed(buf, 0, n)
            } else if (n < 0 && SystemClock.uptimeMillis() - started < 20) {
                // Immediate failure (not a timeout): device is probably gone.
                if (++errors > 50) {
                    main.post { status("lost connection to the USB keyboard (EP 0x%02X)".format(t.ep.address)) }
                    break
                }
                SystemClock.sleep(10)
            }
        }
    }

    /** One readable IN endpoint per interface number (using whichever alternate setting has it). */
    private fun allTargets(d: UsbDevice): List<Target> {
        val byId = linkedMapOf<Int, Target>()
        for (i in 0 until d.interfaceCount) {
            val intf = d.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE || intf.interfaceClass == UsbConstants.USB_CLASS_HUB) continue
            val ep = (0 until intf.endpointCount).map { intf.getEndpoint(it) }.firstOrNull {
                it.direction == UsbConstants.USB_DIR_IN &&
                    (it.type == UsbConstants.USB_ENDPOINT_XFER_BULK || it.type == UsbConstants.USB_ENDPOINT_XFER_INT)
            } ?: continue
            val isMidi = intf.interfaceClass == UsbConstants.USB_CLASS_AUDIO && intf.interfaceSubclass == 3
            val existing = byId[intf.id]
            if (existing == null || (isMidi && !existing.isMidiClass)) byId[intf.id] = Target(intf, ep, isMidi)
        }
        return byId.values.toList()
    }

    /** Compact dump of the device's interfaces, for troubleshooting. */
    private fun describe(d: UsbDevice): String {
        val parts = (0 until d.interfaceCount).map { i ->
            val f = d.getInterface(i)
            val eps = (0 until f.endpointCount).joinToString(",") { e ->
                val ep = f.getEndpoint(e)
                val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "in" else "out"
                val type = when (ep.type) {
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> "b"
                    UsbConstants.USB_ENDPOINT_XFER_INT -> "i"
                    UsbConstants.USB_ENDPOINT_XFER_ISOC -> "iso"
                    else -> "c"
                }
                "%02X%s%s".format(ep.address, dir, type)
            }
            "if${f.id}a${f.alternateSetting} c${f.interfaceClass}/${f.interfaceSubclass} [$eps]"
        }
        return "%04X:%04X ".format(d.vendorId, d.productId) + parts.joinToString(" ")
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
        threads.forEach { it.join(500) }
        threads.clear()
        claimedList.forEach { intf -> try { conn?.releaseInterface(intf) } catch (_: Exception) {} }
        claimedList.clear()
        try { conn?.close() } catch (_: Exception) {}
        conn = null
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
