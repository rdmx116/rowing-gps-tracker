package com.example.rowtracker

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.location.*
import android.os.*
import android.view.*
import android.widget.*
import java.io.*
import java.util.*

private fun uuid(s: String) = UUID.fromString("0000$s-0000-1000-8000-00805f9b34fb")
private val HR_SERVICE = uuid("180d")
private val HR_DATA = uuid("2a37")
private val CCCD = uuid("2902")

class MainActivity : Activity(), LocationListener {
    private val handler = Handler()
    private var rootView: LinearLayout? = null
    private lateinit var speedView: TextView
    private lateinit var hrView: TextView
    private lateinit var infoView: TextView
    private lateinit var statusView: TextView
    private lateinit var startButton: Button
    @Volatile private var bpm = 0
    private var speed = 0f
    private var distance = 0.0
    private var lastFix = 0L
    private var started = 0L
    private var elapsed = 0L
    private var recording = false
    private var log: PrintWriter? = null
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val left = column()
        val right = column()
        root.addView(left)
        root.addView(right)
        speedView = text(left, 80f)
        hrView = text(left, 70f)
        infoView = text(right, 28f)
        statusView = text(right, 16f)
        startButton = button(right, "Start") { toggle() }
        button(right, "Connect heart strap") { scan() }
        button(right, "Background colour") { pickColour(root) }
        arrange(root, resources.configuration)
        setContentView(root)
        applyColour(root, getPreferences(MODE_PRIVATE).getInt("bg", Color.WHITE))
        requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1)
        refresh()
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }

    private fun arrange(root: LinearLayout, config: Configuration) {
        val wide = config.orientation == Configuration.ORIENTATION_LANDSCAPE
        root.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER
        for (i in 0 until root.childCount) {
            root.getChildAt(i).layoutParams = LinearLayout.LayoutParams(
                if (wide) 0 else LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                if (wide) 1f else 0f)
        }
        rootView = root
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rootView?.let { arrange(it, newConfig) }
    }

    private fun pickColour(root: LinearLayout) {
        val names = arrayOf("White", "Black", "Navy", "Dark green", "Yellow")
        val colours = intArrayOf(Color.WHITE, Color.BLACK, Color.rgb(0, 32, 80),
            Color.rgb(0, 70, 40), Color.YELLOW)
        AlertDialog.Builder(this)
            .setTitle("Background colour")
            .setItems(names) { _, i ->
                getPreferences(MODE_PRIVATE).edit().putInt("bg", colours[i]).apply()
                applyColour(root, colours[i])
            }
            .show()
    }

    private fun applyColour(root: LinearLayout, colour: Int) {
        root.setBackgroundColor(colour)
        val light = colour == Color.WHITE || colour == Color.YELLOW
        val textColour = if (light) Color.BLACK else Color.WHITE
        listOf(speedView, hrView, infoView, statusView).forEach { it.setTextColor(textColour) }
    }

    private fun text(parent: LinearLayout, size: Float) = TextView(this).also {
        it.textSize = size
        it.gravity = Gravity.CENTER
        parent.addView(it)
    }

    private fun button(parent: LinearLayout, label: String, action: () -> Unit) = Button(this).also {
        it.text = label
        it.setOnClickListener { action() }
        parent.addView(it)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            statusView.text = "Allow location access, then reopen the app."
            return
        }
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this)
        statusView.text = "Waiting for GPS..."
    }

    override fun onLocationChanged(location: Location) {
        if (!location.hasSpeed() || location.accuracy > 25) return
        val now = location.elapsedRealtimeNanos / 1_000_000
        speed = location.speed
        if (recording && lastFix > 0 && now - lastFix < 5000 && speed > 0.5f) {
            distance += speed * (now - lastFix) / 1000.0
        }
        lastFix = now
        statusView.text = "GPS ready"
        if (recording) {
            log?.println("${location.time},${location.latitude},${location.longitude},$speed,$bpm,$distance")
            log?.flush()
        }
    }

    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) { statusView.text = "Turn on location." }

    private fun refresh() {
        val fresh = lastFix > 0 && SystemClock.elapsedRealtime() - lastFix < 4000
        if (recording) elapsed = SystemClock.elapsedRealtime() - started
        speedView.text = if (fresh) String.format(Locale.US, "%.1f m/s", speed) else "-- m/s"
        hrView.text = if (bpm > 0) "$bpm bpm" else "-- bpm"
        val split = if (fresh && speed > 0.5f) clock((500 / speed).toLong()) else "--"
        infoView.text = "$split /500 m\n${Math.round(distance)} m\n${clock(elapsed / 1000)}"
        handler.postDelayed({ refresh() }, 500)
    }

    private fun clock(s: Long) = String.format(Locale.US, "%d:%02d", s / 60, s % 60)

    private fun toggle() {
        if (!recording) {
            val file = File(getExternalFilesDir(null), "row-${System.currentTimeMillis()}.csv")
            try {
                log = PrintWriter(file).apply { println("time_ms,lat,lon,speed_ms,bpm,distance_m") }
            } catch (e: IOException) {
                statusView.text = "Could not create the log file."
                return
            }
            distance = 0.0
            started = SystemClock.elapsedRealtime()
        } else {
            log?.close()
        }
        recording = !recording
        startButton.text = if (recording) "Stop" else "Start"
    }

    private fun scan() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) {
            statusView.text = "Turn on Bluetooth first."
            return
        }
        scanner = adapter.bluetoothLeScanner
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(HR_SERVICE)).build()
        scanner?.stopScan(found)
        scanner?.startScan(listOf(filter), ScanSettings.Builder().build(), found)
        statusView.text = "Looking for strap..."
    }

    private val found: ScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            scanner?.stopScan(this)
            gatt?.close()
            gatt = result.device.connectGatt(this@MainActivity, false, heart)
        }
    }

    private val heart = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                bpm = 0
                g.connect() // try to reconnect
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val c = g.getService(HR_SERVICE)?.getCharacteristic(HR_DATA) ?: return
            g.setCharacteristicNotification(c, true)
            val d = c.getDescriptor(CCCD)
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(d)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val format = if (c.value[0].toInt() and 1 == 0)
                BluetoothGattCharacteristic.FORMAT_UINT8 else BluetoothGattCharacteristic.FORMAT_UINT16
            bpm = c.getIntValue(format, 1)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        gatt?.close()
        log?.close()
    }
}
