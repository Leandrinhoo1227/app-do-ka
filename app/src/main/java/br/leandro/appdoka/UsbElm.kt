package br.leandro.appdoka

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.util.concurrent.Executors

/**
 * Adaptador ELM327 ligado por cabo USB na central.
 * Funciona com os chips mais comuns desses cabos: CH340/CH341, FTDI, PL2303, CP210x e CDC.
 */
class UsbElm(private val a: MainActivity) {
    private val ACTION = "br.leandro.appdoka.USB_PERMISSION"
    private val um = a.getSystemService(Context.USB_SERVICE) as UsbManager
    private var port: UsbSerialPort? = null
    private var ioMgr: SerialInputOutputManager? = null
    private val io = Executors.newSingleThreadExecutor()
    private val buf = StringBuilder()
    @Volatile var active = false
        private set
    @Volatile private var userClosed = false

    private val permRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != ACTION) return
            val ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (ok) Thread { openFirst() }.start()
            else a.js("onObdState", "error", "Permissão do USB negada. Toque em Conectar USB de novo e aceite.")
        }
    }

    init {
        val f = IntentFilter(ACTION)
        try {
            if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(permRx, f, Context.RECEIVER_NOT_EXPORTED)
            else a.registerReceiver(permRx, f)
        } catch (_: Exception) { }
    }

    private fun drivers(): List<UsbSerialDriver> = try {
        UsbSerialProber.getDefaultProber().findAllDrivers(um)
    } catch (_: Exception) { emptyList() }

    /** Lista o que está ligado nas USBs, para ajudar a diagnosticar. */
    fun describe(): String {
        val devs = um.deviceList.values
        if (devs.isEmpty()) return "nenhum aparelho USB ligado"
        return devs.joinToString("; ") { d ->
            val known = drivers().any { it.device.deviceId == d.deviceId }
            String.format("%04X:%04X %s%s", d.vendorId, d.productId, d.productName ?: "", if (known) " (serial ok)" else "")
        }
    }

    fun connect() {
        close()
        userClosed = false
        a.js("onObdState", "connecting", "")
        a.js("onObdLog", "USB: " + describe())
        val d = drivers().firstOrNull()
        if (d == null) {
            a.js("onObdState", "error", "Nenhum adaptador USB encontrado. Confira o cabo na USB da central.")
            return
        }
        if (!um.hasPermission(d.device)) {
            a.js("onObdLog", "pedindo permissão do USB…")
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(a, 0, Intent(ACTION).setPackage(a.packageName), flags)
            um.requestPermission(d.device, pi)
            return
        }
        Thread { openFirst() }.start()
    }

    /** Testa as velocidades mais usadas pelos ELM327 até o adaptador responder ao ATZ. */
    private fun openFirst() {
        val d = drivers().firstOrNull() ?: return a.js("onObdState", "error", "Adaptador USB sumiu")
        val conn = um.openDevice(d.device) ?: return a.js("onObdState", "error", "Não consegui abrir o USB")
        val p = d.ports.firstOrNull() ?: return a.js("onObdState", "error", "Adaptador USB sem porta serial")
        try {
            p.open(conn)
            try { p.setDTR(true); p.setRTS(true) } catch (_: Exception) { }
            var ok = false
            for (baud in listOf(38400, 9600, 115200, 230400, 500000)) {
                if (userClosed) break
                p.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                a.js("onObdLog", "testando $baud bps…")
                if (probe(p)) { ok = true; a.js("onObdLog", "funcionou: USB a $baud bps"); break }
            }
            if (!ok) throw Exception("o adaptador não respondeu em nenhuma velocidade")
            port = p
            active = true
            val m = SerialInputOutputManager(p, object : SerialInputOutputManager.Listener {
                override fun onNewData(data: ByteArray) = feed(String(data, Charsets.ISO_8859_1))
                override fun onRunError(e: Exception) {
                    active = false
                    if (!userClosed) { a.js("onObdLog", "USB caiu: ${e.message}"); a.js("onObdState", "disconnected", "") }
                }
            })
            ioMgr = m
            m.start()
            a.js("onObdState", "connected", "usb")
        } catch (e: Exception) {
            try { p.close() } catch (_: Exception) { }
            active = false
            if (!userClosed) a.js("onObdState", "error", "USB: ${e.message ?: "falha"}")
        }
    }

    private fun probe(p: UsbSerialPort): Boolean {
        return try {
            val tmp = ByteArray(256)
            try { while (p.read(tmp, 50) > 0) { } } catch (_: Exception) { }
            p.write("\rATZ\r".toByteArray(), 500)
            val sb = StringBuilder(); val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 2500) {
                val n = p.read(tmp, 200)
                if (n > 0) { sb.append(String(tmp, 0, n, Charsets.ISO_8859_1)); if (sb.contains(">")) break }
            }
            val txt = sb.toString().replace("\r", " ").replace("\n", " ").trim()
            a.js("onObdLog", "resposta: " + txt.ifEmpty { "(nada)" })
            sb.contains(">") || sb.contains("ELM", true)
        } catch (e: Exception) { a.js("onObdLog", "erro no teste: ${e.message}"); false }
    }

    fun send(cmd: String) {
        val p = port
        if (p == null || !active) { a.js("onObdData", "NOT CONNECTED"); return }
        val bytes = (cmd + "\r").toByteArray(Charsets.ISO_8859_1)
        io.execute { try { p.write(bytes, 1000) } catch (_: Exception) { a.js("onObdData", "SEND ERROR") } }
    }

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
        active = false
        try { ioMgr?.stop() } catch (_: Exception) { }
        ioMgr = null
        try { port?.close() } catch (_: Exception) { }
        port = null
        synchronized(buf) { buf.setLength(0) }
    }

    fun destroy() { close(); try { a.unregisterReceiver(permRx) } catch (_: Exception) { } }
}
