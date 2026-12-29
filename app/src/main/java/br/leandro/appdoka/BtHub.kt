package br.leandro.appdoka

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors

private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
private val STD_SERVICES = listOf("00001800", "00001801", "0000180a", "0000180f")

private const val P_NOTIFY = BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE
private const val P_WRITE = BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal fun writeChar(g: BluetoothGatt, c: BluetoothGattCharacteristic, bytes: ByteArray) {
    val type = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    if (Build.VERSION.SDK_INT >= 33) {
        g.writeCharacteristic(c, bytes, type)
    } else {
        c.writeType = type
        c.value = bytes
        g.writeCharacteristic(c)
    }
}

private fun isStd(uuid: UUID) = STD_SERVICES.any { uuid.toString().lowercase().startsWith(it) }

/** Busca de dispositivos + as duas conexões (adaptador OBD e fita de LED). */
@SuppressLint("MissingPermission")
class BtHub(private val a: MainActivity) {
    private val mgr = a.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?
    private val adapter: BluetoothAdapter? get() = mgr?.adapter
    private val main = Handler(Looper.getMainLooper())
    private var scanning = false
    private var bleOn = false
    private var classicOn = false
    private val obd = ElmLink(a)
    private val led = LedLink(a)

    private fun sendDev(d: BluetoothDevice, type: String, rssi: Int? = null) {
        val name = try { d.name ?: "" } catch (_: SecurityException) { "" }
        val j = JSONObject().put("address", d.address).put("name", name).put("type", type)
        if (rssi != null) j.put("rssi", rssi)
        try { if (d.bondState == BluetoothDevice.BOND_BONDED) j.put("bonded", true) } catch (_: SecurityException) { }
        a.js("onDevice", j.toString())
    }

    /** Busca clássica (a mesma que acha celulares) e senha automática 1234 dos adaptadores OBD. */
    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val d: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33)
                i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            when (i.action) {
                BluetoothDevice.ACTION_FOUND -> if (d != null) {
                    val rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                    sendDev(d, if (d.type == BluetoothDevice.DEVICE_TYPE_LE) "ble" else "classic", if (rssi == Short.MIN_VALUE.toInt()) null else rssi)
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> { classicOn = false; finishIfIdle() }
                BluetoothDevice.ACTION_PAIRING_REQUEST -> if (d != null) {
                    val variant = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1)
                    if (variant == 0 /* PIN */ && ElmLink.pairingTarget == d.address) {
                        try { d.setPin("1234".toByteArray()); abortBroadcast() } catch (_: Exception) { }
                    }
                }
            }
        }
    }

    init {
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            priority = IntentFilter.SYSTEM_HIGH_PRIORITY - 1
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(rx, f, Context.RECEIVER_EXPORTED)
            else a.registerReceiver(rx, f)
        } catch (_: Exception) { }
    }

    private fun finishIfIdle() {
        if (!bleOn && !classicOn && scanning) { scanning = false; a.js("onScanState", "done", "") }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device
            val name = try { result.scanRecord?.deviceName ?: d.name ?: "" } catch (_: SecurityException) { "" }
            a.js("onDevice", JSONObject()
                .put("address", d.address).put("name", name)
                .put("type", "ble").put("rssi", result.rssi).toString())
        }

        override fun onScanFailed(errorCode: Int) {
            // a central não faz busca BLE: segue só com a busca clássica
            bleOn = false
            if (!classicOn) { scanning = false; a.js("onScanState", "error", "A busca falhou (código $errorCode)") }
        }
    }

    fun scan() {
        val ad = adapter ?: return a.js("onScanState", "error", "Esta central não tem Bluetooth disponível")
        if (!ad.isEnabled) return a.js("onScanState", "error", "Ligue o Bluetooth da central")
        try {
            ad.bondedDevices?.forEach { d -> sendDev(d, if (d.type == BluetoothDevice.DEVICE_TYPE_LE) "ble" else "classic") }
        } catch (_: SecurityException) { }
        if (scanning) return
        scanning = true
        a.js("onScanState", "scanning", "")
        try { if (ad.isDiscovering) ad.cancelDiscovery(); classicOn = ad.startDiscovery() } catch (_: Exception) { classicOn = false }
        val sc = ad.bluetoothLeScanner
        if (sc != null) try {
            bleOn = true
            sc.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb)
        } catch (_: Exception) { bleOn = false }
        if (!classicOn && !bleOn) { scanning = false; return a.js("onScanState", "error", "Não consegui buscar (permissão de Bluetooth?)") }
        main.postDelayed({ stopScan() }, 15000)
    }

    fun stopScan() {
        if (!scanning) return
        scanning = false; bleOn = false; classicOn = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) { }
        try { adapter?.cancelDiscovery() } catch (_: Exception) { }
        a.js("onScanState", "done", "")
    }

    fun obdConnect(address: String, mode: String) {
        val ad = adapter ?: return a.js("onObdState", "error", "Bluetooth indisponível")
        stopScan()
        obd.connect(ad, address, mode)
    }
    fun obdSend(cmd: String) = obd.send(cmd)
    fun obdClose() = obd.close()

    fun ledConnect(address: String) {
        val ad = adapter ?: return a.js("onLedState", "error", "Bluetooth indisponível")
        stopScan()
        led.connect(ad, address)
    }
    fun ledWrite(hex: String) = led.write(hex)
    fun ledClose() = led.close()

    fun closeAll() { stopScan(); obd.close(); led.close(); try { a.unregisterReceiver(rx) } catch (_: Exception) { } }
}

/** Conversa com o adaptador ELM327, por BLE ou por Bluetooth clássico (SPP). */
@SuppressLint("MissingPermission")
class ElmLink(private val a: MainActivity) {
    companion object { @Volatile var pairingTarget: String? = null }
    private var gatt: BluetoothGatt? = null
    private var wChar: BluetoothGattCharacteristic? = null
    private var sock: BluetoothSocket? = null
    private var out: OutputStream? = null
    private val io = Executors.newSingleThreadExecutor()
    private val buf = StringBuilder()
    @Volatile private var open = false
    @Volatile private var userClosed = false

    fun connect(ad: BluetoothAdapter, address: String, mode: String) {
        close()
        userClosed = false
        a.js("onObdState", "connecting", "")
        val dev = try { ad.getRemoteDevice(address) } catch (_: Exception) {
            return a.js("onObdState", "error", "Endereço do adaptador inválido")
        }
        if (mode == "classic") connectClassic(ad, dev) else connectBle(dev)
    }

    /** Manda ATZ e espera o ELM327 responder; confirma que a conexão está de pé de verdade. */
    private fun probe(x: BluetoothSocket): Boolean {
        return try {
            val o = x.outputStream; val inp = x.inputStream
            Thread.sleep(300)
            while (inp.available() > 0) inp.read(ByteArray(inp.available()))
            o.write("ATZ\r".toByteArray()); o.flush()
            val sb = StringBuilder(); val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 4000) {
                val n = inp.available()
                if (n > 0) { val b = ByteArray(n); inp.read(b); sb.append(String(b, Charsets.ISO_8859_1)); if (sb.contains(">")) break }
                else Thread.sleep(40)
            }
            a.js("onObdLog", "resposta: " + sb.toString().replace("\r", " ").replace("\n", " ").trim().ifEmpty { "(nada)" })
            sb.contains(">") || sb.contains("ELM", true)
        } catch (e: Exception) { a.js("onObdLog", "erro no teste: ${e.message}"); false }
    }

    private fun connectClassic(ad: BluetoothAdapter, dev: BluetoothDevice) {
        Thread {
            var connected = false
            try {
                try { ad.cancelDiscovery() } catch (_: Exception) { }
                pairingTarget = dev.address
                val bonded = try { dev.bondState == BluetoothDevice.BOND_BONDED } catch (_: Exception) { false }
                a.js("onObdLog", if (bonded) "adaptador já pareado" else "adaptador não pareado: vou parear com 1234")
                val tries = listOf<Pair<String, () -> BluetoothSocket>>(
                    "seguro (pareado)" to { dev.createRfcommSocketToServiceRecord(SPP) },
                    "canal 1" to { dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(dev, 1) as BluetoothSocket },
                    "sem parear" to { dev.createInsecureRfcommSocketToServiceRecord(SPP) }
                )
                var s: BluetoothSocket? = null
                for ((nome, t) in tries) {
                    if (userClosed) break
                    a.js("onObdLog", "tentando $nome…")
                    try {
                        val x = t(); sock = x; x.connect()
                        if (probe(x)) { s = x; a.js("onObdLog", "funcionou: $nome"); break }
                        a.js("onObdLog", "$nome abriu mas o adaptador não respondeu")
                        try { x.close() } catch (_: Exception) { }
                    } catch (e: Exception) {
                        a.js("onObdLog", "$nome falhou: ${e.message ?: "erro"}")
                        try { sock?.close() } catch (_: Exception) { }
                    }
                    sock = null
                    Thread.sleep(600)
                }
                if (s == null) throw Exception("o adaptador não respondeu em nenhum modo")
                sock = s
                out = s.outputStream
                open = true
                connected = true
                a.js("onObdState", "connected", "classic")
                val inp = s.inputStream
                val b = ByteArray(512)
                while (open) {
                    val n = inp.read(b)
                    if (n < 0) break
                    feed(String(b, 0, n, Charsets.ISO_8859_1))
                }
            } catch (e: Exception) {
                if (!userClosed && !connected) a.js("onObdState", "error", "Não conectou: ${e.message ?: "falha"}")
                else if (!userClosed) a.js("onObdLog", "conexão caiu: ${e.message}")
            } finally {
                open = false
                try { sock?.close() } catch (_: Exception) { }
                sock = null
                out = null
                if (!userClosed && connected) a.js("onObdState", "disconnected", "")
            }
        }.start()
    }

    private fun connectBle(dev: BluetoothDevice) {
        a.runOnUiThread {
            gatt = dev.connectGatt(a, false, cb, BluetoothDevice.TRANSPORT_LE)
        }
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val was = open
                open = false
                try { g.close() } catch (_: Exception) { }
                if (gatt == g) { gatt = null; wChar = null }
                if (!userClosed) {
                    if (was) a.js("onObdState", "disconnected", "")
                    else a.js("onObdState", "error", "Não conectou (status $status)")
                }
            }
        }

        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val pair = pick(g)
            if (pair == null) {
                a.js("onObdState", "error", "Não achei o serviço de dados do adaptador")
                g.disconnect()
                return
            }
            val (n, w) = pair
            wChar = w
            g.setCharacteristicNotification(n, true)
            val d = n.getDescriptor(CCCD)
            if (d == null) { ready(); return }
            val v = if (n.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(d, v)
            } else {
                d.value = v
                g.writeDescriptor(d)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            ready()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            feed(String(value, Charsets.ISO_8859_1))
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) feed(String(c.value ?: ByteArray(0), Charsets.ISO_8859_1))
        }
    }

    private fun ready() {
        if (open) return
        open = true
        a.js("onObdState", "connected", "ble")
    }

    /** Acha o par (notificação, escrita) do serviço serial do adaptador. */
    private fun pick(g: BluetoothGatt): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        val known = listOf("0000fff0", "0000ffe0", "000018f0", "e7810a71")
        val svcs = g.services.filter { !isStd(it.uuid) }.sortedBy { s ->
            val u = s.uuid.toString().lowercase()
            val i = known.indexOfFirst { u.startsWith(it) }
            if (i < 0) 99 else i
        }
        for (s in svcs) {
            val n = s.characteristics.firstOrNull { it.properties and P_NOTIFY != 0 }
            val w = s.characteristics.firstOrNull { it.properties and P_WRITE != 0 }
            if (n != null && w != null) return Pair(n, w)
        }
        return null
    }

    fun send(cmd: String) {
        val bytes = (cmd + "\r").toByteArray(Charsets.ISO_8859_1)
        val o = out
        if (o != null) {
            io.execute {
                try { o.write(bytes); o.flush() } catch (_: Exception) { a.js("onObdData", "SEND ERROR") }
            }
            return
        }
        val g = gatt
        val c = wChar
        if (g == null || c == null || !open) { a.js("onObdData", "NOT CONNECTED"); return }
        // BLE: manda em pedaços de 20 bytes
        var i = 0
        while (i < bytes.size) {
            val end = minOf(i + 20, bytes.size)
            writeChar(g, c, bytes.copyOfRange(i, end))
            i = end
            if (i < bytes.size) Thread.sleep(15)
        }
    }

    /** Junta os pedaços até o prompt ">" do ELM327 e entrega a resposta inteira. */
    private fun feed(s: String) {
        synchronized(buf) {
            buf.append(s)
            var i = buf.indexOf(">")
            while (i >= 0) {
                val msg = buf.substring(0, i).replace("\r", "\n").replace("\u0000", "").trim()
                buf.delete(0, i + 1)
                a.js("onObdData", msg)
                i = buf.indexOf(">")
            }
        }
    }

    fun close() {
        userClosed = true
        open = false
        try { sock?.close() } catch (_: Exception) { }
        sock = null
        out = null
        gatt?.let {
            try { it.disconnect() } catch (_: Exception) { }
            try { it.close() } catch (_: Exception) { }
        }
        gatt = null
        wChar = null
        synchronized(buf) { buf.setLength(0) }
    }
}

/** Fita de LED Bluetooth (controladores tipo ELK-BLEDOM, duoCo, Lotus Lamp). */
@SuppressLint("MissingPermission")
class LedLink(private val a: MainActivity) {
    private var gatt: BluetoothGatt? = null
    private var wChar: BluetoothGattCharacteristic? = null
    @Volatile private var open = false
    @Volatile private var userClosed = false
    private val lock = Object()

    fun connect(ad: BluetoothAdapter, address: String) {
        close()
        userClosed = false
        a.js("onLedState", "connecting", "")
        val dev = try { ad.getRemoteDevice(address) } catch (_: Exception) {
            return a.js("onLedState", "error", "Endereço da fita inválido")
        }
        a.runOnUiThread { gatt = dev.connectGatt(a, false, cb, BluetoothDevice.TRANSPORT_LE) }
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val was = open
                open = false
                try { g.close() } catch (_: Exception) { }
                if (gatt == g) { gatt = null; wChar = null }
                if (!userClosed) a.js("onLedState", if (was) "disconnected" else "error", if (was) "" else "Não conectou (status $status)")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val prefer = listOf("0000fff3", "0000ffe1", "0000ffd9", "0000ffd1")
            val all = g.services.filter { !isStd(it.uuid) }.flatMap { it.characteristics }
                .filter { it.properties and P_WRITE != 0 }
            val c = prefer.firstNotNullOfOrNull { p -> all.firstOrNull { it.uuid.toString().lowercase().startsWith(p) } }
                ?: all.firstOrNull()
            if (c == null) {
                a.js("onLedState", "error", "Essa fita não tem um canal de comando conhecido")
                g.disconnect()
                return
            }
            wChar = c
            open = true
            a.js("onLedState", "connected", c.uuid.toString())
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            synchronized(lock) { lock.notifyAll() }
        }
    }

    fun write(hex: String) {
        val g = gatt
        val c = wChar
        if (g == null || c == null || !open) return
        val clean = hex.filter { it.isLetterOrDigit() }
        if (clean.length % 2 != 0) return
        val bytes = ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        try { writeChar(g, c, bytes) } catch (_: Exception) { }
    }

    fun close() {
        userClosed = true
        open = false
        gatt?.let {
            try { it.disconnect() } catch (_: Exception) { }
            try { it.close() } catch (_: Exception) { }
        }
        gatt = null
        wChar = null
    }
}
