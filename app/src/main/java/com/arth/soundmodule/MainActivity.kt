package com.arth.soundmodule

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.provider.Settings
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private data class Preset(val index: Int, val bank: Int, val number: Int, val name: String) {
        val label: String
            get() = if (bank == 128) "Drums · $name" else "%03d  %s".format(number + 1, name)
    }

    private data class FontEntry(val key: String, val label: String, val file: File?)

    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())

    private lateinit var tvKeyboard: TextView
    private lateinit var tvLast: TextView
    private lateinit var tvAudio: TextView
    private lateinit var tvMidi: TextView
    private lateinit var spFont: Spinner
    private lateinit var etSearch: EditText
    private lateinit var lvPresets: ListView
    private lateinit var spVelocity: Spinner
    private lateinit var sbVolume: SeekBar

    private var fonts = listOf<FontEntry>()
    private var currentFontKey: String? = null
    private var presets = listOf<Preset>()
    private var visible = listOf<Preset>()
    private var currentPreset = 0
    private var loading = false
    private var ignoreFontSelection = false

    @Volatile private var velocityMode = 0

    // MIDI
    private var midiManager: MidiManager? = null

    /** One open keyboard (or other MIDI source) and all of its output ports. */
    private class OpenMidi(val name: String, val device: MidiDevice, val ports: List<Pair<MidiOutputPort, MidiReceiver>>)
    private val openMidi = mutableMapOf<Int, OpenMidi>()
    private val opening = mutableSetOf<Int>()

    // MIDI monitor (diagnostics)
    private val midiCount = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var lastRaw = ""
    @Volatile private var monitorPosted = false

    private fun makeReceiver(): MidiReceiver {
        val parser = MidiParser { status, d1, d2 -> handleMidi(status, d1, d2) }
        return object : MidiReceiver() {
            override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
                recordRaw(msg, offset, count)
                parser.feed(msg, offset, count)
            }
        }
    }

    /** Feeds the on-screen MIDI monitor (ignores clock/active-sensing bytes). */
    private fun recordRaw(msg: ByteArray, offset: Int, count: Int) {
        if (count <= 0 || (msg[offset].toInt() and 0xFF) >= 0xF8) return
        val sb = StringBuilder()
        for (i in offset until offset + min(count, 8)) sb.append("%02X ".format(msg[i].toInt() and 0xFF))
        midiCount.incrementAndGet()
        lastRaw = sb.toString().trim()
        postMonitor()
        if (setupOpen) { val r = lastRaw; main.post { setupView?.onRaw(r) } }
    }

    // ---------------------------------------------------------------- USB direct mode

    private var usbDirect: UsbDirect? = null
    private var usbDirectOn = false
    private var usbDirectStatus: String? = null

    private fun setUsbDirect(on: Boolean) {
        usbDirectOn = on
        prefs.edit().putBoolean("usbDirect", on).apply()
        if (on) {
            // Release Android's MIDI connection to USB devices so we can take them over.
            val usbIds = openMidi.filter { it.value.device.info.type == MidiDeviceInfo.TYPE_USB }.keys.toList()
            usbIds.forEach { id -> openMidi.remove(id)?.let { close(it) } }
            val u = usbDirect ?: UsbDirect(
                this,
                onMidi = { st, d1, d2 -> handleMidi(st, d1, d2) },
                onRaw = { b, n -> recordRaw(b, 0, n) },
                onStatus = { msg -> usbDirectStatus = msg; updateKeyboardStatus(null) },
            ).also { usbDirect = it }
            usbDirectStatus = "starting…"
            u.enable()
        } else {
            usbDirect?.disable()
            usbDirectStatus = null
            connectAll()
        }
        updateKeyboardStatus(null)
    }

    private fun postMonitor() {
        if (monitorPosted) return
        monitorPosted = true
        main.postDelayed({
            monitorPosted = false
            tvMidi.text = "MIDI in: ${midiCount.get()} messages · last: $lastRaw"
        }, 60)
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val content = layoutInflater.inflate(R.layout.activity_main, null)
        tutorial = TutorialView(this, tutorialHost).apply { visibility = View.GONE }
        rootFrame = android.widget.FrameLayout(this).apply {
            addView(content)
            addView(tutorial)
        }
        setContentView(rootFrame)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        tvKeyboard = findViewById(R.id.tvKeyboard)
        tvLast = findViewById(R.id.tvLast)
        tvAudio = findViewById(R.id.tvAudio)
        tvMidi = findViewById(R.id.tvMidi)
        spFont = findViewById(R.id.spFont)
        etSearch = findViewById(R.id.etSearch)
        lvPresets = findViewById(R.id.lvPresets)
        spVelocity = findViewById(R.id.spVelocity)
        sbVolume = findViewById(R.id.sbVolume)

        val audioOk = NativeEngine.start()
        applySoundSettings()
        tvAudio.text = if (audioOk) NativeEngine.audioInfo() else "Audio: failed to start"

        setupVelocity()
        setupVolume()
        setupTranspose()
        setupSongs()
        tvKeyboard.setOnClickListener { setDetails(!showDetails) }
        setupButtons()
        setupPresetList()
        setupFonts()
        setupMidi()
        setDetails(prefs.getBoolean("details", false))
        if (LEARN_ONLY) {
            content.visibility = View.GONE
            setTranspose(0)
            openTutorial()
            if (!prefs.getBoolean("setupSeen", false)) {
                prefs.edit().putBoolean("setupSeen", true).apply()
                main.postDelayed({ closeBrowser(); openSetup() }, 600)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (gameOpen) { closeNoteGame(); return }
        if (setupOpen) { closeSetup(); return }
        if (settingsOpen) { closeSettings(); return }
        if (LEARN_ONLY && !browserOpen) { finish(); return }
        if (browserOpen) {
            closeBrowser()
            if (tutorialOpen && !tutorial.hasSong && !LEARN_ONLY) closeTutorial()
            return
        }
        if (tutorialOpen) { closeTutorial(); return }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /** Android opens the app (and grants USB access) when a USB keyboard is plugged in. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            main.postDelayed({
                if (usbDirectOn) usbDirect?.start() ?: setUsbDirect(true) else connectAll()
            }, 400)
        }
    }

    override fun onDestroy() {
        tutorial.stop()
        stopBleScan()
        usbDirect?.disable()
        closeMidi()
        NativeEngine.allNotesOff()
        NativeEngine.stop()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- MIDI

    @Suppress("DEPRECATION")
    private fun setupMidi() {
        val mm = getSystemService(Context.MIDI_SERVICE) as? MidiManager
        if (mm == null) {
            keyboardText = "Keyboard: this phone has no MIDI support"
            return
        }
        midiManager = mm
        mm.registerDeviceCallback(object : MidiManager.DeviceCallback() {
            override fun onDeviceAdded(device: MidiDeviceInfo) = connectAll()
            override fun onDeviceRemoved(device: MidiDeviceInfo) {
                openMidi.remove(device.id)?.let { close(it) }
                NativeEngine.allNotesOff()
                connectAll()
            }
        }, main)
        usbDirectOn = prefs.getBoolean("usbDirect", true)
        findViewById<CheckBox>(R.id.cbUsbDirect).apply {
            isChecked = usbDirectOn
            setOnCheckedChangeListener { _, checked -> setUsbDirect(checked) }
        }
        connectAll()
        if (usbDirectOn) setUsbDirect(true)
        autoConnectBluetooth()
    }

    @Suppress("DEPRECATION")
    private fun allDevices(): List<MidiDeviceInfo> {
        val mm = midiManager ?: return emptyList()
        return if (Build.VERSION.SDK_INT >= 33) mm.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM).toList()
               else mm.devices.toList()
    }

    /** Opens every MIDI source with at least one output port and listens on all its ports. */
    private fun connectAll() {
        val mm = midiManager ?: return
        for (info in allDevices()) {
            if (info.outputPortCount == 0 || info.id in openMidi || info.id in opening) continue
            // Bluetooth keyboards are connected explicitly via the Bluetooth button.
            if (info.type == MidiDeviceInfo.TYPE_BLUETOOTH) continue
            // In USB direct mode the app reads USB keyboards itself.
            if (usbDirectOn && info.type == MidiDeviceInfo.TYPE_USB) continue
            opening.add(info.id)
            val name = deviceName(info)
            mm.openDevice(info, { device ->
                opening.remove(info.id)
                if (device == null) {
                    updateKeyboardStatus("couldn't open $name")
                    return@openDevice
                }
                val ports = openAllOutputPorts(device)
                if (ports.isEmpty()) {
                    device.close()
                    updateKeyboardStatus("$name is busy (close other music apps)")
                    return@openDevice
                }
                openMidi[info.id] = OpenMidi(name, device, ports)
                updateKeyboardStatus(null)
            }, main)
        }
        updateKeyboardStatus(null)
    }

    private fun openAllOutputPorts(device: MidiDevice): List<Pair<MidiOutputPort, MidiReceiver>> =
        device.info.ports
            .filter { it.type == MidiDeviceInfo.PortInfo.TYPE_OUTPUT }
            .mapNotNull { pi ->
                device.openOutputPort(pi.portNumber)?.let { port ->
                    val r = makeReceiver()
                    port.connect(r)
                    port to r
                }
            }

    // ---------------------------------------------------------------- Bluetooth MIDI

    private val btRequestScan = 7
    private val btRequestAuto = 8
    private val bleMidiUuid: ParcelUuid = ParcelUuid.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")
    private var scanCallback: ScanCallback? = null
    private var scanDialog: AlertDialog? = null

    private fun btPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasBtPermissions() =
        btPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun btAdapter() = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun onBluetoothClicked() {
        if (!hasBtPermissions()) {
            requestPermissions(btPermissions(), btRequestScan)
            return
        }
        startBleScan()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == btRequestScan) {
            if (hasBtPermissions()) startBleScan()
            else Toast.makeText(this, "Allow \"Nearby devices\" so the app can find your Bluetooth keyboard", Toast.LENGTH_LONG).show()
        }
    }

    /** Reconnects to the last Bluetooth keyboard on app start. */
    @SuppressLint("MissingPermission")
    private fun autoConnectBluetooth() {
        val address = prefs.getString("btAddress", null) ?: return
        if (!hasBtPermissions()) return
        val adapter = btAdapter() ?: return
        if (!adapter.isEnabled) return
        val dev = try { adapter.getRemoteDevice(address) } catch (_: Exception) { return }
        connectBluetooth(dev, prefs.getString("btName", null) ?: "Bluetooth keyboard")
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        val adapter = btAdapter()
        if (adapter == null) {
            Toast.makeText(this, "This phone has no Bluetooth", Toast.LENGTH_LONG).show()
            return
        }
        if (!adapter.isEnabled) {
            Toast.makeText(this, "Turn on Bluetooth first", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: return
        stopBleScan()

        val found = mutableListOf<BluetoothDevice>()
        val labels = mutableListOf<String>()
        val listAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device
                val name = result.scanRecord?.deviceName ?: (try { d.name } catch (_: Exception) { null }) ?: return
                val isMidi = result.scanRecord?.serviceUuids?.contains(bleMidiUuid) == true ||
                    name.contains("MIDI", ignoreCase = true)
                if (!isMidi) return
                runOnUiThread {
                    if (found.none { it.address == d.address }) {
                        found.add(d)
                        labels.add(name)
                        listAdapter.notifyDataSetChanged()
                        scanDialog?.setTitle("Tap your keyboard to connect")
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                runOnUiThread { scanDialog?.setTitle("Bluetooth scan failed (error $errorCode)") }
            }
        }
        scanCallback = cb
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, cb)

        scanDialog = AlertDialog.Builder(this)
            .setTitle("Searching for Bluetooth MIDI…")
            .setAdapter(listAdapter) { _, which ->
                stopBleScan()
                found.getOrNull(which)?.let { connectBluetooth(it, labels[which]) }
            }
            .setNegativeButton("Cancel") { _, _ -> stopBleScan() }
            .setOnDismissListener { stopBleScan() }
            .show()
        main.postDelayed({
            if (scanCallback === cb) {
                stopBleScan()
                if (found.isEmpty()) scanDialog?.setTitle("No Bluetooth MIDI keyboard found. Is the keyboard on?")
            }
        }, 20_000)
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        val cb = scanCallback ?: return
        scanCallback = null
        try { btAdapter()?.bluetoothLeScanner?.stopScan(cb) } catch (_: Exception) {}
    }

    private fun connectBluetooth(dev: BluetoothDevice, name: String) {
        val mm = midiManager ?: return
        keyboardText = "Keyboard: connecting to $name (Bluetooth)…"
        mm.openBluetoothDevice(dev, { device ->
            if (device == null) {
                updateKeyboardStatus("couldn't connect to $name over Bluetooth")
                return@openBluetoothDevice
            }
            val ports = openAllOutputPorts(device)
            if (ports.isEmpty()) {
                try { device.close() } catch (_: Exception) {}
                updateKeyboardStatus("$name connected but has no MIDI output")
                return@openBluetoothDevice
            }
            openMidi.remove(device.info.id)?.let { close(it) }
            openMidi[device.info.id] = OpenMidi("$name (Bluetooth)", device, ports)
            prefs.edit().putString("btAddress", dev.address).putString("btName", name).apply()
            updateKeyboardStatus(null)
        }, main)
    }

    private fun updateKeyboardStatus(problem: String?) {
        val names = openMidi.values.map { "${it.name} (${it.ports.size} port${if (it.ports.size == 1) "" else "s"})" }
        if (usbDirectOn) {
            val extra = when {
                problem != null -> "\n$problem"
                names.isNotEmpty() -> "\nAlso: ${names.joinToString(", ")} ✓"
                else -> ""
            }
            keyboardText = "USB direct: ${usbDirectStatus ?: "…"}$extra"
            return
        }
        keyboardText = when {
            problem != null -> "Keyboard: $problem"
            names.isNotEmpty() -> "Keyboard: ${names.joinToString(", ")} ✓"
            opening.isNotEmpty() -> "Keyboard: connecting…"
            allDevices().isEmpty() -> "Keyboard: not connected (plug it in with an OTG adapter)"
            else -> "Keyboard: found ${allDevices().size} MIDI device(s), none sends notes"
        }
    }

    private fun close(m: OpenMidi) {
        for ((port, r) in m.ports) {
            try { port.disconnect(r) } catch (_: Exception) {}
            try { port.close() } catch (_: Exception) {}
        }
        try { m.device.close() } catch (_: Exception) {}
    }

    private fun closeMidi() {
        openMidi.values.forEach { close(it) }
        openMidi.clear()
    }

    private fun deviceName(info: MidiDeviceInfo): String {
        val p = info.properties
        return p.getString(MidiDeviceInfo.PROPERTY_NAME)
            ?: p.getString(MidiDeviceInfo.PROPERTY_PRODUCT)
            ?: "MIDI device"
    }


    /** Called on the MIDI thread. Every keyboard channel plays the selected sound. */
    private fun handleMidi(status: Int, d1: Int, d2: Int) {
        if (setupOpen) main.post { setupView?.onMidi(status, d1, d2) }
        if (tutorialOpen && (status and 0xF0) == 0xB0) main.post { tutorial.userControl(d1, d2) }
        when (status and 0xF0) {
            0x90 -> if (d2 == 0) releaseKey(d1) else {
                val k = (d1 + transpose).coerceIn(0, 127)
                held[d1] = k
                val out = mapVelocity(d2)
                NativeEngine.noteOn(k, out)
                showLastNote(k, d2, out)
                if (gameOpen) main.post { noteGame?.onKey(d1) }
                else if (tutorialOpen) main.post { tutorial.userNoteOn(d1, out) }
            }
            0x80 -> releaseKey(d1)
            0xB0 -> NativeEngine.control(d1, d2)
            0xE0 -> NativeEngine.pitchBend(d1 or (d2 shl 7))
        }
    }

    /** Releases the note that was actually started for this key, even if transpose changed meanwhile. */
    private fun releaseKey(key: Int) {
        val k = held[key].takeIf { it >= 0 } ?: (key + transpose).coerceIn(0, 127)
        held[key] = -1
        NativeEngine.noteOff(k)
        if (tutorialOpen) main.post { tutorial.userNoteOff(key) }
    }

    private var lastUiUpdate = 0L
    private fun showLastNote(key: Int, inVel: Int, outVel: Int) {
        val now = System.currentTimeMillis()
        if (now - lastUiUpdate < 50) return
        lastUiUpdate = now
        val text = "Last note: ${noteName(key)}  ·  velocity in $inVel → out $outVel"
        main.post { tvLast.text = text }
    }

    private fun noteName(key: Int): String {
        val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        return names[key % 12] + (key / 12 - 1)
    }


    // ---------------------------------------------------------------- compact status / details

    private var keyboardFull = ""
    private var showDetails = false
    private var keyboardText: String
        get() = keyboardFull
        set(v) { keyboardFull = v; renderKeyboard() }

    private fun renderKeyboard() {
        tvKeyboard.text = if (showDetails) keyboardFull else shortKeyboard(keyboardFull)
        val short = shortKeyboard(keyboardFull).lines().first().removePrefix("Keyboard: ")
        val connected = isKeyboardConnected()
        if (::tutorial.isInitialized) tutorial.setKeyboardStatus(if (connected) short else "No keyboard", connected)
        settingsKeyboardStatus?.text = short
    }

    private fun shortKeyboard(full: String): String {
        val lines = full.lines()
        val first = lines.firstOrNull() ?: return ""
        val ports = Regex(" \\(\\d+ ports?\\)")
        val usb = Regex("^USB direct: (.+?) ✓").find(first)
        val main = if (usb != null) "Keyboard: ${usb.groupValues[1]} ✓ (USB)" else first.replace(ports, "")
        val also = lines.firstOrNull { it.startsWith("Also: ") }?.replace(ports, "")
        return if (also != null) "$main\n$also" else main
    }

    private fun setDetails(on: Boolean) {
        showDetails = on
        prefs.edit().putBoolean("details", on).apply()
        val vis = if (on) View.VISIBLE else View.GONE
        tvMidi.visibility = vis
        tvAudio.visibility = vis
        renderKeyboard()
    }

    // ---------------------------------------------------------------- transpose

    @Volatile private var transpose = 0
    private val held = IntArray(128) { -1 }
    private lateinit var tvTranspose: TextView

    private fun setupTranspose() {
        tvTranspose = findViewById(R.id.tvTranspose)
        findViewById<Button>(R.id.btnTrDown).setOnClickListener { setTranspose(transpose - 1) }
        findViewById<Button>(R.id.btnTrUp).setOnClickListener { setTranspose(transpose + 1) }
        tvTranspose.setOnClickListener { setTranspose(0) }
        setTranspose(prefs.getInt("transpose", 0))
    }

    private fun setTranspose(v: Int) {
        transpose = v.coerceIn(-24, 24)
        prefs.edit().putInt("transpose", transpose).apply()
        tvTranspose.text = if (transpose > 0) "+$transpose" else "$transpose"
    }

    // ---------------------------------------------------------------- song presets

    private data class Song(
        val name: String, val fontKey: String, val bank: Int, val number: Int,
        val soundName: String, val transpose: Int, val volume: Int, val velocityMode: Int,
        val midi: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("name", name).put("font", fontKey).put("bank", bank).put("number", number)
            .put("sound", soundName).put("transpose", transpose).put("volume", volume).put("velocity", velocityMode)
            .apply { if (midi != null) put("midi", midi) }

        companion object {
            fun fromJson(o: JSONObject) = Song(
                o.getString("name"), o.optString("font", "builtin"), o.optInt("bank"), o.optInt("number"),
                o.optString("sound"), o.optInt("transpose"), o.optInt("volume", 80), o.optInt("velocity"),
                o.optString("midi").takeIf { it.isNotEmpty() },
            )
        }
    }

    private var songs = mutableListOf<Song>()
    private var currentSong: String? = null
    private var pendingSong: Song? = null
    private lateinit var btnSongs: Button

    private fun setupSongs() {
        btnSongs = findViewById(R.id.btnSongs)
        songs = try {
            val arr = JSONArray(prefs.getString("songs", "[]"))
            (0 until arr.length()).map { Song.fromJson(arr.getJSONObject(it)) }.toMutableList()
        } catch (_: Exception) { mutableListOf() }
        currentSong = prefs.getString("currentSong", null)?.takeIf { n -> songs.any { it.name == n } }
        updateSongButton()
        btnSongs.setOnClickListener { showSongs() }
        findViewById<Button>(R.id.btnSaveSong).setOnClickListener { saveSongDialog() }
        findViewById<Button>(R.id.btnLearn).setOnClickListener { openTutorial() }
        tutorialMidiKey = prefs.getString("tutorialMidi", null)
    }

    private fun persistSongs() {
        val arr = JSONArray()
        songs.sortedBy { it.name.lowercase() }.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("songs", arr.toString()).putString("currentSong", currentSong).apply()
    }

    private fun updateSongButton() {
        btnSongs.text = when {
            currentSong != null -> "♪ $currentSong"
            songs.isEmpty() -> "Songs (none saved yet)"
            else -> "Songs (${songs.size}) ▾"
        }
    }

    private fun showSongs() {
        if (songs.isEmpty()) {
            Toast.makeText(this, "Pick a sound and settings, then tap \"Save song\"", Toast.LENGTH_LONG).show()
            return
        }
        val sorted = songs.sortedBy { it.name.lowercase() }
        val labels = sorted.map { s ->
            val tr = if (s.transpose != 0) "  ·  transpose ${if (s.transpose > 0) "+" else ""}${s.transpose}" else ""
            val lesson = if (s.midi != null) "  ·  🎹 lesson" else ""
            "${s.name}\n${s.soundName}$tr$lesson"
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Songs  (long-press to edit)")
            .setItems(labels.toTypedArray()) { _, which -> applySong(sorted[which]) }
            .setNegativeButton("Close", null)
            .create()
        dialog.setOnShowListener {
            dialog.listView.setOnItemLongClickListener { _, _, pos, _ ->
                dialog.dismiss()
                editSongDialog(sorted[pos])
                true
            }
        }
        dialog.show()
    }

    private fun editSongDialog(song: Song) {
        AlertDialog.Builder(this)
            .setTitle(song.name)
            .setItems(arrayOf("Update with current settings", "Rename", "Delete")) { _, which ->
                when (which) {
                    0 -> { captureSong(song.name)?.let { upsertSong(it, replacing = song.name) } }
                    1 -> nameDialog("Rename song", song.name) { newName ->
                        upsertSong(song.copy(name = newName), replacing = song.name)
                    }
                    2 -> AlertDialog.Builder(this)
                        .setMessage("Delete \"${song.name}\"?")
                        .setPositiveButton("Delete") { _, _ ->
                            songs.removeAll { it.name == song.name }
                            if (currentSong == song.name) currentSong = null
                            persistSongs(); updateSongButton()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .show()
    }

    private fun saveSongDialog() {
        nameDialog("Save song", currentSong ?: "") { name ->
            val exists = songs.any { it.name.equals(name, ignoreCase = true) }
            val song = captureSong(name) ?: return@nameDialog
            if (exists) {
                AlertDialog.Builder(this)
                    .setMessage("\"$name\" already exists. Replace it with the current settings?")
                    .setPositiveButton("Replace") { _, _ -> upsertSong(song, replacing = name) }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else upsertSong(song, replacing = null)
        }
    }

    private fun nameDialog(title: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            setSelection(initial.length)
            hint = "Song name"
            setSingleLine()
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("OK") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) onOk(n)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Snapshot of the current sound + settings. */
    private fun captureSong(name: String): Song? {
        val font = currentFontKey ?: return null
        val p = presets.firstOrNull { it.index == currentPreset } ?: return null
        return Song(name, font, p.bank, p.number, p.name, transpose, sbVolume.progress, velocityMode, tutorialMidiKey)
    }

    private fun upsertSong(song: Song, replacing: String?) {
        songs.removeAll { it.name.equals(replacing ?: song.name, ignoreCase = true) || it.name.equals(song.name, ignoreCase = true) }
        songs.add(song)
        currentSong = song.name
        persistSongs()
        updateSongButton()
        Toast.makeText(this, "Saved \"${song.name}\"", Toast.LENGTH_SHORT).show()
    }

    private fun applySong(song: Song) {
        if (song.midi != null) loadTutorialSong(song.midi)
        currentSong = song.name
        persistSongs()
        updateSongButton()
        setTranspose(song.transpose)
        sbVolume.progress = song.volume
        prefs.edit().putInt("volume", song.volume).apply()
        spVelocity.setSelection(song.velocityMode.coerceIn(0, velocityModes.size - 1))
        val idx = fonts.indexOfFirst { it.key == song.fontKey }
        if (idx < 0) {
            Toast.makeText(this, "The SoundFont for this song is missing", Toast.LENGTH_LONG).show()
            return
        }
        if (song.fontKey == currentFontKey) {
            selectSongSound(song)
        } else {
            pendingSong = song
            ignoreFontSelection = true
            spFont.setSelection(idx, false)
            main.post { ignoreFontSelection = false }
            loadFont(fonts[idx])
        }
    }

    private fun selectSongSound(song: Song) {
        val p = presets.firstOrNull { it.bank == song.bank && it.number == song.number }
            ?: presets.firstOrNull { it.name == song.soundName }
        if (p == null) {
            Toast.makeText(this, "Sound \"${song.soundName}\" not found", Toast.LENGTH_LONG).show()
            return
        }
        if (etSearch.text.isNotEmpty()) etSearch.setText("")
        selectPreset(p.index)
        val pos = visible.indexOfFirst { it.index == p.index }
        if (pos >= 0) lvPresets.setSelection(pos)
        tvLast.text = "♪ ${song.name} — ${p.name}"
    }





    // ---------------------------------------------------------------- note reading game & saving recordings

    private var noteGame: NoteGameView? = null
    @Volatile private var gameOpen = false

    private fun openNoteGame() {
        val g = noteGame ?: NoteGameView(this, prefs,
            playNote = { k -> NativeEngine.noteOn(k, 90); main.postDelayed({ NativeEngine.noteOff(k) }, 700) },
            onClose = { closeNoteGame() }).also {
            noteGame = it
            rootFrame.addView(it)
        }
        g.visibility = View.VISIBLE
        g.bringToFront()
        gameOpen = true
        g.start()
    }

    private fun closeNoteGame() {
        gameOpen = false
        noteGame?.visibility = View.GONE
    }

    /** Saves a recording to Downloads (Android 10+) and to "My files" so it can be opened as a lesson. */
    private fun saveTake(midi: ByteArray, title: String) {
        val safe = title.replace(Regex("[^A-Za-z0-9._ ()-]"), "_") + ".mid"
        var where = ""
        try {
            File(midiDir(), safe).writeBytes(midi)
            where = "My files"
        } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, safe)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "audio/midi")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/Yohan's Piano App")
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(midi) }
                    where += (if (where.isEmpty()) "" else " and ") + "Downloads/Yohan's Piano App"
                }
            } catch (_: Exception) {}
        }
        Toast.makeText(this, if (where.isEmpty()) "Couldn't save the recording" else "Saved to $where", Toast.LENGTH_LONG).show()
    }

    // ---------------------------------------------------------------- keyboard setup & test page

    private var setupView: KeyboardSetupView? = null
    @Volatile private var setupOpen = false

    private fun isKeyboardConnected() =
        openMidi.isNotEmpty() || (usbDirectOn && usbDirectStatus?.contains("✓") == true)

    private val setupTick = object : Runnable {
        override fun run() {
            if (!setupOpen) return
            setupView?.refresh()
            main.postDelayed(this, 800)
        }
    }

    private val setupHost = object : KeyboardSetupView.Host {
        override fun setupStatus() = shortKeyboard(keyboardFull).lines().first().removePrefix("Keyboard: ")
            .removePrefix("USB direct: ")
        override fun setupConnected() = isKeyboardConnected()
        override fun setupUsbDirect() = usbDirectOn
        override fun setupSetUsbDirect(on: Boolean) = setUsbDirect(on)
        override fun setupBluetooth() = onBluetoothClicked()
        override fun setupReconnect() {
            if (usbDirectOn) { usbDirect?.stop(); usbDirect?.start() } else { closeMidi(); connectAll() }
        }
        override fun setupBluetoothConnected() = openMidi.values.any { it.device.info.type == MidiDeviceInfo.TYPE_BLUETOOTH }
        override fun setupDevicesSeen(): Int {
            val usb = (getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager)?.deviceList?.size ?: 0
            return allDevices().size + usb
        }
        override fun setupVelocityMode() = velocityMode
        override fun setupSetVelocityMode(mode: Int) { velocityMode = mode; prefs.edit().putInt("velocityMode", mode).apply() }
        override fun setupKeyboardSize() = prefs.getInt("kbSize", 61)
        override fun setupSetKeyboardSize(size: Int) { prefs.edit().putInt("kbSize", size).apply(); tutorial.applySettings() }
        override fun setupDiagnostics(): String {
            val usbMgr = getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager
            val usbList = usbMgr?.deviceList?.values?.joinToString("; ") {
                "%s %04X:%04X".format(it.productName ?: "?", it.vendorId, it.productId)
            } ?: "-"
            val midiList = allDevices().joinToString("; ") { "${deviceName(it)} (type ${it.type}, out ${it.outputPortCount})" }
            val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }
            return "Yohan's Piano App $ver\n" +
                "Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
                "Status: ${keyboardFull.replace("\n", " | ")}\n" +
                "USB direct: $usbDirectOn / ${usbDirectStatus ?: "-"}\n" +
                "USB devices: $usbList\n" +
                "Android MIDI devices: $midiList\n" +
                "Open: ${openMidi.values.joinToString { it.name }}\n" +
                "MIDI messages: ${midiCount.get()} last: $lastRaw\n" +
                "${NativeEngine.audioInfo()}\n" +
                "Velocity mode ${velocityMode}, keyboard ${prefs.getInt("kbSize", 61)} keys"
        }
        override fun setupClose() = closeSetup()
    }

    private fun openSetup() {
        val v = setupView ?: KeyboardSetupView(this, setupHost).also {
            setupView = it
            rootFrame.addView(it)
        }
        v.bringToFront()
        v.visibility = View.VISIBLE
        setupOpen = true
        v.refresh()
        main.removeCallbacks(setupTick)
        main.post(setupTick)
    }

    private fun closeSetup() {
        setupOpen = false
        setupView?.visibility = View.GONE
        main.removeCallbacks(setupTick)
        if (::tutorial.isInitialized) tutorial.applySettings()
    }

    // ---------------------------------------------------------------- Learn-only app: settings

    private val LEARN_ONLY = true

    /** Sounds offered in Learn mode: label, GM bank, GM program (0-based). */
    private val learnSounds = listOf(
        Triple("Grand Piano", 0, 0), Triple("Bright Piano", 0, 1), Triple("Electric Piano", 0, 4),
        Triple("FM Piano", 0, 5), Triple("Church Organ", 0, 19), Triple("Organ", 0, 16),
        Triple("Strings", 0, 48), Triple("Choir", 0, 52),
    )

    /** Reverb and the separate volumes for the player's notes and the app's notes. */
    private fun applySoundSettings() {
        fun curve(p: Int) = (p / 100f).let { it * it }
        NativeEngine.setChannelVolume(0, curve(prefs.getInt("volMine", 100)))
        NativeEngine.setChannelVolume(1, curve(prefs.getInt("volApp", 75)))
        when (prefs.getInt("reverb", 1)) {
            0 -> NativeEngine.setReverb(0f, 0.5f)
            1 -> NativeEngine.setReverb(0.18f, 0.45f)
            2 -> NativeEngine.setReverb(0.28f, 0.75f)
            else -> NativeEngine.setReverb(0.38f, 0.95f)
        }
    }

    private fun applyLearnSound() {
        val (_, bank, number) = learnSounds[prefs.getInt("learnSound", 0).coerceIn(0, learnSounds.size - 1)]
        if (currentFontKey != builtInKey) {
            fonts.firstOrNull { it.key == builtInKey }?.let { loadFont(it) }
            return
        }
        presets.firstOrNull { it.bank == bank && it.number == number }?.let { selectPreset(it.index) }
    }

    private var settings: SettingsView? = null
    private var settingsKeyboardStatus: TextView? = null
    private val settingsOpen get() = settings?.visibility == View.VISIBLE

    private fun openSettings() {
        val v = settings ?: SettingsView(this) { closeSettings() }.also {
            settings = it
            rootFrame.addView(it)
        }
        v.clear()
        v.section("Keyboard")
        settingsKeyboardStatus = v.status("Connection", shortKeyboard(keyboardFull).lines().first().removePrefix("Keyboard: "),
            listOf("Test & setup…" to { closeSettings(); openSetup() }, "Bluetooth…" to { onBluetoothClicked() }))
        v.toggle("USB direct", usbDirectOn) { setUsbDirect(it) }
        v.note("Keep on for USB keyboards like the GMB BX1. Turn off only if your USB keyboard stops working.")
        val sizes = listOf(49, 61, 76, 88)
        v.options("My keyboard", sizes.map { "$it keys" }, sizes.indexOf(prefs.getInt("kbSize", 61)).coerceAtLeast(1)) {
            prefs.edit().putInt("kbSize", sizes[it]).apply(); tutorial.applySettings()
        }
        v.options("Notes outside my keys", listOf("Move into range", "Leave as written"), if (prefs.getBoolean("foldNotes", true)) 0 else 1) {
            prefs.edit().putBoolean("foldNotes", it == 0).apply(); tutorial.applySettings()
        }
        v.note("Songs written for 88 keys: notes you don't have are moved up/down an octave (marked ▲/▼).")
        v.options("Screen shows", listOf("My whole keyboard", "Zoom to song"), if (prefs.getBoolean("zoomToSong", false)) 1 else 0) {
            prefs.edit().putBoolean("zoomToSong", it == 1).apply(); tutorial.applySettings()
        }
        v.options("Velocity", velocityModes.map { it.substringBefore(" (") }, velocityMode) {
            velocityMode = it; prefs.edit().putInt("velocityMode", it).apply()
        }

        v.section("Sound")
        v.options("Instrument", learnSounds.map { it.first }, prefs.getInt("learnSound", 0)) {
            prefs.edit().putInt("learnSound", it).apply(); applyLearnSound()
        }
        v.slider("Volume", prefs.getInt("volume", 80), 100) {
            applyVolume(it); prefs.edit().putInt("volume", it).apply()
        }
        v.slider("My hand volume", prefs.getInt("volMine", 100), 100) {
            prefs.edit().putInt("volMine", it).apply(); applySoundSettings()
        }
        v.slider("Other hand volume", prefs.getInt("volApp", 75), 100) {
            prefs.edit().putInt("volApp", it).apply(); applySoundSettings()
        }
        v.note("\"Other hand\" is what the app plays for you (the hand you're not practicing, or Watch mode).")
        v.options("Reverb", listOf("Off", "Room", "Hall", "Church"), prefs.getInt("reverb", 1)) {
            prefs.edit().putInt("reverb", it).apply(); applySoundSettings()
        }
        v.toggle("Effect sounds", prefs.getBoolean("fxSounds", true)) {
            prefs.edit().putBoolean("fxSounds", it).apply(); tutorial.applySettings()
        }

        v.section("Practice")
        val goals = listOf(0, 5, 10, 15, 20, 30)
        v.options("Daily goal", goals.map { if (it == 0) "Off" else "$it min" }, goals.indexOf(prefs.getInt("dailyGoalMin", 15)).coerceAtLeast(0)) {
            prefs.edit().putInt("dailyGoalMin", goals[it]).apply(); tutorial.applySettings()
        }
        v.options("Note names", listOf("Off", "C D E", "Do Re Mi"), prefs.getInt("noteNames", 1)) {
            prefs.edit().putInt("noteNames", it).apply(); tutorial.applySettings()
        }
        v.toggle("Count-in", prefs.getBoolean("countIn", true)) {
            prefs.edit().putBoolean("countIn", it).apply(); tutorial.applySettings()
        }
        v.toggle("Metronome", prefs.getBoolean("metronome", false)) {
            prefs.edit().putBoolean("metronome", it).apply(); tutorial.applySettings()
        }
        v.toggle("Chord names", prefs.getBoolean("chordNames", true)) {
            prefs.edit().putBoolean("chordNames", it).apply(); tutorial.applySettings()
        }
        v.toggle("On-screen keys", prefs.getBoolean("touchKeys", false)) {
            prefs.edit().putBoolean("touchKeys", it).apply(); tutorial.applySettings()
        }
        v.note("Tap the on-screen keyboard to play when no MIDI keyboard is connected.")
        v.visibility = View.VISIBLE
        v.bringToFront()
    }

    private fun closeSettings() {
        settings?.visibility = View.GONE
        settingsKeyboardStatus = null
        tutorial.applySettings()
    }

    // ---------------------------------------------------------------- learn mode (falling notes)

    private lateinit var tutorial: TutorialView
    @Volatile private var tutorialOpen = false
    private var tutorialMidiKey: String? = null
    private val midiRequest = 43

    private val tutorialHost = object : TutorialView.Host {
        // Notes the app plays (other hand, Watch mode) go to channel 1 so they have their own volume.
        override fun tutorialNoteOn(key: Int, velocity: Int) =
            NativeEngine.noteOnCh(1, (key + transpose).coerceIn(0, 127), velocity)
        override fun tutorialNoteOff(key: Int) =
            NativeEngine.noteOffCh(1, (key + transpose).coerceIn(0, 127))
        override fun tutorialPlayerNoteOn(key: Int, velocity: Int) = NativeEngine.noteOn(key, velocity)
        override fun tutorialPlayerNoteOff(key: Int) = NativeEngine.noteOff(key)
        override fun tutorialChooseSong() = chooseTutorialSong()
        override fun tutorialOpenSettings() = openSettings()
        override fun tutorialOpenKeyboardSetup() = openSetup()
        override fun tutorialNoteGame() = openNoteGame()
        override fun tutorialSaveTake(midi: ByteArray, title: String) = saveTake(midi, title)
        override fun tutorialFx(kind: Int) = NativeEngine.playFx(kind)
        override fun tutorialPrefs(): SharedPreferences = prefs
    }

    private fun midiDir(): File = File(filesDir, "midi").apply { mkdirs() }

    private fun openTutorial() {
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        setFullScreen(true)
        tutorial.visibility = View.VISIBLE
        tutorialOpen = true
        val key = tutorialMidiKey
        if (!tutorial.hasSong) {
            if (key == null || !loadTutorialSong(key)) chooseTutorialSong()
        }
    }

    private fun closeTutorial() {
        closeBrowser()
        tutorial.stop()
        tutorialOpen = false
        tutorial.visibility = View.GONE
        NativeEngine.allNotesOff()
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        setFullScreen(false)
    }

    /** Hides the status and navigation bars while Learn mode is open (swipe from an edge to peek). */
    private fun setFullScreen(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController ?: return
            val bars = android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.navigationBars()
            if (on) {
                c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(bars)
            } else c.show(bars)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (on)
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            else 0
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Dialogs (e.g. "Choose song") can bring the bars back; hide them again.
        if (hasFocus && tutorialOpen) setFullScreen(true)
    }

    private val levels = listOf("easy" to "🟢 Easy", "medium" to "🟡 Medium", "hard" to "🔴 Hard")

    /** Built-in lessons as (level, path inside assets/demos). */
    private fun demoNames(): List<Pair<String, String>> = levels.flatMap { (lvl, _) ->
        (assets.list("demos/$lvl") ?: emptyArray()).filter { it.lowercase().endsWith(".mid") }.sorted().map { lvl to "$lvl/$it" }
    }

    private fun titleOf(fileName: String) =
        fileName.substringAfterLast('/').substringBeforeLast('.').replace(Regex("^\\d+ - "), "")

    /** key is "demo:<file>" or "file:<file>". Returns false if it couldn't be loaded. */
    private fun loadTutorialSong(key: String): Boolean {
        val name = key.substringAfter(':')
        return try {
            val bytes = if (key.startsWith("demo:")) assets.open("demos/$name").use { it.readBytes() }
                        else File(midiDir(), name).readBytes()
            val song = MidiFile.parse(bytes, titleOf(name))
            if (song.notes.isEmpty()) {
                Toast.makeText(this, "No notes found in $name", Toast.LENGTH_LONG).show()
                return false
            }
            tutorial.setSong(song, key)
            tutorialMidiKey = key
            prefs.edit().putString("tutorialMidi", key).apply()
            addRecent(key)
            true
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't read $name", Toast.LENGTH_LONG).show()
            false
        }
    }

    private lateinit var rootFrame: android.widget.FrameLayout
    private var browser: SongBrowserView? = null

    /** Built-in lessons (from assets/demos/index.json) plus the user's own MIDI files. */
    private fun librarySongs(): List<LibrarySong> {
        val list = mutableListOf<LibrarySong>()
        try {
            val arr = JSONArray(assets.open("demos/index.json").bufferedReader().use { it.readText() })
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(LibrarySong("demo:" + o.getString("file"), o.getString("title"),
                    o.optString("composer"), o.optString("category", "Other"), o.optString("level", "easy")))
            }
        } catch (_: Exception) {
            demoNames().forEach { (lvl, path) -> list.add(LibrarySong("demo:$path", titleOf(path), "", "Other", lvl)) }
        }
        midiDir().listFiles()?.filter { it.isFile && it.name.lowercase().let { n -> n.endsWith(".mid") || n.endsWith(".midi") } }
            ?.sortedBy { it.name.lowercase() }
            ?.forEach { list.add(LibrarySong("file:${it.name}", titleOf(it.name), "Your MIDI file", "My files", "custom")) }
        return list
    }

    private fun recentKeys(): List<String> =
        prefs.getString("recentSongs", "")!!.split("\n").filter { it.isNotBlank() }

    private fun addRecent(key: String) {
        val r = (listOf(key) + recentKeys().filter { it != key }).take(10)
        prefs.edit().putString("recentSongs", r.joinToString("\n")).apply()
    }

    private fun chooseTutorialSong() {
        val b = browser ?: SongBrowserView(
            this,
            onPick = { s -> if (loadTutorialSong(s.key)) closeBrowser() },
            onOpenFile = { pickMidi() },
            onClose = { closeBrowser() },
            onNoteGame = { closeBrowser(); openNoteGame() },
        ).also {
            browser = it
            rootFrame.addView(it)
        }
        b.visibility = View.VISIBLE
        b.bringToFront()
        val songs = librarySongs()
        val best = songs.associate { it.key to prefs.getInt("bestStars:${it.key}", -1) }.filterValues { it >= 0 }
        b.show(songs, recentKeys(), tutorialMidiKey, best, practiceStats())
    }

    /** "🔥 3-day streak · 12 min today · 4.2 h total" */
    private fun practiceStats(): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val cal = java.util.Calendar.getInstance()
        val today = prefs.getInt("practice:" + fmt.format(cal.time), 0)
        var streak = if (today >= 60) 1 else 0
        while (true) {
            cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
            if (prefs.getInt("practice:" + fmt.format(cal.time), 0) >= 60) streak++ else break
        }
        val total = prefs.getInt("practiceTotal", 0)
        val parts = mutableListOf<String>()
        if (streak > 0) parts.add("🔥 $streak-day streak")
        val goal = prefs.getInt("dailyGoalMin", 15)
        parts.add(if (goal > 0) "${today / 60}/$goal min today" + (if (today >= goal * 60) " ✓" else "") else "${today / 60} min today")
        parts.add(if (total >= 3600) "%.1f h total".format(total / 3600.0) else "${total / 60} min total")
        return parts.joinToString("  ·  ")
    }

    private fun closeBrowser() {
        browser?.visibility = View.GONE
    }

    private val browserOpen get() = browser?.visibility == View.VISIBLE

    private fun pickMidi() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, midiRequest)
    }

    private fun importMidi(uri: Uri) {
        val name = displayName(uri) ?: "song.mid"
        try {
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            // Recognize MIDI by content ("MThd"), whatever the file is called (e.g. "song.mid.rtx").
            if (bytes.size < 14 || String(bytes, 0, 4, Charsets.ISO_8859_1) != "MThd") {
                Toast.makeText(this, "That file isn't a MIDI file", Toast.LENGTH_LONG).show()
                return
            }
            var base = name
            while (base.contains('.') && base.substringAfterLast('.').lowercase() in listOf("mid", "midi", "rtx", "kar", "txt", "bin")) {
                base = base.substringBeforeLast('.')
            }
            val safeName = base.replace(Regex("[^A-Za-z0-9._ ()-]"), "_").ifBlank { "song" } + ".mid"
            File(midiDir(), safeName).writeBytes(bytes)
            if (loadTutorialSong("file:$safeName")) closeBrowser()
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't import $name", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- velocity

    private val velocityModes = listOf(
        "Fixed (always loud)",
        "Light touch (boost soft keys)",
        "Normal (as played)",
        "Heavy touch",
    )

    private fun mapVelocity(v: Int): Int {
        val x = v / 127.0
        val out = when (velocityMode) {
            0 -> 110.0
            1 -> max(30.0, 127.0 * x.pow(0.4))
            3 -> 127.0 * x.pow(1.6)
            else -> v.toDouble()
        }
        return min(127, max(1, out.roundToInt()))
    }

    private fun setupVelocity() {
        spVelocity.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, velocityModes)
        velocityMode = prefs.getInt("velocityMode", 0)
        spVelocity.setSelection(velocityMode)
        spVelocity.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                velocityMode = pos
                prefs.edit().putInt("velocityMode", pos).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    // ---------------------------------------------------------------- volume & buttons

    private fun setupVolume() {
        val saved = prefs.getInt("volume", 80)
        sbVolume.progress = saved
        applyVolume(saved)
        sbVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) = applyVolume(progress)
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                prefs.edit().putInt("volume", sbVolume.progress).apply()
            }
        })
    }

    private fun applyVolume(progress: Int) {
        // Up to +6 dB at the top of the slider; quadratic feels natural.
        val x = progress / 100f
        NativeEngine.setVolume(x * x * 2f)
    }

    private fun setupButtons() {
        val btnTest = findViewById<Button>(R.id.btnTest)
        btnTest.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { NativeEngine.noteOn(60, 100); v.isPressed = true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    NativeEngine.noteOff(60); v.isPressed = false
                    if (ev.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                }
            }
            true
        }
        findViewById<Button>(R.id.btnPanic).setOnClickListener { NativeEngine.allNotesOff() }
        findViewById<Button>(R.id.btnAddFont).setOnClickListener { pickSoundFont() }
        findViewById<Button>(R.id.btnBluetooth).setOnClickListener { onBluetoothClicked() }
    }

    // ---------------------------------------------------------------- preset list

    private fun setupPresetList() {
        lvPresets.setOnItemClickListener { _, _, pos, _ ->
            val p = visible.getOrNull(pos) ?: return@setOnItemClickListener
            selectPreset(p.index)
        }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = refreshVisible()
        })
    }

    private fun selectPreset(index: Int) {
        currentPreset = index
        NativeEngine.setPreset(index)
        currentFontKey?.let { prefs.edit().putInt("preset:$it", index).apply() }
        highlightCurrent()
    }

    private fun refreshVisible() {
        val q = etSearch.text.toString().trim().lowercase()
        visible = if (q.isEmpty()) presets else presets.filter { it.name.lowercase().contains(q) }
        lvPresets.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_activated_1, visible.map { it.label })
        highlightCurrent()
    }

    private fun highlightCurrent() {
        lvPresets.clearChoices()
        val pos = visible.indexOfFirst { it.index == currentPreset }
        if (pos >= 0) lvPresets.setItemChecked(pos, true)
    }

    // ---------------------------------------------------------------- soundfonts

    private val builtInKey = "builtin"
    private val builtInAsset = "GeneralUser-GS.sf2"
    private val pickRequest = 42

    private fun fontDir(): File = File(filesDir, "soundfonts").apply { mkdirs() }

    private fun setupFonts() {
        spFont.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (ignoreFontSelection) { ignoreFontSelection = false; return }
                fonts.getOrNull(pos)?.let { loadFont(it) }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        refreshFonts(prefs.getString("font", builtInKey) ?: builtInKey, load = true)
    }

    private fun refreshFonts(selectKey: String, load: Boolean) {
        val list = mutableListOf(FontEntry(builtInKey, "Built-in: GeneralUser GS (General MIDI)", null))
        fontDir().listFiles()
            ?.filter { it.isFile && it.name.lowercase().endsWith(".sf2") }
            ?.sortedBy { it.name.lowercase() }
            ?.forEach { list.add(FontEntry("file:" + it.name, it.nameWithoutExtension, it)) }
        fonts = list
        spFont.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list.map { it.label })
        val idx = list.indexOfFirst { it.key == selectKey }.let { if (it < 0) 0 else it }
        ignoreFontSelection = true
        spFont.setSelection(idx, false)
        // setSelection may or may not fire the listener; make sure the flag doesn't leak.
        main.post { ignoreFontSelection = false }
        if (load) loadFont(list[idx])
    }

    private fun loadFont(entry: FontEntry) {
        if (loading || entry.key == currentFontKey) return
        loading = true
        NativeEngine.allNotesOff()
        tvLast.text = "Loading ${entry.label}…"
        lvPresets.isEnabled = false
        Thread {
            val ok = if (entry.file == null) NativeEngine.loadAsset(assets, builtInAsset)
                     else NativeEngine.loadFile(entry.file.absolutePath)
            val raw = if (ok) NativeEngine.presets() else emptyArray()
            main.post { onFontLoaded(entry, ok, raw) }
        }.start()
    }

    private fun onFontLoaded(entry: FontEntry, ok: Boolean, raw: Array<String>) {
        loading = false
        lvPresets.isEnabled = true
        if (!ok) {
            tvLast.text = "Couldn't load ${entry.label} (not a valid SF2?)"
            return
        }
        currentFontKey = entry.key
        prefs.edit().putString("font", entry.key).apply()
        presets = raw.mapIndexedNotNull { i, s ->
            val parts = s.split("|", limit = 3)
            if (parts.size < 3) null
            else Preset(i, parts[0].toIntOrNull() ?: 0, parts[1].toIntOrNull() ?: 0, parts[2])
        }.sortedWith(compareBy<Preset> { if (it.bank == 128) 1 else 0 }.thenBy { it.bank }.thenBy { it.number })

        val saved = prefs.getInt("preset:${entry.key}", -1)
        val start = if (saved in presets.indices) saved
                    else presets.firstOrNull { it.bank == 0 && it.number == 0 }?.index ?: 0
        selectPreset(start)
        refreshVisible()
        val pos = visible.indexOfFirst { it.index == start }
        if (pos >= 0) lvPresets.setSelection(pos)
        tvLast.text = "Loaded ${presets.size} sounds from ${entry.label}"
        tvAudio.text = NativeEngine.audioInfo()
        pendingSong?.takeIf { it.fontKey == entry.key }?.let { selectSongSound(it) }
        pendingSong = null
        if (LEARN_ONLY) applyLearnSound()
    }

    private fun pickSoundFont() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, pickRequest)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            pickRequest -> importSoundFont(uri)
            midiRequest -> importMidi(uri)
        }
    }

    private fun importSoundFont(uri: Uri) {
        val name = displayName(uri) ?: "soundfont.sf2"
        if (!name.lowercase().endsWith(".sf2")) {
            Toast.makeText(this, "Please pick an .sf2 file (SFZ support comes later)", Toast.LENGTH_LONG).show()
            return
        }
        val safeName = name.replace(Regex("[^A-Za-z0-9._ -]"), "_")
        val target = File(fontDir(), safeName)
        tvLast.text = "Copying $safeName…"
        Thread {
            val ok = try {
                contentResolver.openInputStream(uri)!!.use { input ->
                    FileOutputStream(target).use { output -> input.copyTo(output, 1 shl 16) }
                }
                true
            } catch (e: Exception) {
                target.delete()
                false
            }
            main.post {
                if (ok) refreshFonts("file:$safeName", load = true)
                else tvLast.text = "Couldn't copy $safeName"
            }
        }.start()
    }

    private fun displayName(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
}
