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
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)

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
        tvAudio.text = if (audioOk) NativeEngine.audioInfo() else "Audio: failed to start"

        setupVelocity()
        setupVolume()
        setupButtons()
        setupPresetList()
        setupFonts()
        setupMidi()
    }

    override fun onDestroy() {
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
            tvKeyboard.text = "Keyboard: this phone has no MIDI support"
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
        usbDirectOn = prefs.getBoolean("usbDirect", false)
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
        tvKeyboard.text = "Keyboard: connecting to $name (Bluetooth)…"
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
            tvKeyboard.text = "USB direct: ${usbDirectStatus ?: "…"}$extra"
            return
        }
        tvKeyboard.text = when {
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
        when (status and 0xF0) {
            0x90 -> {
                if (d2 == 0) {
                    NativeEngine.noteOff(d1)
                } else {
                    val out = mapVelocity(d2)
                    NativeEngine.noteOn(d1, out)
                    showLastNote(d1, d2, out)
                }
            }
            0x80 -> NativeEngine.noteOff(d1)
            0xB0 -> NativeEngine.control(d1, d2)
            0xE0 -> NativeEngine.pitchBend(d1 or (d2 shl 7))
        }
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
        if (requestCode != pickRequest || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        importSoundFont(uri)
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
