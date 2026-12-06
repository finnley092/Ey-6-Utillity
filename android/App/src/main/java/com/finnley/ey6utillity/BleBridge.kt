package com.finnley.ey6utility

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Setzt die Web-Bluetooth-Aufrufe aus bridge.js auf die Android-BLE-API um
 * (Gegenstück zu BLEBridge.swift der iOS-App). Alles läuft auf dem Main-Thread.
 */
@SuppressLint("MissingPermission")
class BleBridge(private val act: Activity, private val evalJs: (String) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (act.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val prefs = act.getSharedPreferences("ble", Context.MODE_PRIVATE)

    private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val baseSuffix = "-0000-1000-8000-00805f9b34fb"

    // ---------- Zustand ----------

    private class Op(val id: Int, val kind: String, val start: () -> Boolean) {
        var timeout: Runnable? = null
    }

    private class Link(val dev: BluetoothDevice) {
        var gatt: BluetoothGatt? = null
        var connected = false
        var discovering = false
        var attempts = 0
        val connectWaiters = ArrayList<Int>()
        val queue = ArrayDeque<Op>()
        var cur: Op? = null
        var connectTimer: Runnable? = null
        var mtuTimer: Runnable? = null
    }

    private val links = HashMap<String, Link>()
    private val watchers = HashSet<String>()
    private val advNames = HashMap<String, String>()
    private val waitingPerm = ArrayList<Pair<Int, () -> Unit>>()
    private var askedPerm = false

    private var scanning = false
    private var pickerActive = false
    private var pickerId: Int? = null
    private var pickerDialog: AlertDialog? = null
    private val pickerEntries = LinkedHashMap<String, PickEntry>()
    private val pickerList = ArrayList<PickEntry>()
    private var pickerAdapter: ArrayAdapter<PickEntry>? = null
    private var pickerRefresh: Runnable? = null

    private class PickEntry(val address: String, var name: String?, var rssi: Int)

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val st = intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) ?: return
            if (st == BluetoothAdapter.STATE_OFF) {
                scanning = false
                for (l in links.values.toList()) if (l.gatt != null) teardown(l, "Bluetooth wurde ausgeschaltet.")
            }
        }
    }

    init {
        try {
            act.registerReceiver(stateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        } catch (e: Exception) { /* egal */ }
    }

    fun shutdown() {
        try { act.unregisterReceiver(stateReceiver) } catch (e: Exception) { }
        stopScan()
        for (l in links.values.toList()) {
            l.connectTimer?.let { main.removeCallbacks(it) }
            l.mtuTimer?.let { main.removeCallbacks(it) }
            try { l.gatt?.close() } catch (e: Exception) { }
            l.gatt = null
        }
    }

    // ---------- Antworten an die Seite ----------

    fun reply(id: Int, ok: Boolean, payload: Any?) {
        val arr = JSONArray().put(id).put(ok).put(payload ?: JSONObject.NULL)
        evalJs("window.__eyReply&&window.__eyReply.apply(null,$arr)")
    }

    private fun ok(id: Int, payload: Any? = null) = reply(id, true, payload)

    private fun fail(id: Int, msg: String, name: String = "NetworkError") =
        reply(id, false, JSONObject().put("name", name).put("message", msg))

    private fun emit(type: String, obj: JSONObject) {
        val arr = JSONArray().put(type).put(obj)
        evalJs("window.__eyEvent&&window.__eyEvent.apply(null,$arr)")
    }

    // ---------- Hilfen ----------

    private fun uuidOf(s: String): UUID? = try {
        when (s.length) {
            4 -> UUID.fromString("0000$s$baseSuffix")
            8 -> UUID.fromString("$s$baseSuffix")
            else -> UUID.fromString(s)
        }
    } catch (e: Exception) { null }

    /** Kurzform wie in bridge.js (4 Hex-Zeichen für Standard-UUIDs, sonst voll, klein). */
    private fun short(u: UUID): String {
        val s = u.toString().lowercase()
        return if (s.startsWith("0000") && s.endsWith(baseSuffix)) s.substring(4, 8) else s
    }

    private fun b64(b: ByteArray?) = Base64.encodeToString(b ?: ByteArray(0), Base64.NO_WRAP)

    private fun perms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPerms() = perms().all { act.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun known(): List<Pair<String, String>> = try {
        val a = JSONArray(prefs.getString("known", "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> Pair(o.getString("id"), o.optString("name")) } }
    } catch (e: Exception) { emptyList() }

    private fun saveKnown(list: List<Pair<String, String>>) {
        val a = JSONArray()
        for ((id, n) in list) a.put(JSONObject().put("id", id).put("name", n))
        prefs.edit().putString("known", a.toString()).apply()
    }

    private fun remember(id: String, name: String) =
        saveKnown(known().filter { it.first != id } + Pair(id, name))

    private fun linkFor(addr: String?): Link? {
        if (addr == null) return null
        links[addr]?.let { return it }
        val a = adapter ?: return null
        return try {
            Link(a.getRemoteDevice(addr)).also { links[addr] = it }
        } catch (e: IllegalArgumentException) { null }
    }

    private fun findChar(l: Link, m: JSONObject): BluetoothGattCharacteristic? {
        val g = l.gatt ?: return null
        val s = uuidOf(m.optString("svc")) ?: return null
        val c = uuidOf(m.optString("chr")) ?: return null
        return g.getService(s)?.getCharacteristic(c)
    }

    private fun props(c: BluetoothGattCharacteristic): JSONObject {
        val p = c.properties
        return JSONObject()
            .put("read", p and BluetoothGattCharacteristic.PROPERTY_READ != 0)
            .put("write", p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
            .put("writeWithoutResponse", p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            .put("notify", p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
            .put("indicate", p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0)
    }

    /** Führt den Block aus, sobald Berechtigung und Bluetooth bereit sind. */
    private fun ready(id: Int, block: () -> Unit) {
        val a = adapter
        if (a == null || !act.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            fail(id, "Bluetooth LE wird auf diesem Gerät nicht unterstützt."); return
        }
        if (!hasPerms()) {
            waitingPerm.add(Pair(id, block))
            if (!askedPerm) {
                askedPerm = true
                @Suppress("DEPRECATION")
                act.requestPermissions(perms(), 77)
            }
            return
        }
        if (!a.isEnabled) { fail(id, "Bluetooth ist ausgeschaltet. Bitte einschalten."); return }
        block()
    }

    fun onPermissionResult() {
        askedPerm = false
        val list = ArrayList(waitingPerm)
        waitingPerm.clear()
        if (hasPerms()) {
            for ((id, b) in list) ready(id, b)
        } else {
            for ((id, _) in list) fail(id, "Bluetooth-Berechtigung verweigert. Bitte in den Android-Einstellungen für diese App erlauben.")
        }
    }

    // ---------- Scan ----------

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) { main.post { found(result) } }
        override fun onBatchScanResults(results: MutableList<ScanResult>) { main.post { results.forEach { found(it) } } }
        override fun onScanFailed(errorCode: Int) {
            main.post {
                scanning = false
                Toast.makeText(act, "Bluetooth-Suche fehlgeschlagen (Code $errorCode)", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updateScan() {
        val want = pickerActive || watchers.isNotEmpty()
        if (want && !scanning) startScan() else if (!want && scanning) stopScan()
    }

    private fun startScan() {
        val sc = adapter?.bluetoothLeScanner ?: return
        if (adapter?.isEnabled != true) return
        try {
            sc.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb)
            scanning = true
        } catch (e: Exception) {
            scanning = false
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (e: Exception) { }
    }

    private fun found(r: ScanResult) {
        val addr = r.device.address
        val name = r.scanRecord?.deviceName ?: r.device.name
        if (name != null) advNames[addr] = name
        if (pickerActive) {
            val e = pickerEntries.getOrPut(addr) { PickEntry(addr, name, r.rssi) }
            e.rssi = r.rssi
            if (name != null) e.name = name
        }
        if (watchers.remove(addr)) {
            updateScan()
            emit("adv", JSONObject().put("dev", addr))
        }
    }

    // ---------- Befehle aus der Seite ----------

    fun handle(m: JSONObject) {
        if (!m.has("id")) {
            // Befehle ohne Antwort (z. B. disconnect/unwatch aus fire())
            val c = m.optString("cmd")
            if (c == "disconnect") linkFor(m.optString("dev"))?.gatt?.disconnect()
            if (c == "unwatch") { watchers.remove(m.optString("dev")); updateScan() }
            return
        }
        val id = m.optInt("id")
        val dev = m.optString("dev", "").ifEmpty { null }

        when (m.optString("cmd")) {
            "requestDevice" -> ready(id) { showPicker(id) }

            "getDevices" -> ready(id) {
                val out = JSONArray()
                for ((addr, saved) in known()) {
                    val l = linkFor(addr) ?: continue
                    out.put(JSONObject().put("id", addr).put("name", l.dev.name ?: saved))
                }
                ok(id, out)
            }

            "watch" -> {
                if (linkFor(dev) == null) { fail(id, "Gerät unbekannt."); return }
                ready(id) {
                    watchers.add(dev!!)
                    updateScan()
                    ok(id)
                }
            }

            "unwatch" -> { dev?.let { watchers.remove(it) }; updateScan(); ok(id) }

            "forget" -> {
                if (dev != null) {
                    saveKnown(known().filter { it.first != dev })
                    watchers.remove(dev)
                    links[dev]?.let { if (it.gatt != null) teardown(it, "Gerät vergessen.") }
                    updateScan()
                }
                ok(id)
            }

            "connect" -> {
                val l = linkFor(dev)
                if (l == null) { fail(id, "Gerät unbekannt."); return }
                ready(id) {
                    if (l.connected) { ok(id); return@ready }
                    l.connectWaiters.add(id)
                    if (l.gatt == null) {
                        l.attempts = 0
                        l.discovering = false
                        l.gatt = l.dev.connectGatt(act, false, Cb(l), BluetoothDevice.TRANSPORT_LE)
                        val t = Runnable { teardown(l, "Zeitüberschreitung beim Verbinden.") }
                        l.connectTimer?.let { main.removeCallbacks(it) }
                        l.connectTimer = t
                        main.postDelayed(t, 20_000)
                        if (l.gatt == null) teardown(l, "Verbindung fehlgeschlagen.")
                    }
                }
            }

            "disconnect" -> { linkFor(dev)?.gatt?.disconnect(); ok(id) }

            "service" -> {
                val l = linkFor(dev)
                val s = m.optString("svc")
                if (l == null) { fail(id, "Ungültige Anfrage."); return }
                if (!l.connected || l.gatt == null) { fail(id, "GATT-Server nicht verbunden."); return }
                val u = uuidOf(s) ?: run { fail(id, "Ungültige UUID: $s", "SyntaxError"); return }
                if (l.gatt!!.getService(u) != null) ok(id)
                else fail(id, "Service $s nicht gefunden.", "NotFoundError")
            }

            "characteristic" -> {
                val l = linkFor(dev)
                if (l == null) { fail(id, "Ungültige Anfrage."); return }
                if (!l.connected || l.gatt == null) { fail(id, "GATT-Server nicht verbunden."); return }
                val su = uuidOf(m.optString("svc"))
                val cu = uuidOf(m.optString("chr"))
                if (su == null || cu == null) { fail(id, "Ungültige UUID.", "SyntaxError"); return }
                val svc = l.gatt!!.getService(su)
                if (svc == null) { fail(id, "Service nicht gefunden.", "NotFoundError"); return }
                val c = svc.getCharacteristic(cu)
                if (c == null) { fail(id, "Merkmal ${m.optString("chr")} nicht gefunden.", "NotFoundError"); return }
                ok(id, props(c))
            }

            "read" -> {
                val l = linkFor(dev)
                val c = l?.let { findChar(it, m) }
                if (l == null || c == null) { fail(id, "Merkmal nicht gefunden.", "NotFoundError"); return }
                if (c.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) {
                    fail(id, "Lesen nicht unterstützt.", "NotSupportedError"); return
                }
                enqueue(l, Op(id, "read") { l.gatt?.readCharacteristic(c) == true })
            }

            "write", "writeNoResponse" -> {
                val l = linkFor(dev)
                val c = l?.let { findChar(it, m) }
                if (l == null || c == null) { fail(id, "Merkmal nicht gefunden.", "NotFoundError"); return }
                val noResp = m.optString("cmd") == "writeNoResponse"
                val need = if (noResp) BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                           else BluetoothGattCharacteristic.PROPERTY_WRITE
                if (c.properties and need == 0) { fail(id, "Schreiben nicht unterstützt.", "NotSupportedError"); return }
                val data = try { Base64.decode(m.optString("value"), Base64.DEFAULT) } catch (e: Exception) { ByteArray(0) }
                val type = if (noResp) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                           else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                enqueue(l, Op(id, "write") { writeChar(l.gatt, c, data, type) })
            }

            "notify" -> {
                val l = linkFor(dev)
                val c = l?.let { findChar(it, m) }
                if (l == null || c == null) { fail(id, "Merkmal nicht gefunden.", "NotFoundError"); return }
                val canNotify = c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
                val canIndicate = c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                if (!canNotify && !canIndicate) { fail(id, "Benachrichtigungen nicht unterstützt.", "NotSupportedError"); return }
                val on = m.optBoolean("on", true)
                enqueue(l, Op(id, "notify") {
                    val g = l.gatt
                    if (g == null) false
                    else {
                        g.setCharacteristicNotification(c, on)
                        val d = c.getDescriptor(cccd)
                        if (d == null) {
                            main.post { done(l, "notify", BluetoothGatt.GATT_SUCCESS, null) }
                            true
                        } else {
                            val v = when {
                                !on -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                                canNotify -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                else -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                            }
                            writeDesc(g, d, v)
                        }
                    }
                })
            }

            else -> fail(id, "Unbekannter Befehl: ${m.optString("cmd")}")
        }
    }

    private fun writeChar(g: BluetoothGatt?, c: BluetoothGattCharacteristic, data: ByteArray, type: Int): Boolean {
        if (g == null) return false
        return if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, data, type) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                c.writeType = type
                c.value = data
                g.writeCharacteristic(c)
            }
        }
    }

    private fun writeDesc(g: BluetoothGatt, d: BluetoothGattDescriptor, v: ByteArray): Boolean {
        return if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, v) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                d.value = v
                g.writeDescriptor(d)
            }
        }
    }

    // ---------- GATT-Operationen nacheinander ausführen ----------

    private fun enqueue(l: Link, op: Op) {
        if (!l.connected || l.gatt == null) { fail(op.id, "GATT-Server nicht verbunden."); return }
        l.queue.addLast(op)
        pump(l)
    }

    private fun pump(l: Link) {
        while (l.cur == null) {
            val op = l.queue.removeFirstOrNull() ?: return
            l.cur = op
            val t = Runnable {
                if (l.cur === op) {
                    l.cur = null
                    fail(op.id, "Zeitüberschreitung beim Bluetooth-Zugriff.")
                    pump(l)
                }
            }
            op.timeout = t
            main.postDelayed(t, 10_000)
            val started = try { op.start() } catch (e: Exception) { false }
            if (!started) {
                main.removeCallbacks(t)
                l.cur = null
                fail(op.id, "Bluetooth-Operation fehlgeschlagen.")
            }
        }
    }

    private fun done(l: Link, kind: String, status: Int, value: ByteArray?) {
        val op = l.cur ?: return
        if (op.kind != kind) return
        op.timeout?.let { main.removeCallbacks(it) }
        l.cur = null
        if (status == BluetoothGatt.GATT_SUCCESS) {
            ok(op.id, if (kind == "read") JSONObject().put("value", b64(value)) else null)
        } else {
            fail(op.id, "Bluetooth-Fehler (Status $status).")
        }
        pump(l)
    }

    // ---------- Verbindung ----------

    private inner class Cb(val link: Link) : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post { onConn(link, g, status, newState) }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            main.post { startDiscovery(link, g) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post { onDiscovered(link, g, status) }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                val v = c.value
                main.post { done(link, "read", status, v) }
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            main.post { done(link, "read", status, value) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post { done(link, "write", status, null) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post { done(link, "notify", status, null) }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                val v = c.value ?: return
                main.post { changed(link, c, v) }
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            main.post { changed(link, c, value) }
        }
    }

    private fun onConn(l: Link, g: BluetoothGatt, status: Int, newState: Int) {
        if (l.gatt !== g) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) try { g.close() } catch (e: Exception) { }
            return
        }
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            val t = Runnable { startDiscovery(l, g) }
            l.mtuTimer?.let { main.removeCallbacks(it) }
            l.mtuTimer = t
            main.postDelayed(t, 2500)
            if (!g.requestMtu(247)) startDiscovery(l, g)
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
            // Samsung & Co.: erster Versuch scheitert gern mit Status 133 -> einmal neu probieren
            if (!l.connected && status == 133 && l.attempts < 2 && l.connectWaiters.isNotEmpty()) {
                l.attempts++
                try { g.close() } catch (e: Exception) { }
                l.gatt = null
                main.postDelayed({
                    if (l.gatt == null && l.connectWaiters.isNotEmpty()) {
                        l.gatt = l.dev.connectGatt(act, false, Cb(l), BluetoothDevice.TRANSPORT_LE)
                        if (l.gatt == null) teardown(l, "Verbindung fehlgeschlagen.")
                    }
                }, 400)
                return
            }
            teardown(l, if (l.connected) "GATT-Server getrennt." else "Verbindung fehlgeschlagen (Status $status).")
        }
    }

    private fun startDiscovery(l: Link, g: BluetoothGatt) {
        if (l.gatt !== g || l.discovering) return
        l.discovering = true
        l.mtuTimer?.let { main.removeCallbacks(it) }
        if (!g.discoverServices()) teardown(l, "Dienste konnten nicht gesucht werden.")
    }

    private fun onDiscovered(l: Link, g: BluetoothGatt, status: Int) {
        if (l.gatt !== g) return
        if (status != BluetoothGatt.GATT_SUCCESS) { teardown(l, "Dienstsuche fehlgeschlagen (Status $status)."); return }
        l.connectTimer?.let { main.removeCallbacks(it) }
        l.connectTimer = null
        l.connected = true
        val w = ArrayList(l.connectWaiters)
        l.connectWaiters.clear()
        w.forEach { ok(it) }
    }

    private fun changed(l: Link, c: BluetoothGattCharacteristic, v: ByteArray) {
        emit(
            "value", JSONObject()
                .put("dev", l.dev.address)
                .put("svc", short(c.service.uuid))
                .put("chr", short(c.uuid))
                .put("value", b64(v))
        )
    }

    /** Beendet die Verbindung, scheitert alle offenen Anfragen und meldet "disconnected". */
    private fun teardown(l: Link, msg: String) {
        l.connectTimer?.let { main.removeCallbacks(it) }
        l.mtuTimer?.let { main.removeCallbacks(it) }
        l.connectTimer = null
        l.mtuTimer = null
        val g = l.gatt
        l.gatt = null
        l.connected = false
        l.discovering = false
        try { g?.disconnect() } catch (e: Exception) { }
        try { g?.close() } catch (e: Exception) { }

        val w = ArrayList(l.connectWaiters)
        l.connectWaiters.clear()
        w.forEach { fail(it, msg) }

        l.cur?.let { op ->
            op.timeout?.let { main.removeCallbacks(it) }
            fail(op.id, msg)
        }
        l.cur = null
        while (true) {
            val op = l.queue.removeFirstOrNull() ?: break
            fail(op.id, msg)
        }
        emit("disconnected", JSONObject().put("dev", l.dev.address))
    }

    // ---------- Geräteauswahl ----------

    private fun showPicker(id: Int) {
        if (pickerId != null) { fail(id, "Auswahl läuft bereits.", "InvalidStateError"); return }

        if (Build.VERSION.SDK_INT < 31) {
            val lm = act.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val on = if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
                     else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            if (!on) Toast.makeText(act, "Bitte Standortdienste einschalten, sonst findet Android keine Bluetooth-Geräte.", Toast.LENGTH_LONG).show()
        }

        pickerId = id
        pickerActive = true
        pickerEntries.clear()
        pickerList.clear()

        val ad = object : ArrayAdapter<PickEntry>(act, android.R.layout.simple_list_item_2, android.R.id.text1, pickerList) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                val e = getItem(position)!!
                v.findViewById<TextView>(android.R.id.text1).text = e.name ?: "Unbekanntes Gerät"
                v.findViewById<TextView>(android.R.id.text2).text = "Signal ${e.rssi} dBm · ${e.address}"
                return v
            }
        }
        pickerAdapter = ad

        val dlg = AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Roller auswählen – Suche läuft …")
            .setAdapter(ad) { _, which -> finishPicker(pickerList.getOrNull(which)?.address) }
            .setNegativeButton("Abbrechen") { _, _ -> finishPicker(null) }
            .setOnCancelListener { finishPicker(null) }
            .create()
        pickerDialog = dlg
        dlg.show()

        val r = object : Runnable {
            override fun run() {
                if (pickerId == null) return
                val sorted = pickerEntries.values.sortedWith(
                    compareBy<PickEntry>({ it.name == null }, { it.name?.lowercase() ?: "" }, { it.address })
                )
                pickerList.clear()
                pickerList.addAll(sorted)
                pickerAdapter?.notifyDataSetChanged()
                main.postDelayed(this, 700)
            }
        }
        pickerRefresh = r
        main.post(r)
        updateScan()
    }

    private fun finishPicker(addr: String?) {
        val id = pickerId ?: return
        pickerId = null
        pickerActive = false
        pickerRefresh?.let { main.removeCallbacks(it) }
        pickerRefresh = null
        try { pickerDialog?.dismiss() } catch (e: Exception) { }
        pickerDialog = null
        updateScan()
        if (addr != null) {
            val name = pickerEntries[addr]?.name ?: advNames[addr] ?: ""
            linkFor(addr)
            remember(addr, name)
            ok(id, JSONObject().put("id", addr).put("name", name))
        } else {
            fail(id, "User cancelled the requestDevice() chooser.", "NotFoundError")
        }
    }
}
