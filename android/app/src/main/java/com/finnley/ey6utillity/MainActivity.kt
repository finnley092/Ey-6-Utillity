package com.finnley.ey6utility

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebView
import org.json.JSONObject

/** Hostet die unveränderte index.html in einer WebView und stellt die Bluetooth-Brücke bereit. */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var ble: BleBridge
    private val bg = Color.rgb(10, 18, 48)
    private val saveRequest = 4242
    private var pendingSave: Pair<Int, String>? = null

    private val store by lazy { getSharedPreferences("ls", Context.MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg

        web = WebView(this)
        web.setBackgroundColor(bg)
        setContentView(web)

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
        }

        ble = BleBridge(this) { js -> runOnUiThread { web.evaluateJavascript(js, null) } }
        web.addJavascriptInterface(Native(), "AndroidBLE")
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result.confirm() }
                    .setOnCancelListener { result.confirm() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result.confirm() }
                    .setNegativeButton("Abbrechen") { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }
        }

        loadPage()
    }

    private fun loadPage() {
        val html = assets.open("index.html").bufferedReader().use { it.readText() }
        val js = assets.open("bridge.js").bufferedReader().use { it.readText() }

        // localStorage-Inhalt vor der Seite bereitstellen (bridge.js ersetzt localStorage dauerhaft)
        val saved = JSONObject()
        for ((k, v) in store.all) if (v is String) saved.put(k, v)
        val savedJs = saved.toString().replace("</", "<\\/")

        val inject = "<script>window.__nativeStore=$savedJs;\n$js\n</script>"
        val idx = html.indexOf("<head>")
        val page = if (idx >= 0) {
            html.substring(0, idx + 6) + inject + html.substring(idx + 6)
        } else {
            inject + html
        }
        web.loadDataWithBaseURL("file:///android_asset/", page, "text/html", "utf-8", null)
    }

    /** Aufrufe aus bridge.js */
    private inner class Native {
        @JavascriptInterface
        fun post(s: String) {
            val m = try { JSONObject(s) } catch (e: Exception) { return }
            runOnUiThread { handle(m) }
        }
    }

    private fun handle(m: JSONObject) {
        val cmd = m.optString("cmd")
        val id = if (m.has("id")) m.optInt("id") else null

        when (cmd) {
            "store" -> {
                val ed = store.edit()
                when (m.optString("op")) {
                    "set" -> ed.putString(m.optString("key"), m.optString("value"))
                    "del" -> ed.remove(m.optString("key"))
                    "clear" -> ed.clear()
                }
                ed.apply()
            }

            "copy" -> {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("EY6", m.optString("text")))
                if (id != null) ble.reply(id, true, null)
            }

            "share" -> {
                if (id == null) return
                val name = m.optString("name", "log.txt").ifBlank { "log.txt" }
                pendingSave = Pair(id, m.optString("text"))
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TITLE, name)
                }
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(i, saveRequest)
                } catch (e: Exception) {
                    pendingSave = null
                    ble.reply(id, false, JSONObject().put("name", "NetworkError").put("message", "Speichern nicht möglich."))
                }
            }

            else -> ble.handle(m)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != saveRequest) return
        val p = pendingSave ?: return
        pendingSave = null
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            ble.reply(p.first, true, null)
            return
        }
        try {
            contentResolver.openOutputStream(uri, "wt")?.use { it.write(p.second.toByteArray(Charsets.UTF_8)) }
            ble.reply(p.first, true, null)
        } catch (e: Exception) {
            ble.reply(p.first, false, JSONObject().put("name", "NetworkError").put("message", e.message ?: "Fehler"))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        ble.onPermissionResult()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        ble.shutdown()
        super.onDestroy()
    }
}
