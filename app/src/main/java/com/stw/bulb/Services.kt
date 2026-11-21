package com.stw.bulb

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import org.json.JSONArray

fun Service.goForeground(id: Int, text: String, type: Int) {
    val nm = getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(NotificationChannel("stw", "STW Bulb", NotificationManager.IMPORTANCE_LOW))
    val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    val n = Notification.Builder(this, "stw").setContentTitle("STW Bulb").setContentText(text).setSmallIcon(android.R.drawable.ic_menu_view).setContentIntent(pi).build()
    if (Build.VERSION.SDK_INT >= 29) startForeground(id, n, type) else startForeground(id, n)
}

class FxService : Service() {
    private var wl: PowerManager.WakeLock? = null
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, s: Int): Int {
        Engine.init(this)
        goForeground(1, "Light effect running — tap to open", ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (wl == null) { wl = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "stw:fx"); wl?.acquire(6 * 3600 * 1000L) }
        return START_NOT_STICKY
    }
    override fun onDestroy() { wl?.release(); super.onDestroy() }
}

class SyncService : Service() {
    private var proj: MediaProjection? = null
    private var ir: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private var ht: HandlerThread? = null
    private var last = 0L
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, s: Int): Int {
        Engine.init(this)
        goForeground(2, "Screen colour sync on — tap to open", ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        @Suppress("DEPRECATION") val data = i?.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        Engine.fx("*", "stop", 5, 120)
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        proj = mpm.getMediaProjection(i!!.getIntExtra("code", 0), data)
        ht = HandlerThread("stwsync").also { it.start() }
        val h = Handler(ht!!.looper)
        proj!!.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, h)
        val w = 72; val hh = 128
        ir = ImageReader.newInstance(w, hh, PixelFormat.RGBA_8888, 2)
        vd = proj!!.createVirtualDisplay("stw", w, hh, resources.displayMetrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir!!.surface, null, h)
        ir!!.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage()
            if (img != null) {
                if (System.currentTimeMillis() - last >= 100) {
                    last = System.currentTimeMillis()
                    val p = img.planes[0]; val b = p.buffer; var rs = 0L; var gs = 0L; var bs = 0L; var n = 0
                    for (y in 0 until hh step 4) for (x in 0 until w step 4) { val o = y * p.rowStride + x * p.pixelStride; rs += b.get(o).toInt() and 255; gs += b.get(o + 1).toInt() and 255; bs += b.get(o + 2).toInt() and 255; n++ }
                    val c = doubleArrayOf(rs.toDouble() / n, gs.toDouble() / n, bs.toDouble() / n); val m = c.max()
                    val k = if (m < 20) 0.0 else (255.0 / m).let { Math.pow(it, 0.6) }
                    Engine.fast("*", "color", JSONArray(listOf(c[0] * k, c[1] * k, c[2] * k)))
                }
                img.close()
            }
        }, h)
        return START_NOT_STICKY
    }
    override fun onDestroy() { vd?.release(); ir?.close(); proj?.stop(); ht?.quitSafely(); super.onDestroy() }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Engine.init(c)
        val pr = goAsync()
        Engine.pool.execute { try { if (i.action == Intent.ACTION_BOOT_COMPLETED) Engine.schedAll() else Engine.runAuto(i.getStringExtra("id") ?: "") } finally { pr.finish() } }
    }
}

class ShakeService : Service(), SensorEventListener {
    private var wl: PowerManager.WakeLock? = null
    private var last = 0L; private var first = 0L; private var cnt = 0
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, s: Int): Int {
        Engine.init(this)
        goForeground(3, "Shake 3 times to toggle lights", ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val sm = getSystemService(SENSOR_SERVICE) as SensorManager
        sm.unregisterListener(this)
        sm.registerListener(this, sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER), SensorManager.SENSOR_DELAY_GAME)
        if (wl == null) { wl = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "stw:shake"); wl?.acquire() }
        return START_STICKY
    }
    override fun onSensorChanged(e: SensorEvent) {
        val g = Math.sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble()) / 9.81
        val n = System.currentTimeMillis()
        if (g > 2.7 && n - last > 180) {
            last = n
            if (n - first > 1200) { first = n; cnt = 0 }
            if (++cnt >= 3) {
                cnt = 0; first = 0
                @Suppress("DEPRECATION") (getSystemService(VIBRATOR_SERVICE) as Vibrator).vibrate(60)
                Engine.pool.execute { Engine.bindWifi(); Engine.fx("*", "stop", 5, 120); Engine.allOn = !Engine.allOn; Engine.act("*", if (Engine.allOn) "on" else "off", null) }
            }
        }
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    override fun onDestroy() { (getSystemService(SENSOR_SERVICE) as SensorManager).unregisterListener(this); wl?.release(); super.onDestroy() }
}
