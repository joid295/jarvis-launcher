package com.david.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Calendar

class MainActivity : Activity() {

    companion object { @Volatile var visible = false }

    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                java.io.File(filesDir, "crash.txt").writeText(
                    java.util.Date().toString() + " v" + (try { packageManager.getPackageInfo(packageName, 0).versionName } catch (x: Exception) { "?" }) + "\n" + android.util.Log.getStackTraceString(e).take(3000))
            } catch (_: Exception) {}
            prev?.uncaughtException(t, e)
        }
        window.setDecorFitsSystemWindows(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility and
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#03080C"))
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.isVerticalScrollBarEnabled = false
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
        }
        web.webChromeClient = WebChromeClient()
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(Bridge(), "Jarvis")
        setContentView(web)
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { Updater.installIfReady(c) }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // Al pulsar Inicio: cerrar el cajón y volver arriba.
        if (intent?.categories?.contains(Intent.CATEGORY_HOME) == true) {
            js("window.onHome&&onHome()")
        }
    }

    private fun hideStatusBar() {
        window.insetsController?.let {
            it.hide(android.view.WindowInsets.Type.statusBars())
            it.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideStatusBar()
    }

    override fun onResume() {
        super.onResume()
        hideStatusBar()
        visible = true
        autoSetup()
        if (Actions.autoOn(this)) Actions.schedule(this)
        js("window.refreshAll&&refreshAll()")
        Updater.check(this, false) { js("window.renderStatus&&renderStatus()") }
        Updater.pendingConfirm?.let { Updater.pendingConfirm = null; try { startActivity(it) } catch (e: Exception) {} }
    }

    /** Noche 23:00 / día 6:00 quedan integrados solos: pide cada permiso (máx. 2 veces) y activa. */
    private fun autoSetup() {
        val p = getSharedPreferences("act", MODE_PRIVATE)
        if (p.getBoolean("autoOff", false)) return
        val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        var need = ""
        if (!am.canScheduleExactAlarms()) need = "alarm" else { val m = Actions.missing(this); if (m.isNotEmpty()) need = m }
        if (need.isEmpty() && !pm.isIgnoringBatteryOptimizations(packageName)) need = "batt"
        if (need.isEmpty()) { if (!Actions.autoOn(this)) Actions.setAuto(this, true); return }
        val n = p.getInt("ask_$need", 0)
        if (n >= 2) { if (need == "batt" && am.canScheduleExactAlarms() && Actions.missing(this).isEmpty() && !Actions.autoOn(this)) Actions.setAuto(this, true); return }
        p.edit().putInt("ask_$need", n + 1).apply()
        val msg = when (need) {
            "alarm" -> "Jarvis: activa «Alarmas y recordatorios» (para noche y día automáticos)"
            "write" -> "Jarvis: activa «Modificar ajustes del sistema» (brillo)"
            "dnd" -> "Jarvis: activa «No molestar» (para el modo noche)"
            else -> "Jarvis: elige «Permitir» para que el sistema no lo cierre"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        if (need == "batt") {
            try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
        } else Actions.openPermission(this, need)
    }

    override fun onStop() {
        super.onStop()
        visible = false
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Un launcher no se cierra con Atrás; solo cierra su cajón.
        js("window.onBack&&onBack()")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        js("window.refreshAll&&refreshAll()")
    }

    private fun js(code: String) { runOnUiThread { web.evaluateJavascript(code, null) } }

    private val iconCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    inner class Bridge {

        @JavascriptInterface
        fun info(): String {
            val o = JSONObject()
            val st = StatFs(Environment.getDataDirectory().path)
            o.put("storageTotal", st.blockCountLong * st.blockSizeLong)
            o.put("storageFree", st.availableBytes)
            val mi = ActivityManager.MemoryInfo()
            (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
            o.put("ramTotal", mi.totalMem)
            o.put("ramAvail", mi.availMem)
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            o.put("net", when {
                caps == null -> "none"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                else -> "other"
            })
            val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            o.put("finePerm", fine)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && fine) try {
                @Suppress("DEPRECATION")
                val ss = (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo?.ssid ?: ""
                val clean = ss.trim('"')
                if (clean.isNotEmpty() && clean != "<unknown ssid>") o.put("ssid", clean)
            } catch (e: Exception) {}
            try {
                val tm = getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
                val op = tm.networkOperatorName
                if (!op.isNullOrBlank()) o.put("carrier", op)
            } catch (e: Exception) {}
            val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            o.put("battery", if (level >= 0) level * 100 / scale else -1)
            val st2 = b?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            o.put("charging", st2 == BatteryManager.BATTERY_STATUS_CHARGING || st2 == BatteryManager.BATTERY_STATUS_FULL)
            return o.toString()
        }

        @JavascriptInterface
        fun hasPkg(pkg: String): Boolean = try { packageManager.getPackageInfo(pkg, 0); true } catch (e: Exception) { false }

        @JavascriptInterface
        fun location(): String {
            val o = JSONObject()
            val ok = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            o.put("perm", ok)
            if (ok) try {
                val lm = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
                var best: android.location.Location? = null
                for (pr in lm.getProviders(true)) {
                    val l = lm.getLastKnownLocation(pr) ?: continue
                    if (best == null || l.time > best!!.time) best = l
                }
                if (best != null) { o.put("lat", best!!.latitude); o.put("lon", best!!.longitude) }
            } catch (e: Exception) {}
            return o.toString()
        }

        @JavascriptInterface
        fun requestLocation() {
            runOnUiThread { requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 7) }
        }

        @JavascriptInterface
        fun notifs(): String {
            val o = JSONObject()
            val en = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
            val perm = en.contains(packageName)
            o.put("perm", perm)
            o.put("count", if (perm) NotifService.count() else -1)
            return o.toString()
        }

        @JavascriptInterface
        fun requestNotifs() {
            runOnUiThread { try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (e: Exception) {} }
        }

        @JavascriptInterface
        fun checkUpdate() {
            runOnUiThread {
                Toast.makeText(this@MainActivity, "Buscando actualización…", Toast.LENGTH_SHORT).show()
                Updater.check(this@MainActivity, true) { js("window.renderStatus&&renderStatus()") }
            }
        }

        @JavascriptInterface
        fun updateState(): String = Updater.state(this@MainActivity)

        @JavascriptInterface
        fun installUpdate() { runOnUiThread { Updater.installNow(this@MainActivity) } }

        @JavascriptInterface
        fun version(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (e: Exception) { "" }

        private var torchOn = false
        @JavascriptInterface
        fun torch(): Boolean {
            return try {
                val cm = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                val id = cm.cameraIdList.firstOrNull {
                    cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: return false
                torchOn = !torchOn
                cm.setTorchMode(id, torchOn)
                torchOn
            } catch (e: Exception) { torchOn = false; false }
        }

        @JavascriptInterface
        fun settings() {
            try { startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
        }

        private fun activeMedia(): android.media.session.MediaController? = try {
            val m = getSystemService(Context.MEDIA_SESSION_SERVICE) as android.media.session.MediaSessionManager
            val l = m.getActiveSessions(android.content.ComponentName(this@MainActivity, NotifService::class.java))
            l.firstOrNull { it.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING } ?: l.firstOrNull()
        } catch (e: Exception) { null }

        @JavascriptInterface
        fun media(): String {
            val o = JSONObject()
            val c = activeMedia()
            if (c == null) { o.put("active", false); return o.toString() }
            val md = c.metadata
            o.put("active", true)
            o.put("title", md?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) ?: "")
            o.put("artist", md?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST) ?: "")
            o.put("playing", c.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING)
            return o.toString()
        }

        @JavascriptInterface
        fun mediaToggle() {
            val c = activeMedia() ?: return
            if (c.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING) c.transportControls.pause()
            else c.transportControls.play()
        }

        @JavascriptInterface
        fun navInset(): Int = try {
            window.decorView.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.navigationBars())?.bottom ?: 0
        } catch (e: Exception) { 0 }

        @JavascriptInterface
        fun appInfo(pkg: String) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + pkg)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {}
        }

        @JavascriptInterface
        fun noche(): String {
            val m = Actions.missing(this@MainActivity)
            if (m.isNotEmpty()) { runOnUiThread { Actions.openPermission(this@MainActivity, m) }; return "perm:" + m }
            return if (Actions.noche(this@MainActivity)) "ok" else "fail"
        }

        @JavascriptInterface
        fun dia(): String {
            val m = Actions.missing(this@MainActivity)
            if (m.isNotEmpty()) { runOnUiThread { Actions.openPermission(this@MainActivity, m) }; return "perm:" + m }
            return if (Actions.dia(this@MainActivity)) "ok" else "fail"
        }

        @JavascriptInterface
        fun isNight(): Boolean = Actions.isNight(this@MainActivity)

        @JavascriptInterface
        fun nocheAuto(): String {
            val a = this@MainActivity.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            if (!Actions.autoOn(this@MainActivity)) {
                if (!a.canScheduleExactAlarms()) { runOnUiThread { Actions.openPermission(this@MainActivity, "alarm") }; return "perm:alarm" }
                Actions.setAuto(this@MainActivity, true); return "on"
            }
            Actions.setAuto(this@MainActivity, false); return "off"
        }

        @JavascriptInterface
        fun nocheAutoState(): Boolean = Actions.autoOn(this@MainActivity)

        @JavascriptInterface
        fun lastCrash(): String = try { java.io.File(filesDir, "crash.txt").takeIf { it.exists() }?.readText() ?: "" } catch (e: Exception) { "" }

        @JavascriptInterface
        fun clearCrash() { try { java.io.File(filesDir, "crash.txt").delete() } catch (e: Exception) {} }

        @JavascriptInterface
        fun logJs(msg: String) {
            try { java.io.File(filesDir, "crash.txt").writeText(java.util.Date().toString() + " JS\n" + msg.take(2000)) } catch (e: Exception) {}
        }

        @JavascriptInterface
        fun nextEvent(): String {
            val o = JSONObject()
            if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
                o.put("perm", false); return o.toString()
            }
            o.put("perm", true)
            try {
                val now = System.currentTimeMillis()
                val endRange = now + 14L * 24 * 3600 * 1000
                val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
                    android.content.ContentUris.appendId(it, now)
                    android.content.ContentUris.appendId(it, endRange)
                }.build()
                val cur = contentResolver.query(
                    uri,
                    arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY),
                    null, null, CalendarContract.Instances.BEGIN + " ASC"
                )
                val endOfToday = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59); set(Calendar.SECOND, 59)
                }.timeInMillis
                var today = 0
                var first: JSONObject? = null
                cur?.use {
                    while (it.moveToNext()) {
                        val begin = it.getLong(1); val end = it.getLong(2)
                        if (end < now) continue
                        if (begin <= endOfToday) today++
                        if (first == null) {
                            first = JSONObject().put("title", it.getString(0) ?: "").put("begin", begin).put("allDay", it.getInt(3) == 1)
                        }
                    }
                }
                o.put("today", today)
                if (first != null) o.put("event", first)
            } catch (e: Exception) { o.put("error", e.message ?: "error") }
            return o.toString()
        }

        @JavascriptInterface
        fun requestCalendar() {
            runOnUiThread { requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), 1) }
        }

        @JavascriptInterface
        fun usageOk(): Boolean {
            val ao = getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
            val m = if (android.os.Build.VERSION.SDK_INT >= 29) ao.unsafeCheckOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
                    else @Suppress("DEPRECATION") ao.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName)
            return m == android.app.AppOpsManager.MODE_ALLOWED
        }

        @JavascriptInterface
        fun requestUsage() {
            runOnUiThread {
                try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (e: Exception) { try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }
            }
        }

        /** Minutos de uso en primer plano de las apps dadas, lunes a domingo de esta semana (JSON de 7 números). */
        @JavascriptInterface
        fun usageWeek(pkgs: String): String {
            if (!usageOk()) return "\"perm\""
            val set = pkgs.split(",").filter { it.isNotEmpty() }.toSet()
            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
                add(java.util.Calendar.DAY_OF_YEAR, -((get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7))
            }
            val start = cal.timeInMillis; val now = System.currentTimeMillis(); val day = 86400000L
            val ms = LongArray(7)
            fun add(a: Long, b: Long) {
                var f = a
                while (f < b) {
                    val i = ((f - start) / day).toInt(); if (i !in 0..6) break
                    val e = minOf(b, start + (i + 1) * day); ms[i] += e - f; f = e
                }
            }
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            val ev = usm.queryEvents(start, now); val e = android.app.usage.UsageEvents.Event()
            val open = HashMap<String, Long>()
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                if (e.packageName !in set) continue
                when (e.eventType) {
                    android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED -> if (!open.containsKey(e.packageName)) open[e.packageName] = e.timeStamp
                    android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED -> open.remove(e.packageName)?.let { add(it, e.timeStamp) }
                }
            }
            open.values.forEach { add(it, now) }
            return JSONArray(ms.map { (it / 60000).toInt() }).toString()
        }

        @JavascriptInterface
        fun apps(): String {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val arr = JSONArray()
            packageManager.queryIntentActivities(i, 0)
                .filter { it.activityInfo.packageName != packageName }
                .map { Pair(it.loadLabel(packageManager).toString(), it.activityInfo.packageName) }
                .sortedBy { it.first.lowercase() }
                .forEach { arr.put(JSONObject().put("name", it.first).put("pkg", it.second)) }
            return arr.toString()
        }

        @JavascriptInterface
        fun icon(pkg: String): String {
            iconCache[pkg]?.let { return it }
            return try {
                val d = packageManager.getApplicationIcon(pkg)
                val s = 96
                val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                d.setBounds(0, 0, s, s); d.draw(c)
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                val r = "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                iconCache[pkg] = r
                r
            } catch (e: Exception) { "" }
        }

        @JavascriptInterface
        fun launch(pkg: String): Boolean {
            val it = packageManager.getLaunchIntentForPackage(pkg) ?: return false
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(it); return true
        }

        @JavascriptInterface
        fun launchDock(id: String): Boolean {
            val candidates = when (id) {
                "phone" -> listOf("com.truecaller")
                "tiktok" -> listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill")
                "notes" -> listOf("com.hihonor.notepad", "com.hihonor.notes", "com.example.android.notepad", "com.google.android.keep")
                else -> emptyList()
            }
            for (p in candidates) if (launch(p)) return true
            if (id == "camera") {
                return try {
                    startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
                } catch (e: Exception) { false }
            }
            return false
        }

        @JavascriptInterface
        fun assistant() {
            try {
                startActivity(Intent(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                if (!launch("com.anthropic.claude")) toast("No encuentro el asistente")
            }
        }

        @JavascriptInterface
        fun macro(name: String) {
            if (name.equals("NOCHE", true)) return
            // Avisa a MacroDroid: en la macro, disparador "Intent recibido" con la acción com.david.jarvis.<NOMBRE>
            val action = "com.david.jarvis." + name.uppercase()
            sendBroadcast(Intent(action))
            toast("Ejecutando " + name.lowercase())
        }

        @JavascriptInterface
        fun homeSettings() {
            try { startActivity(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (e: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }

        @JavascriptInterface
        fun toast(msg: String) { runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() } }
    }
}
