package uk.co.clearpath360.tagbench

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.provider.Settings
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject

class MainActivity : Activity(), NfcAdapter.ReaderCallback {
    private lateinit var web: WebView
    private var loaded = false
    private var nfc: NfcAdapter? = null

    /** What the next tag tap does. Set from the screens through Native.setMode. */
    private data class Mode(val type: String, val msg: NdefMessage? = null, val lock: Boolean = false, val repeat: Boolean = false)
    @Volatile private var mode = Mode("read")
    @Volatile private var busy = false
    @Volatile private var vibrate = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nfc = NfcAdapter.getDefaultAdapter(this)
        val crash = TagBenchApp.takeCrash(application)
        if (crash != null) {
            android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
                .setTitle("Tag Bench crashed last time")
                .setMessage("Tap Copy and paste it to Claude.\n\n" + crash.take(1500))
                .setPositiveButton("Copy") { _, _ ->
                    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Tag Bench crash", crash))
                    Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Close", null)
                .show()
        }
        try {
            window.statusBarColor = Color.parseColor("#ffffff")
            window.navigationBarColor = Color.parseColor("#ffffff")
        } catch (e: Exception) { }
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#ffffff"))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Native")
        web.webChromeClient = android.webkit.WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                loaded = true
                val v = packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
                web.evaluateJavascript("window.BUILD=${JSONObject.quote(v)}; window.onResumeApp && window.onResumeApp();", null)
            }
        }
        setContentView(web)
        try {
            window.insetsController?.setSystemBarsAppearance(
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        } catch (e: Exception) { }
        web.loadUrl("file:///android_asset/app.html")
    }

    override fun onResume() {
        super.onResume()
        startReader()
        if (loaded) web.evaluateJavascript("window.onResumeApp && window.onResumeApp()", null)
    }

    override fun onPause() {
        super.onPause()
        try { nfc?.disableReaderMode(this) } catch (e: Exception) { }
    }

    private fun startReader() {
        val a = nfc ?: return
        if (!a.isEnabled) return
        val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V
        val extras = Bundle().apply { putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 300) }
        try { a.enableReaderMode(this, this, flags, extras) } catch (e: Exception) { }
    }

    /** Called on the NFC thread each time a tag comes into range. */
    override fun onTagDiscovered(tag: Tag) {
        if (busy) return
        busy = true
        val m = mode
        val result = try {
            when (m.type) {
                "write" -> NfcCore.write(tag, m.msg!!, m.lock)
                "erase" -> NfcCore.erase(tag)
                "lock" -> NfcCore.lock(tag)
                else -> NfcCore.read(tag)
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("action", m.type).put("error", e.message ?: "Something went wrong")
        }
        result.put("time", System.currentTimeMillis())
        if (m.type != "read" && !m.repeat && result.optBoolean("ok")) mode = Mode("read")
        buzz(result.optBoolean("ok"))
        runOnUiThread {
            web.evaluateJavascript("window.onTag && window.onTag(${JSONObject.quote(result.toString())})", null)
        }
        busy = false
    }

    private fun buzz(ok: Boolean) {
        if (!vibrate) return
        try {
            @Suppress("DEPRECATION")
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (ok) v.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
            else v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 80, 90, 80), -1))
        } catch (e: Exception) { }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.onBack ? window.onBack() : false") { r ->
            if (r != "true") finish()
        }
    }

    inner class Bridge {
        @JavascriptInterface fun load(): String = Store.load(this@MainActivity)
        @JavascriptInterface fun save(s: String) { Store.save(this@MainActivity, s) }

        /** "none" = phone has no NFC, "off" = NFC switched off, "on" = ready */
        @JavascriptInterface fun nfcState(): String {
            val a = nfc ?: return "none"
            return if (a.isEnabled) "on" else "off"
        }

        @JavascriptInterface fun openNfcSettings() {
            runOnUiThread {
                try { startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }
                catch (e: Exception) { try { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } catch (x: Exception) { } }
            }
        }

        @JavascriptInterface fun setVibrate(on: Boolean) { vibrate = on }

        /** job JSON: {type:"read"|"write"|"erase"|"lock", records:[..] or raw, lock, repeat}. Returns "" or an error. */
        @JavascriptInterface fun setMode(jobJson: String): String {
            return try {
                val j = JSONObject(jobJson)
                val type = j.optString("type", "read")
                mode = if (type == "write") Mode("write", NfcCore.buildMessage(j), j.optBoolean("lock"), j.optBoolean("repeat"))
                else Mode(type, null, false, j.optBoolean("repeat"))
                ""
            } catch (e: Exception) {
                mode = Mode("read")
                e.message ?: "Could not prepare that"
            }
        }

        @JavascriptInterface fun measure(jobJson: String): String =
            try { NfcCore.measure(JSONObject(jobJson)).toString() } catch (e: Exception) { JSONObject().put("ok", false).put("error", "Could not measure").toString() }

        @JavascriptInterface fun toast(m: String) {
            runOnUiThread { Toast.makeText(this@MainActivity, m, Toast.LENGTH_SHORT).show() }
        }

        @JavascriptInterface fun copy(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Tag Bench", text))
            }
        }

        @JavascriptInterface fun share(text: String) {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    startActivity(Intent.createChooser(i, "Share tag details"))
                } catch (e: Exception) { }
            }
        }

        /** Opens links, phone numbers, emails, maps and so on in the right app. */
        @JavascriptInterface fun open(uri: String) {
            runOnUiThread {
                try {
                    val scheme = Uri.parse(uri).scheme?.lowercase() ?: ""
                    if (scheme in setOf("http", "https", "tel", "mailto", "sms", "smsto", "geo")) {
                        val action = if (scheme == "tel") Intent.ACTION_DIAL else Intent.ACTION_VIEW
                        startActivity(Intent(action, Uri.parse(uri)))
                    } else Toast.makeText(this@MainActivity, "Can't open that type of link", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "No app on the phone can open that", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface fun openApp(pkg: String) {
            runOnUiThread {
                val i = packageManager.getLaunchIntentForPackage(pkg)
                if (i != null) startActivity(i)
                else Toast.makeText(this@MainActivity, "That app isn't installed", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface fun exportFile(name: String, mime: String, content: String): String {
            return try {
                val v = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return "Could not save the file"
                contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
                "Saved to Downloads: $name"
            } catch (e: Exception) { "Could not save the file" }
        }
    }
}
