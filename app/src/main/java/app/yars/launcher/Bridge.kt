package app.yars.launcher

import android.Manifest
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.usage.NetworkStatsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import android.webkit.JavascriptInterface
import android.webkit.WebResourceResponse
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Everything the page asks of the phone. Methods run on a WebView binder thread; slow work goes to [io]. */
@Suppress("DEPRECATION")
class Bridge(private val act: MainActivity, @Suppress("unused") private val web: WebView) {

    private val pm: PackageManager = act.packageManager
    private val io = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val icons = ConcurrentHashMap<String, ByteArray>()
    private val prefs = act.getSharedPreferences("yars", Context.MODE_PRIVATE)

    @Volatile
    private var stepsNow = -1f
    private var stepListener: SensorEventListener? = null

    init {
        // tell the page when apps are installed, removed or updated
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                i.data?.schemeSpecificPart?.let { icons.remove(it) }
                act.js("window.onAppsChanged&&onAppsChanged()")
            }
        }
        if (Build.VERSION.SDK_INT >= 33) act.registerReceiver(r, f, Context.RECEIVER_EXPORTED) else act.registerReceiver(r, f)
    }

    // ---------------------------------------------------------------- apps

    @JavascriptInterface
    fun apps(): String {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val out = JSONArray()
        pm.queryIntentActivities(i, 0)
            .filter { it.activityInfo.packageName != act.packageName }
            .map { Triple(it.activityInfo.packageName, it.activityInfo.name, it.loadLabel(pm).toString()) }
            .distinctBy { it.first + "/" + it.second }
            .sortedBy { it.third.lowercase() }
            .forEach { out.put(JSONObject().put("pkg", it.first).put("cls", it.second).put("label", it.third)) }
        return out.toString()
    }

    fun iconResponse(pkg: String): WebResourceResponse? {
        val bytes = icons[pkg] ?: try {
            val d = pm.getApplicationIcon(pkg)
            val size = 168
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            d.setBounds(0, 0, size, size)
            d.draw(Canvas(bmp))
            val bo = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bo)
            bmp.recycle()
            bo.toByteArray().also { icons[pkg] = it }
        } catch (e: Exception) {
            return null
        }
        return WebResourceResponse("image/png", null, ByteArrayInputStream(bytes)).apply {
            responseHeaders = mapOf("Cache-Control" to "max-age=3600")
        }
    }

    @JavascriptInterface
    fun launch(pkg: String, cls: String) {
        main.post {
            try {
                val i = if (cls.isNotEmpty())
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(pkg, cls)
                else pm.getLaunchIntentForPackage(pkg)
                if (i != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    act.startActivity(i)
                }
            } catch (e: Exception) {
                try {
                    pm.getLaunchIntentForPackage(pkg)?.let { act.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                } catch (_: Exception) {
                }
            }
        }
    }

    @JavascriptInterface
    fun appInfo(pkg: String) = start(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))

    @JavascriptInterface
    fun uninstall(pkg: String) = start(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))

    @JavascriptInterface
    fun kill(pkg: String) {
        try {
            (act.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).killBackgroundProcesses(pkg)
        } catch (_: Exception) {
        }
    }

    @JavascriptInterface
    fun openUrl(url: String) = start(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    /** Sensible dock defaults: the phone's own dialer, messages, camera, browser and music/gallery apps. */
    @JavascriptInterface
    fun defaults(): String {
        val out = JSONArray()
        fun add(i: Intent) {
            try {
                val p = pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
                if (p != null && p != "android" && pm.getLaunchIntentForPackage(p) != null) {
                    var seen = false
                    for (k in 0 until out.length()) if (out.getString(k) == p) seen = true
                    if (!seen) out.put(p)
                }
            } catch (_: Exception) {
            }
        }
        add(Intent(Intent.ACTION_DIAL))
        try {
            Telephony.Sms.getDefaultSmsPackage(act)?.let { if (pm.getLaunchIntentForPackage(it) != null) out.put(it) }
        } catch (_: Exception) {
        }
        add(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
        add(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")))
        add(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC))
        add(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY))
        return out.toString()
    }

    // ---------------------------------------------------------------- phone state

    @JavascriptInterface
    fun stats(): String {
        val o = JSONObject()
        try {
            val b = act.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = b?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            o.put("bat", if (level >= 0 && scale > 0) level * 100 / scale else -1)
            o.put("temp", (b?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0)
            o.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            val bm = act.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            o.put("chargeLeft", if (Build.VERSION.SDK_INT >= 28) bm.computeChargeTimeRemaining() else -1L)
        } catch (_: Exception) {
        }
        try {
            val mi = ActivityManager.MemoryInfo()
            (act.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
            o.put("ramTotal", mi.totalMem).put("ramAvail", mi.availMem)
        } catch (_: Exception) {
        }
        try {
            val st = StatFs(Environment.getDataDirectory().path)
            o.put("stTotal", st.totalBytes).put("stFree", st.availableBytes)
        } catch (_: Exception) {
        }
        o.put("cpu", cpuLoad())
        return o.toString()
    }

    /** Apps can't read CPU usage since Android 8, so the core shows how hard the cores are clocked instead. */
    private fun cpuLoad(): Int {
        var sum = 0.0
        var n = 0
        for (i in 0 until 16) {
            val cur = readNum("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq") ?: continue
            val max = readNum("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq") ?: continue
            if (max > 0) {
                sum += cur / max; n++
            }
        }
        return if (n == 0) -1 else (sum / n * 100).roundToInt()
    }

    private fun readNum(p: String): Double? = try {
        File(p).readText().trim().toDouble()
    } catch (_: Exception) {
        null
    }

    @JavascriptInterface
    fun net(): String = "${TrafficStats.getTotalRxBytes()},${TrafficStats.getTotalTxBytes()},${SystemClock.elapsedRealtime()}"

    @JavascriptInterface
    fun online(): Boolean = try {
        val cm = act.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.activeNetwork != null
    } catch (_: Exception) {
        true
    }

    @JavascriptInterface
    fun ping() {
        io.execute {
            val t = System.nanoTime()
            val ms = try {
                Socket().use { it.connect(InetSocketAddress("1.1.1.1", 443), 2500) }
                ((System.nanoTime() - t) / 1_000_000).toInt()
            } catch (_: Exception) {
                -1
            }
            act.js("window.onPing&&onPing($ms)")
        }
    }

    // ---------------------------------------------------------------- running apps (usage access)

    private fun hasUsage(): Boolean = try {
        val ops = act.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= 29)
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), act.packageName)
        else ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), act.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    private fun homes(): Set<String> = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
        .map { it.activityInfo.packageName }.toSet()

    /** Apps used within the last [minutes], with how long ago and how long they were on screen. */
    @JavascriptInterface
    fun running(minutes: Int): String {
        if (!hasUsage()) return "null"
        val usm = act.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val ev = usm.queryEvents(now - minutes * 60_000L, now)
        val e = UsageEvents.Event()
        val last = HashMap<String, Long>()
        val fg = HashMap<String, Long>()
        val since = HashMap<String, Long>()
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e)
            val p = e.packageName ?: continue
            when (e.eventType) {
                1 -> { // resumed / moved to foreground
                    since[p] = e.timeStamp; last[p] = e.timeStamp
                }
                2, 23 -> { // paused, stopped
                    since.remove(p)?.let { fg[p] = (fg[p] ?: 0L) + (e.timeStamp - it) }
                    last[p] = e.timeStamp
                }
            }
        }
        since.forEach { (p, t) -> fg[p] = (fg[p] ?: 0L) + (now - t) }
        val skip = homes() + act.packageName
        val out = JSONArray()
        last.entries.sortedByDescending { it.value }.forEach { (p, t) ->
            if (p in skip || pm.getLaunchIntentForPackage(p) == null) return@forEach
            out.put(JSONObject().put("pkg", p).put("ago", now - t).put("fg", fg[p] ?: 0L).put("at", t))
        }
        return out.toString()
    }

    /** Most used apps over the last two weeks, for the default board. */
    @JavascriptInterface
    fun topApps(n: Int): String {
        val out = JSONArray()
        if (!hasUsage()) return out.toString()
        val usm = act.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val skip = homes() + act.packageName
        usm.queryAndAggregateUsageStats(now - 14 * 86_400_000L, now).values
            .filter { it.packageName !in skip && pm.getLaunchIntentForPackage(it.packageName) != null }
            .sortedByDescending { it.totalTimeInForeground }
            .take(n).forEach { out.put(it.packageName) }
        return out.toString()
    }

    @JavascriptInterface
    fun dataToday(): String {
        if (!hasUsage()) return "-1"
        val nsm = act.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
        val now = System.currentTimeMillis()
        val midnight = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        var sum = 0L
        for (type in intArrayOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)) {
            try {
                val b = nsm.querySummaryForDevice(type, null, midnight, now)
                sum += b.rxBytes + b.txBytes
            } catch (_: Exception) {
            }
        }
        return sum.toString()
    }

    // ---------------------------------------------------------------- weather & news

    private fun get(url: String): String? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 10000
        c.setRequestProperty("User-Agent", "yars-launcher/1.0 (Android)")
        c.instanceFollowRedirects = true
        c.inputStream.bufferedReader().use { it.readText() }.also { c.disconnect() }
    } catch (_: Exception) {
        null
    }

    @JavascriptInterface
    fun weather(unit: String, lat: String, lon: String) {
        val la = lat.toDoubleOrNull()
        val lo = lon.toDoubleOrNull()
        if (la != null && lo != null) {
            io.execute { fetchWeather(la, lo, unit) }
            return
        }
        if (act.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            act.js("window.onWeather&&onWeather(null,'noperm')")
            return
        }
        io.execute {
            val loc = lastLocation()
            if (loc != null) {
                fetchWeather(loc.latitude, loc.longitude, unit)
            } else if (Build.VERSION.SDK_INT >= 30) {
                try {
                    val lm = act.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                    val prov = lm.getProviders(true).let { p ->
                        when {
                            Build.VERSION.SDK_INT >= 31 && LocationManager.FUSED_PROVIDER in p -> LocationManager.FUSED_PROVIDER
                            LocationManager.NETWORK_PROVIDER in p -> LocationManager.NETWORK_PROVIDER
                            else -> p.firstOrNull()
                        }
                    }
                    if (prov == null) act.js("window.onWeather&&onWeather(null,'noloc')")
                    else lm.getCurrentLocation(prov, null, io) { l ->
                        if (l != null) fetchWeather(l.latitude, l.longitude, unit)
                        else act.js("window.onWeather&&onWeather(null,'noloc')")
                    }
                } catch (_: SecurityException) {
                    act.js("window.onWeather&&onWeather(null,'noperm')")
                } catch (_: Exception) {
                    act.js("window.onWeather&&onWeather(null,'noloc')")
                }
            } else act.js("window.onWeather&&onWeather(null,'noloc')")
        }
    }

    private fun lastLocation(): Location? = try {
        val lm = act.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
    } catch (_: SecurityException) {
        null
    }

    private fun fetchWeather(la: Double, lo: Double, unit: String) {
        val u = "https://api.open-meteo.com/v1/forecast?latitude=$la&longitude=$lo" +
            "&current=temperature_2m,weather_code,is_day&temperature_unit=" + (if (unit == "F") "fahrenheit" else "celsius")
        val txt = get(u)
        if (txt == null) {
            act.js("window.onWeather&&onWeather(null,'net')"); return
        }
        try {
            val c = JSONObject(txt).getJSONObject("current")
            val o = JSONObject().put("t", c.getDouble("temperature_2m")).put("code", c.getInt("weather_code")).put("day", c.optInt("is_day", 1))
            act.js("window.onWeather&&onWeather($o,'')")
        } catch (_: Exception) {
            act.js("window.onWeather&&onWeather(null,'net')")
        }
    }

    @JavascriptInterface
    fun news(url: String) {
        io.execute {
            val txt = get(url)
            val list = JSONArray()
            if (txt != null) try {
                val p = XmlPullParserFactory.newInstance().newPullParser()
                p.setInput(txt.reader())
                var inItem = false
                while (p.eventType != XmlPullParser.END_DOCUMENT && list.length() < 30) {
                    if (p.eventType == XmlPullParser.START_TAG) {
                        val n = p.name.lowercase()
                        if (n == "item" || n == "entry") inItem = true
                        else if (n == "title" && inItem) {
                            val t = p.nextText().trim()
                            if (t.isNotEmpty()) list.put(t)
                        }
                    } else if (p.eventType == XmlPullParser.END_TAG) {
                        val n = p.name.lowercase()
                        if (n == "item" || n == "entry") inItem = false
                    }
                    p.next()
                }
            } catch (_: Exception) {
            }
            act.js("window.onNews&&onNews($list)")
        }
    }

    // ---------------------------------------------------------------- media, calendar, steps

    private fun notifAccess(): Boolean =
        (Settings.Secure.getString(act.contentResolver, "enabled_notification_listeners") ?: "").contains(act.packageName)

    private fun controller(): MediaController? {
        if (!notifAccess()) return null
        return try {
            val msm = act.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val list = msm.getActiveSessions(ComponentName(act, MediaListener::class.java))
            list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    @JavascriptInterface
    fun media(): String {
        val c = controller() ?: return "null"
        val m = c.metadata
        val s = c.playbackState
        var pos = s?.position ?: 0L
        val playing = s != null && s.state == PlaybackState.STATE_PLAYING
        if (s != null && playing) pos += ((SystemClock.elapsedRealtime() - s.lastPositionUpdateTime) * s.playbackSpeed).toLong()
        return JSONObject()
            .put("title", m?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "")
            .put("artist", m?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "")
            .put("dur", m?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L)
            .put("pos", pos).put("playing", playing).put("pkg", c.packageName).toString()
    }

    @JavascriptInterface
    fun mediaCmd(cmd: String) {
        val c = controller() ?: return
        val t = c.transportControls
        when (cmd) {
            "toggle" -> if (c.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
            "next" -> t.skipToNext()
            "prev" -> t.skipToPrevious()
        }
    }

    @JavascriptInterface
    fun nextEvent(): String {
        if (act.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return "null"
        val now = System.currentTimeMillis()
        val b = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(b, now)
        ContentUris.appendId(b, now + 7 * 86_400_000L)
        try {
            act.contentResolver.query(
                b.build(),
                arrayOf(
                    CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
                    CalendarContract.Instances.EVENT_LOCATION, CalendarContract.Instances.ALL_DAY
                ),
                null, null, CalendarContract.Instances.BEGIN + " ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val end = c.getLong(2)
                    if (end < now || c.getInt(4) == 1) continue
                    return JSONObject().put("title", c.getString(0) ?: "").put("begin", c.getLong(1))
                        .put("end", end).put("loc", c.getString(3) ?: "").toString()
                }
            }
        } catch (_: Exception) {
        }
        return "{}"
    }

    @JavascriptInterface
    fun steps(): Int {
        if (Build.VERSION.SDK_INT >= 29 &&
            act.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED
        ) return -2
        if (stepListener == null) main.post { startSteps() }
        val v = stepsNow
        if (v < 0) return -1
        val today = LocalDate.now().toString()
        val base = prefs.getFloat("stepBase", -1f)
        if (prefs.getString("stepDay", "") != today || base < 0) prefs.edit().putString("stepDay", today).putFloat("stepBase", v).apply()
        else if (base > v) prefs.edit().putFloat("stepBase", 0f).apply() // phone restarted
        return (v - prefs.getFloat("stepBase", v)).toInt()
    }

    private fun startSteps() {
        if (stepListener != null) return
        val sm = act.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val s = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                stepsNow = e.values[0]
            }

            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        stepListener = l
        sm.registerListener(l, s, SensorManager.SENSOR_DELAY_NORMAL)
    }

    // ---------------------------------------------------------------- haptics, panels, permissions

    @JavascriptInterface
    fun vibrate(kind: String) {
        try {
            val v: Vibrator = if (Build.VERSION.SDK_INT >= 31)
                (act.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else act.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            val eff = when (kind) {
                "core" -> VibrationEffect.createWaveform(longArrayOf(0, 14, 45, 26, 45, 70), intArrayOf(0, 170, 0, 210, 0, 255), -1)
                "tick" -> if (Build.VERSION.SDK_INT >= 29) VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
                else VibrationEffect.createOneShot(10, 120)
                else -> VibrationEffect.createOneShot(18, 200)
            }
            v.vibrate(eff)
        } catch (_: Exception) {
        }
    }

    @JavascriptInterface
    fun notifications() {
        main.post {
            try {
                val sb = act.getSystemService("statusbar")
                Class.forName("android.app.StatusBarManager").getMethod("expandNotificationsPanel").invoke(sb)
            } catch (_: Exception) {
            }
        }
    }

    private fun granted(p: String) = act.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun isDefault(): Boolean =
        pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName == act.packageName

    @JavascriptInterface
    fun perms(): String = JSONObject()
        .put("home", isDefault())
        .put("usage", hasUsage())
        .put("location", granted(Manifest.permission.ACCESS_COARSE_LOCATION))
        .put("calendar", granted(Manifest.permission.READ_CALENDAR))
        .put("activity", Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACTIVITY_RECOGNITION))
        .put("notif", notifAccess())
        .toString()

    @JavascriptInterface
    fun request(which: String) {
        main.post {
            when (which) {
                "home" -> start(Intent(Settings.ACTION_HOME_SETTINGS))
                "usage" -> start(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                "notif" -> start(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                "location" -> ask(Manifest.permission.ACCESS_COARSE_LOCATION)
                "calendar" -> ask(Manifest.permission.READ_CALENDAR)
                "activity" -> if (Build.VERSION.SDK_INT >= 29) ask(Manifest.permission.ACTIVITY_RECOGNITION)
                "app" -> appInfo(act.packageName)
            }
        }
    }

    private fun ask(p: String) {
        if (granted(p)) return
        // after a permanent "deny" Android shows nothing, so open the app's own settings page instead
        if (prefs.getBoolean("asked_$p", false) && !act.shouldShowRequestPermissionRationale(p)) {
            appInfo(act.packageName); return
        }
        prefs.edit().putBoolean("asked_$p", true).apply()
        act.requestPermissions(arrayOf(p), 7)
    }

    private fun start(i: Intent) {
        main.post {
            try {
                act.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
        }
    }
}
