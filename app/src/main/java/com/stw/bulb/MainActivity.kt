package com.stw.bulb

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.webkit.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private val cap = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val d = r.data
        if (r.resultCode == RESULT_OK && d != null) startForegroundService(Intent(this, SyncService::class.java).putExtra("code", r.resultCode).putExtra("data", d as android.os.Parcelable))
        else web.evaluateJavascript("toast('Screen sync cancelled')", null)
    }

    inner class Bridge {
        @JavascriptInterface
        fun call(id: Int, js: String) {
            Engine.pool.execute {
                val r = try { Engine.handle(JSONObject(js)) } catch (e: Exception) { JSONObject().put("err", e.toString()) }
                runOnUiThread { web.evaluateJavascript("window.__cb($id," + JSONObject.quote(r.toString()) + ")", null) }
            }
        }
        @JavascriptInterface
        fun shake(on: Boolean) {
            Engine.S.put("shake", on); Engine.save()
            runOnUiThread { if (on) startForegroundService(Intent(this@MainActivity, ShakeService::class.java)) else stopService(Intent(this@MainActivity, ShakeService::class.java)) }
        }
        @JavascriptInterface
        fun sync(on: Boolean) {
            runOnUiThread {
                if (on) cap.launch((getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent())
                else stopService(Intent(this@MainActivity, SyncService::class.java))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        val hostCmd = intent?.data?.host?.let { if (it == "on" || it == "off") it else it.replaceFirstChar { c -> c.uppercase() } }
        val cmd = intent?.getStringExtra("cmd") ?: hostCmd   // launcher shortcuts / voice: run silently and close
        if (cmd != null) {
            Engine.pool.execute { Engine.bindWifi(); if (cmd == "on" || cmd == "off") Engine.act("*", cmd, null) else Engine.scene("*", cmd); runOnUiThread { finish() } }
            return
        }
        web = WebView(this)
        setContentView(web)
        val loader = WebViewAssetLoader.Builder().addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = loader.shouldInterceptRequest(request.url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) { runOnUiThread { request.grant(request.resources) } }
        }
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.addJavascriptInterface(Bridge(), "Android")
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 1)
        if (Engine.S.optBoolean("shake")) startForegroundService(Intent(this, ShakeService::class.java))
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    override fun onResume() { super.onResume(); if (::web.isInitialized) Engine.pool.execute { Engine.bindWifi() } }
}
