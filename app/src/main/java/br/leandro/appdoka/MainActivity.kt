package br.leandro.appdoka

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * Tela única: um WebView que mostra a interface (assets/www/index.html)
 * e uma ponte "Android" para o JavaScript falar com o Bluetooth.
 */
class MainActivity : Activity() {

    lateinit var web: WebView
    lateinit var bt: BtHub
    lateinit var usb: UsbElm

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        web = WebView(this)
        web.setBackgroundColor(0xFF0B0D10.toInt())
        setContentView(web)
        hideBars()

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()

        bt = BtHub(this)
        usb = UsbElm(this)
        web.addJavascriptInterface(Bridge(this), "Android")
        web.loadUrl("file:///android_asset/www/index.html")
    }

    @Suppress("DEPRECATION")
    private fun hideBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    /** Chama uma função global do JavaScript: window.fn(args...) */
    fun js(fn: String, vararg args: Any?) {
        val a = args.joinToString(",") {
            when (it) {
                null -> "null"
                is Boolean, is Int, is Long, is Double, is Float -> it.toString()
                else -> JSONObject.quote(it.toString())
            }
        }
        runOnUiThread {
            if (::web.isInitialized) web.evaluateJavascript("window.$fn&&window.$fn($a)", null)
        }
    }

    fun neededPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasPerms(): Boolean =
        neededPerms().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        js("onPerms", hasPerms())
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        web.evaluateJavascript("window.appBack&&window.appBack()") { r ->
            if (r != "true") super@MainActivity.onBackPressed()
        }
    }

    override fun onDestroy() {
        bt.closeAll()
        usb.destroy()
        web.destroy()
        super.onDestroy()
    }
}

/** Métodos que o JavaScript enxerga como window.Android.xxx() */
class Bridge(private val a: MainActivity) {
    @JavascriptInterface fun hasPermissions(): Boolean = a.hasPerms()
    @JavascriptInterface fun requestPermissions() { a.runOnUiThread { a.requestPermissions(a.neededPerms(), 1) } }

    @JavascriptInterface fun scan() { a.bt.scan() }
    @JavascriptInterface fun stopScan() { a.bt.stopScan() }

    @JavascriptInterface fun obdConnect(address: String, mode: String) {
        if (mode == "usb") { a.bt.obdClose(); a.usb.connect() } else { a.usb.close(); a.bt.obdConnect(address, mode) }
    }
    @JavascriptInterface fun obdDisconnect() { a.bt.obdClose(); a.usb.close() }
    @JavascriptInterface fun obdSend(cmd: String) { if (a.usb.active) a.usb.send(cmd) else a.bt.obdSend(cmd) }
    @JavascriptInterface fun usbInfo(): String = a.usb.describe()

    @JavascriptInterface fun ledConnect(address: String) { a.bt.ledConnect(address) }
    @JavascriptInterface fun ledDisconnect() { a.bt.ledClose() }
    @JavascriptInterface fun ledWrite(hex: String) { a.bt.ledWrite(hex) }

    @JavascriptInterface fun shareText(text: String) {
        a.runOnUiThread {
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            try { a.startActivity(Intent.createChooser(i, "Exportar dados")) } catch (_: Exception) { }
        }
    }

    @JavascriptInterface fun version(): String = BuildConfig.VERSION_NAME
}
