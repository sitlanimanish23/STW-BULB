package com.stw.bulb

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.MessageDigest
import java.util.Calendar
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

object Engine {
    lateinit var ctx: Context
    val pool = Executors.newCachedThreadPool()
    var S = JSONObject()
    val locks = ConcurrentHashMap<String, Any>()
    val slot = ConcurrentHashMap<String, String>()
    val busy = ConcurrentHashMap.newKeySet<String>()
    val scenes = listOf("Relax", "Focus", "Movie", "Night")

    fun save() { ctx.getSharedPreferences("stw", 0).edit().putString("s", S.toString()).apply() }
    fun hs(p: String): String = MessageDigest.getInstance("SHA-256").digest(("stw" + p).toByteArray()).joinToString("") { "%02x".format(it) }

    // Force traffic over Wi-Fi even when that Wi-Fi has no internet (needed for the bulb's own network)
    fun bindWifi() {
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val c = cm.getNetworkCapabilities(n) ?: continue
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) { cm.bindProcessToNetwork(n); return }
            }
        } catch (e: Exception) { }
    }

    fun send(ip: String, c: String, tries: Int = 3): Pair<Boolean, String> {
        val h = ip.substringBefore(":")
        val p = ip.substringAfter(":", "80").toInt()
        var err = ""
        synchronized(locks.getOrPut(ip) { Any() }) {
            for (i in 1..tries) {
                try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(h, p), 2000)
                        s.soTimeout = 400
                        s.getOutputStream().apply { write((c + "\r").toByteArray()); flush() }
                        val r = try {
                            val b = ByteArray(256)
                            val n = s.getInputStream().read(b)
                            if (n > 0) String(b, 0, n) else ""
                        } catch (e: Exception) { "" }
                        Thread.sleep(20)
                        return Pair(true, r)
                    }
                } catch (e: Exception) { err = e.toString(); Thread.sleep(120) }
            }
        }
        return Pair(false, err)
    }

    // colour with gamma + per-channel calibration
    fun cc(v: JSONArray): String {
        val c = S.getJSONObject("cal")
        val k = doubleArrayOf(c.getDouble("r"), c.getDouble("gr"), c.getDouble("b"))
        val sb = StringBuilder("0001xx01")
        for (i in 0..2) {
            val x = (v.getDouble(i) * k[i]).coerceIn(0.0, 255.0)
            val y = Math.round(255.0 * (x / 255.0).pow(c.getDouble("g"))).toInt().coerceIn(0, 255)
            sb.append("%03d".format(y))
        }
        return sb.toString()
    }

    fun build(b: JSONObject, a: String, v: Any?): String {
        val white = b.optString("type") == "white"
        return when (a) {
            "on" -> "0001xx09xxx1"
            "off" -> "0001xx09xxx0"
            "color" -> cc(v as JSONArray)
            "bright" -> (if (white) "0001xx02" else "0001xx07") + "%03d".format((v as Number).toInt().coerceIn(5, 100))
            "temp" -> (if (white) "0001xx01" else "0001xx10") + (v as Number).toInt().coerceIn(2700, 6500).toString()
            "raw" -> v.toString()
            else -> "0001xx03"
        }
    }

    fun bulbList(): List<JSONObject> {
        val a = S.getJSONArray("bulbs")
        return (0 until a.length()).map { a.getJSONObject(it) }
    }
    fun tg(t: String): List<JSONObject> = bulbList().filter { t == "*" || it.getString("id") == t }

    fun act(t: String, a: String, v: Any?): JSONObject {
        val res = JSONObject()
        val fs = tg(t).map { b ->
            pool.submit(Callable {
                Pair(b.getString("name"), try { send(b.getString("ip"), build(b, a, v)) } catch (e: Exception) { Pair(false, e.toString()) })
            })
        }
        for (f in fs) {
            val r = f.get()
            res.put(r.first, JSONObject().put("ok", r.second.first).put("r", r.second.second))
        }
        return JSONObject().put("res", res)
    }

    // latest-wins queue so sliders, music mode and effects never lag
    fun fast(t: String, a: String, v: Any?) {
        for (b in tg(t)) {
            val ip = b.getString("ip")
            slot[ip] = build(b, a, v)
            if (busy.add(ip)) {
                pool.execute {
                    while (true) {
                        val c = slot.remove(ip)
                        if (c == null) {
                            busy.remove(ip)
                            if (slot.containsKey(ip) && busy.add(ip)) continue
                            return@execute
                        }
                        send(ip, c, 2)
                    }
                }
            }
        }
    }

    fun up(ip: String): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(ip.substringBefore(":"), ip.substringAfter(":", "80").toInt()), 1000) }
        true
    } catch (e: Exception) { false }

    fun myIp(): String? {
        for (i in Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (i.name.startsWith("wlan")) for (a in Collections.list(i.inetAddresses)) if (a is Inet4Address) return a.hostAddress
        }
        return null
    }

    fun scan(): List<String> {
        val me = myIp() ?: return emptyList()
        val base = me.substringBeforeLast(".")
        val fs = (1..254).map { i -> pool.submit(Callable { val ip = "$base.$i"; if (ip != me && up(ip) && up("$ip:81")) ip else "" }) }
        return fs.map { it.get() }.filter { it.isNotEmpty() }
    }

    // bulb IP changed? find it again automatically
    fun heal() {
        while (true) {
            Thread.sleep(20000)
            try {
                bindWifi()
                val all = bulbList()
                val off = all.filter { !up(it.getString("ip")) }
                if (off.isEmpty()) continue
                val used = all.map { it.getString("ip") }.toSet()
                val free = scan().filter { it !in used }
                if (off.size == 1 && free.size == 1) { off[0].put("ip", free[0]); save() }
                else for (b in off) for (i in free) {
                    if (b.optString("sig").isNotEmpty() && send(i, "0001xx03", 1).second == b.optString("sig")) { b.put("ip", i); save() }
                }
            } catch (e: Exception) { }
        }
    }

    fun setup(ssid: String, pw: String): JSONObject {
        bindWifi()
        val out = JSONArray()
        for (c in listOf("0000xx01$ssid", "0000xx05SMTH", "0000xx02$pw", "0000xx0S11", "0000xx03")) {
            val ok = send("192.168.4.1", c).first
            out.put(ok)
            if (!ok) break
            Thread.sleep(1000)
        }
        return JSONObject().put("res", out)
    }

    fun handle(o: JSONObject): JSONObject {
        bindWifi()
        val t = o.optString("t", "*")
        if (o.optInt("m") == 1 && fxName.isNotEmpty() && fxName != "stop") fx("*", "stop", 5, 120)
        when (o.optString("op")) {
            "pinstate" -> return JSONObject().put("set", S.optString("pin").isNotEmpty())
            "auth" -> return JSONObject().put("ok", hs(o.optString("pin")) == S.optString("pin"))
            "setpin" -> { S.put("pin", hs(o.getString("pin"))); save() }
            "state" -> {
                val bs = bulbList()
                val fs = bs.map { b -> pool.submit(Callable { up(b.getString("ip")) }) }
                val apf = pool.submit(Callable { up("192.168.4.1") })
                val arr = JSONArray()
                bs.forEachIndexed { i, b -> arr.put(JSONObject(b.toString()).put("online", fs[i].get())) }
                return JSONObject().put("bulbs", arr).put("cal", S.getJSONObject("cal")).put("ap", apf.get())
                    .put("name", S.optString("name")).put("auto", S.getJSONArray("auto")).put("fx", fxName).put("shake", S.optBoolean("shake")).put("sc", JSONArray(scenes))
            }
            "fx" -> fx(t, o.optString("name"), o.optInt("sp", 5), o.optInt("bpm", 120))
            "addauto" -> { S.getJSONArray("auto").put(JSONObject().put("id", "a" + System.currentTimeMillis()).put("name", o.optString("name")).put("time", o.getString("time")).put("action", o.getString("action")).put("days", o.optJSONArray("days") ?: JSONArray()).put("bulb", o.optString("bulb", "*")).put("on", true)); save(); schedAll() }
            "delauto" -> { val n = JSONArray(); for (a in autos()) if (a.getString("id") != o.getString("id")) n.put(a) else cancelAlarm(a.getString("id")); S.put("auto", n); save() }
            "togauto" -> { for (a in autos()) if (a.getString("id") == o.getString("id")) a.put("on", !a.optBoolean("on", true)); save(); schedAll() }
            "scan" -> return JSONObject().put("found", JSONArray(scan()))
            "act" -> return act(t, o.getString("a"), o.opt("v"))
            "fast" -> fast(t, o.getString("a"), o.opt("v"))
            "setup" -> return setup(o.getString("ssid"), o.getString("pw"))
            "addbulb" -> {
                val ip = o.getString("ip")
                if (bulbList().none { it.getString("ip") == ip }) {
                    S.getJSONArray("bulbs").put(JSONObject().put("id", "b" + System.currentTimeMillis()).put("name", o.optString("name", "Bulb"))
                        .put("ip", ip).put("type", o.optString("type", "rgb")).put("sig", send(ip, "0001xx03", 1).second))
                    save()
                }
            }
            "delbulb" -> {
                val n = JSONArray()
                for (b in bulbList()) if (b.getString("id") != o.getString("id")) n.put(b)
                S.put("bulbs", n); save()
            }
            "rename" -> { for (b in bulbList()) if (b.getString("id") == o.getString("id")) b.put("name", o.getString("name")); save() }
            "cal" -> { S.put("cal", o.getJSONObject("cal")); save() }
            "setname" -> { S.put("name", o.optString("name")); save() }
        }
        return JSONObject().put("ok", true)
    }


    // ---------- effects (run in a foreground service, so they continue with the screen off) ----------
    @Volatile var fxId = 0
    @Volatile var allOn = false
    @Volatile var fxName = ""
    fun hsv(h: Double): JSONArray { val c = Color.HSVToColor(floatArrayOf((h * 360).toFloat(), 1f, 1f)); return JSONArray(listOf(Color.red(c), Color.green(c), Color.blue(c))) }
    fun col(t: String, r: Double, g: Double, b: Double) = fast(t, "color", JSONArray(listOf(r, g, b)))
    fun endFx(me: Int) { if (me == fxId) { fxName = ""; ctx.stopService(Intent(ctx, FxService::class.java)) } }
    fun fx(t: String, name: String, sp: Int, bpm: Int) {
        val me = ++fxId
        if (name == "stop" || name.isEmpty()) { fxName = ""; ctx.stopService(Intent(ctx, FxService::class.java)); return }
        fxName = name
        try { ctx.startForegroundService(Intent(ctx, FxService::class.java)) } catch (e: Exception) { }
        pool.execute { try { runFx(t, name, sp, maxOf(40, bpm), me) } catch (e: Exception) { } }
    }
    fun runFx(t: String, name: String, sp: Int, bpm: Int, me: Int) {
        var h = 0.0; val R = java.util.Random()
        while (me == fxId) when (name) {
            "candle" -> { val k = .35 + .65 * R.nextDouble(); col(t, 255 * k, (40 + 65 * R.nextDouble()) * k, 8 * R.nextDouble() * k); Thread.sleep(((80 + 200 * R.nextDouble()) * (11 - sp) / 5).toLong()) }
            "rainbow" -> { h = (h + .01 * sp / 5) % 1; fast(t, "color", hsv(h)); Thread.sleep(100) }
            "strobe" -> { col(t, 255.0, 255.0, 255.0); Thread.sleep(60); col(t, 0.0, 0.0, 0.0); Thread.sleep(maxOf(60, 500 - sp * 45).toLong()) }
            "beat" -> { h = (h + .15 + .25 * R.nextDouble()) % 1; fast(t, "color", hsv(h)); Thread.sleep(60000L / bpm) }
            "storm" -> { col(t, 0.0, 0.0, 30 + 60 * R.nextDouble()); Thread.sleep(400 + (1600 * R.nextDouble()).toLong())
                for (i in 0..R.nextInt(3)) { if (me != fxId) break; col(t, 255.0, 255.0, 255.0); Thread.sleep(70); col(t, 0.0, 0.0, 40.0); Thread.sleep(50 + (150 * R.nextDouble()).toLong()) } }
            "ocean" -> { h += .1 * sp / 5; col(t, 0.0, 120 + 100 * sin(h), 160 + 95 * cos(h * .7)); Thread.sleep(120) }
            "siren" -> { col(t, 255.0, 0.0, 0.0); Thread.sleep(250); col(t, 0.0, 0.0, 255.0); Thread.sleep(250) }
            "heart" -> { for (k in doubleArrayOf(1.0, .2, .8, .15)) { col(t, 255 * k, 0.0, 10 * k); Thread.sleep(160) }; Thread.sleep(550) }
            "sunrise" -> { for (i in 0..100) { if (me != fxId) break; val k = i / 100.0; col(t, 255 * (.15 + .85 * k), 255 * k * k * .75, 255 * k.pow(3) * .45); Thread.sleep(sp * 600L) }; endFx(me); return }
            "sleep" -> { for (i in 0..100) { if (me != fxId) break; fast(t, "bright", (100 - i * .95).toInt()); Thread.sleep(sp * 600L) }; if (me == fxId) act(t, "off", null); endFx(me); return }
            "fireplace" -> { val k = .5 + .5 * R.nextDouble(); col(t, 255 * k, (30 + 40 * R.nextDouble()) * k, 2.0); Thread.sleep(((120 + 380 * R.nextDouble()) * (11 - sp) / 5).toLong()) }
            "aurora" -> { h += .03 * sp / 5; col(t, 60 + 60 * sin(h * 1.3), 160 + 95 * sin(h), 120 + 100 * cos(h * .8)); Thread.sleep(150) }
            "lava" -> { h += .03 * sp / 5; col(t, 200 + 55 * sin(h), 20 + 40 * sin(h * 1.7), 60 + 60 * cos(h * .6)); Thread.sleep(150) }
            "police" -> { for (c in listOf(doubleArrayOf(255.0, 0.0, 0.0), doubleArrayOf(0.0, 0.0, 255.0))) { for (j in 0..1) { col(t, c[0], c[1], c[2]); Thread.sleep(70); col(t, 0.0, 0.0, 0.0); Thread.sleep(60) }; Thread.sleep(80) } }
            "disco" -> { fast(t, "color", hsv(R.nextDouble())); Thread.sleep(maxOf(80, 450 - sp * 40).toLong()) }
            "breathe" -> { h += .12 * sp / 5; val k = (1 + sin(h)) / 2; col(t, 0.0, 10 + 214 * k, 10 + 188 * k); Thread.sleep(80) }
            "comet" -> { for (i in 8 downTo 0) { col(t, 120.0 * i / 8, 160.0 * i / 8, 255.0 * i / 8); Thread.sleep(60) }; Thread.sleep(500 + (1500 * R.nextDouble()).toLong()) }
            "fireflies" -> { col(t, 0.0, 0.0, 0.0); Thread.sleep(300 + (1500 * R.nextDouble()).toLong()); col(t, 180.0, 255.0, 40.0); Thread.sleep(120 + (300 * R.nextDouble()).toLong()) }
            "sunset" -> { for (i in 100 downTo 0) { if (me != fxId) break; val k = i / 100.0; col(t, 255 * (.15 + .85 * k), 255 * k * k * .75, 255 * k.pow(3) * .45); Thread.sleep(sp * 600L) }; if (me == fxId) act(t, "off", null); endFx(me); return }
            "diwali" -> { val c = listOf(doubleArrayOf(255.0, 170.0, 20.0), doubleArrayOf(255.0, 90.0, 0.0), doubleArrayOf(255.0, 0.0, 120.0), doubleArrayOf(255.0, 40.0, 0.0))[R.nextInt(4)]; val k = .4 + .6 * R.nextDouble(); col(t, c[0] * k, c[1] * k, c[2] * k); Thread.sleep(((100 + 250 * R.nextDouble()) * (11 - sp) / 5).toLong()) }
            "holi" -> { fast(t, "color", hsv(R.nextDouble())); Thread.sleep(300 + (600 * R.nextDouble()).toLong()) }
            "tricolor" -> { for (c in listOf(doubleArrayOf(255.0, 103.0, 0.0), doubleArrayOf(255.0, 255.0, 255.0), doubleArrayOf(4.0, 160.0, 56.0))) { if (me != fxId) break; col(t, c[0], c[1], c[2]); Thread.sleep(10000L / sp) } }
            "neon" -> { col(t, 0.0, 255.0, 255.0); Thread.sleep(400); col(t, 0.0, 0.0, 0.0); Thread.sleep(50); col(t, 255.0, 0.0, 255.0); Thread.sleep(400); col(t, 0.0, 0.0, 0.0); Thread.sleep(50) }
            "rain" -> { col(t, 10.0, 30.0, 80 + 60 * R.nextDouble()); Thread.sleep(200 + (600 * R.nextDouble()).toLong()); if (R.nextInt(4) == 0) { col(t, 30.0, 80.0, 200.0); Thread.sleep(80) } }
            "ice" -> { col(t, 120 + 100 * R.nextDouble(), 200 + 55 * R.nextDouble(), 255.0); Thread.sleep(150 + (250 * R.nextDouble()).toLong()) }
            "christmas" -> { col(t, 255.0, 0.0, 0.0); Thread.sleep(10000L / sp / 2 + 300); col(t, 0.0, 255.0, 0.0); Thread.sleep(10000L / sp / 2 + 300) }
            else -> return
        }
    }
    // ---------- scenes and timers (work with the app closed) ----------
    val scenesMap = mapOf("Relax" to Pair(listOf(255, 120, 40), 30), "Focus" to Pair(listOf(255, 244, 229), 100), "Movie" to Pair(listOf(255, 90, 20), 20), "Night" to Pair(listOf(255, 50, 0), 10))
    fun scene(t: String, n: String) { val s = scenesMap[n] ?: return; act(t, "color", JSONArray(s.first)); act(t, "bright", s.second) }
    fun autos(): List<JSONObject> { val a = S.getJSONArray("auto"); return (0 until a.length()).map { a.getJSONObject(it) } }
    fun alarmPi(id: String): PendingIntent = PendingIntent.getBroadcast(ctx, id.hashCode(), Intent(ctx, AlarmReceiver::class.java).putExtra("id", id), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun cancelAlarm(id: String) { (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(alarmPi(id)) }
    fun nextTime(a: JSONObject): Long {
        val p = a.getString("time").split(":").map { it.toInt() }
        val days = a.optJSONArray("days")
        for (d in 0..7) {
            val x = Calendar.getInstance(); x.add(Calendar.DAY_OF_YEAR, d)
            x.set(Calendar.HOUR_OF_DAY, p[0]); x.set(Calendar.MINUTE, p[1]); x.set(Calendar.SECOND, 0); x.set(Calendar.MILLISECOND, 0)
            val wd = (x.get(Calendar.DAY_OF_WEEK) + 5) % 7
            if (x.timeInMillis > System.currentTimeMillis() && (days == null || days.length() == 0 || (0 until days.length()).any { days.getInt(it) == wd })) return x.timeInMillis
        }
        return 0
    }
    fun schedAll() {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val show = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        for (a in autos()) {
            val id = a.getString("id"); am.cancel(alarmPi(id))
            if (a.optBoolean("on", true)) { val t = nextTime(a); if (t > 0) am.setAlarmClock(AlarmManager.AlarmClockInfo(t, show), alarmPi(id)) }
        }
    }
    fun runAuto(id: String) {
        bindWifi()
        val a = autos().firstOrNull { it.getString("id") == id }
        if (a != null && a.optBoolean("on", true)) {
            val b = a.optString("bulb", "*"); val x = a.getString("action")
            when { x == "on" || x == "off" -> act(b, x, null); x == "sunrise" -> fx(b, "sunrise", 3, 120); else -> scene(b, x) }
        }
        schedAll()
    }
    fun init(c: Context) {
        if (::ctx.isInitialized) return
        ctx = c.applicationContext
        S = JSONObject(ctx.getSharedPreferences("stw", 0).getString("s", "{}") ?: "{}")
        if (!S.has("bulbs")) S.put("bulbs", JSONArray())
        if (!S.has("auto")) S.put("auto", JSONArray())
        if (!S.has("cal")) S.put("cal", JSONObject("{\"g\":1.6,\"r\":1,\"gr\":1,\"b\":1}"))
        if (!S.has("name")) S.put("name", "")
        bindWifi(); Thread { heal() }.apply { isDaemon = true; start() }; schedAll()
    }
}
