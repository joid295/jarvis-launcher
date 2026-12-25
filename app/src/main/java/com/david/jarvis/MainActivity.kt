package com.david.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.media.AudioManager
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.widget.FrameLayout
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
    private lateinit var root: FrameLayout
    private lateinit var widgetHost: AppWidgetHost
    private var widgetView: AppWidgetHostView? = null
    private var pendingWidgetProvider: AppWidgetProviderInfo? = null
    private var lastWidgetRect: JSONObject? = null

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

        // Para que la lectura de qué suena (MediaSession) no muera en segundo plano: si Jarvis
        // no está exenta de la optimización de batería, pide el permiso cada vez que se abre
        // (no solo tras actualizar). Si ya está concedido, isIgnoringBatteryOptimizations()
        // devuelve true y esto no hace nada ni interrumpe.
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
            }
        } catch (_: Exception) {}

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
        root = FrameLayout(this)
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        widgetHost = AppWidgetHost(this, 1024)
        try {
            val sp = getSharedPreferences("jarvis", MODE_PRIVATE)
            if (!sp.getBoolean("namidaWidgetCleanV1", false)) {
                // primer intento tenía un widget mal colocado/posiblemente duplicado: empezar limpio una vez
                try { widgetHost.deleteHost() } catch (_: Exception) {}
                sp.edit().remove("namidaWidgetId").putBoolean("namidaWidgetCleanV1", true).apply()
            } else {
                val saved = sp.getInt("namidaWidgetId", -1)
                if (saved != -1) {
                    val info = (getSystemService(Context.APPWIDGET_SERVICE) as AppWidgetManager).getAppWidgetInfo(saved)
                    if (info != null) attachWidget(saved, info) else sp.edit().remove("namidaWidgetId").apply()
                }
            }
        } catch (_: Exception) {}
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { Updater.installIfReady(c) }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
        web.loadUrl("file:///android_asset/index.html")
        web.postDelayed({ initTts() }, 2500)
        web.postDelayed({ batteryWatch(); watchWifi(); onWifiChanged() }, 3500)
        web.postDelayed({ preloadIcons() }, 800)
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

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) { iconCache.clear(); try { web.freeMemory() } catch (_: Exception) {} }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideStatusBar()
    }

    override fun onPause() {
        super.onPause()
        resumedNow = false
        stopListen()
        try { widgetHost.stopListening() } catch (_: Exception) {}
    }

    override fun onStop() {
        super.onStop()
        visible = false
        web.postDelayed({ if (!visible) try { web.onPause(); web.pauseTimers() } catch (_: Exception) {} }, 60000)
    }

    override fun onResume() {
        super.onResume()
        hideStatusBar()
        visible = true; resumedNow = true
        try { web.onResume(); web.resumeTimers() } catch (_: Exception) {}
        try { widgetHost.startListening() } catch (_: Exception) {}
        web.postDelayed({
            if (!visible) return@postDelayed
            autoSetup()
            if (Actions.autoOn(this)) Actions.schedule(this)
            Updater.check(this, false) { js("window.renderStatus&&renderStatus()") }
        }, 1500)
        if (permRun) schedulePerm(900)
        js("window.refreshAll&&window.__ready&&refreshAll()")
        Updater.pendingConfirm?.let { Updater.pendingConfirm = null; try { startActivity(it) } catch (e: Exception) {} }
    }

    // ---------- asistente de permisos: tras cada actualización los muestra todos juntos ----------
    private class PI(val id: String, val name: String, val why: String, val ok: Boolean, val rt: Boolean = false, val perm: String = "")
    private var permRun = false
    private var permRtAsked = false
    private val permAsked = HashSet<String>()
    private var permR: Runnable? = null
    private fun curVer() = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (e: Exception) { "" }

    private fun permItems(): List<PI> {
        fun g(x: String) = checkSelfPermission(x) == PackageManager.PERMISSION_GRANTED
        val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val l = ArrayList<PI>()
        l.add(PI("mic", "Micrófono", "Para escucharte", g(Manifest.permission.RECORD_AUDIO), true, Manifest.permission.RECORD_AUDIO))
        l.add(PI("contacts", "Contactos", "Llamadas y mensajes por nombre", g(Manifest.permission.READ_CONTACTS), true, Manifest.permission.READ_CONTACTS))
        l.add(PI("call", "Llamadas", "Llamar tras tu «sí»", g(Manifest.permission.CALL_PHONE), true, Manifest.permission.CALL_PHONE))
        l.add(PI("cal", "Calendario", "Tus eventos y entregas", g(Manifest.permission.READ_CALENDAR), true, Manifest.permission.READ_CALENDAR))
        l.add(PI("loc", "Ubicación", "Solo para leer el nombre del wifi", g(Manifest.permission.ACCESS_FINE_LOCATION), true, Manifest.permission.ACCESS_FINE_LOCATION))
        if (Build.VERSION.SDK_INT >= 33) l.add(PI("notif", "Avisos de Jarvis", "Batería baja y recordatorios", g("android.permission.POST_NOTIFICATIONS"), true, "android.permission.POST_NOTIFICATIONS"))
        l.add(PI("alarm", "Alarmas y recordatorios", "Modo noche y día automáticos", am.canScheduleExactAlarms()))
        l.add(PI("write", "Modificar ajustes del sistema", "Brillo", Settings.System.canWrite(this)))
        l.add(PI("dnd", "No molestar", "Modo noche, enfoque y perfiles", nm.isNotificationPolicyAccessGranted))
        l.add(PI("batt", "Sin ahorro de batería", "Que Honor no cierre a Jarvis", pm.isIgnoringBatteryOptimizations(packageName)))
        l.add(PI("overlay", "Mostrar sobre otras apps", "Reabrirse tras actualizar", Settings.canDrawOverlays(this)))
        l.add(PI("usage", "Acceso de uso", "Rachas de hábitos", Bridge().usageOk()))
        l.add(PI("notifl", "Acceso a avisos", "Contadores en los íconos (sin leer mensajes)", (Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains(packageName)))
        return l
    }

    private fun showPerms() {
        val arr = JSONArray(); permItems().forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("why", it.why).put("ok", it.ok)) }
        js("window.showPerms&&showPerms(${q(arr.toString())},${permRun})")
    }

    private fun schedulePerm(ms: Long) { permR?.let { web.removeCallbacks(it) }; permR = Runnable { permNext() }; web.postDelayed(permR!!, ms) }

    private fun openSpecial(id: String) {
        val u = Uri.parse("package:$packageName")
        val i = when (id) {
            "batt" -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, u)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, u)
            "usage" -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, u)
            "notifl" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "access" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            else -> { Actions.openPermission(this, id); return }
        }
        try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { try { if (id == "usage") startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }
    }

    private fun permNext() {
        val items = permItems()
        if (items.all { it.ok }) { permRun = false; js("window.hidePerms&&hidePerms()"); Toast.makeText(this, "Jarvis: todos los permisos listos", Toast.LENGTH_SHORT).show(); autoSetup(); return }
        permRun = true
        val rt = items.filter { !it.ok && it.rt }
        if (rt.isNotEmpty() && !permRtAsked) { permRtAsked = true; showPerms(); requestPermissions(rt.map { it.perm }.toTypedArray(), 20); return }
        val sp = items.firstOrNull { !it.ok && !it.rt && it.id !in permAsked }
        if (sp == null) { permRun = false; showPerms(); return }
        permAsked.add(sp.id); showPerms()
        Toast.makeText(this, "Jarvis: activa «${sp.name}»", Toast.LENGTH_LONG).show()
        openSpecial(sp.id)
    }

    /** Automatiza noche/día cuando lo base está listo y, si falta algo, muestra el asistente una vez por versión. */
    private fun autoSetup() {
        val p = getSharedPreferences("act", MODE_PRIVATE)
        val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        if (!p.getBoolean("autoOff", false) && am.canScheduleExactAlarms() && Actions.missing(this).isEmpty() && !Actions.autoOn(this)) Actions.setAuto(this, true)
        val miss = permItems().any { !it.ok }
        if (!miss) { js("window.hidePerms&&hidePerms()"); return }
        if (permRun) return
        if (p.getString("permsDismiss", "") == curVer()) return
        showPerms()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 20) schedulePerm(400)
        if (requestCode == 9 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) web.postDelayed({ startListen() }, 500)
        js("window.refreshAll&&refreshAll()")
    }


    // ---------- voz y órdenes ----------
    private var recognizer: android.speech.SpeechRecognizer? = null


    private fun dockCandidates(id: String) = when (id) {
        "phone" -> listOf("com.truecaller")
        "tiktok" -> listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill")
        "notes" -> listOf("com.hihonor.notepad", "com.hihonor.notes", "com.example.android.notepad", "com.google.android.keep")
        else -> emptyList()
    }

    private fun bp() = getSharedPreferences("brain", MODE_PRIVATE)

    /** Namida es la única app de música de David; el play de Panel 2 y la cadena "gym" le
     *  hablan siempre a ella directamente (no a "lo último que sonó", que podía terminar
     *  siendo TikTok o YouTube si tenían su propia sesión de medios activa). */
    private val NAMIDA_PKG = "com.msob7y.namida"

    /** Modo enfoque: No molestar solo alarmas + volumen 0; al terminar se restaura lo anterior. */
    private fun setFocus(on: Boolean): String {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) { Actions.openPermission(this, "dnd"); return "Falta el permiso de No molestar" }
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val p = bp()
        if (on) {
            if (!p.getBoolean("focusOn", false)) p.edit().putInt("fFilter", nm.currentInterruptionFilter).putInt("fVol", am.getStreamVolume(AudioManager.STREAM_MUSIC)).apply()
            nm.setInterruptionFilter(android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS); am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            p.edit().putBoolean("focusOn", true).putLong("focusSince", System.currentTimeMillis()).apply()
            return "Enfoque activado. Sin interrupciones"
        }
        nm.setInterruptionFilter(p.getInt("fFilter", android.app.NotificationManager.INTERRUPTION_FILTER_ALL)); am.setStreamVolume(AudioManager.STREAM_MUSIC, p.getInt("fVol", 5), 0)
        p.edit().putBoolean("focusOn", false).apply()
        return "Enfoque terminado"
    }


    // ---------- rutinas, repaso, perfiles por wifi, modo prestado, batería ----------
    private var askTtl = 45000L
    private var askRaw = false
    private var lowAlerted = false
    private var battSaveOn = false
    private var lastSsid: String? = ""

    private fun nextAlarmText(): String {
        val a = (getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).nextAlarmClock ?: return "No tienes alarma puesta"
        return "Tu próxima alarma es " + java.text.SimpleDateFormat("EEEE 'a las' HH:mm", java.util.Locale("es")).format(java.util.Date(a.triggerTime))
    }
    private fun nextEventText(): String = try {
        val o = JSONObject(Bridge().nextEvent())
        if (!o.optBoolean("perm") || !o.has("event")) "" else {
            val e = o.getJSONObject("event")
            val h = if (e.optBoolean("allDay")) "todo el día" else java.text.SimpleDateFormat("EEEE d 'a las' HH:mm", java.util.Locale("es")).format(java.util.Date(e.getLong("begin")))
            "Próximo evento: " + e.getString("title") + ", " + h
        }
    } catch (e: Exception) { "" }
    private fun batteryPct(): Int {
        val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)); val l = b?.getIntExtra("level", -1) ?: -1; val sc = b?.getIntExtra("scale", 100) ?: 100
        return if (l < 0) -1 else l * 100 / sc
    }
    private fun daySummary(): String {
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val g = if (h < 12) "Buenos días, David" else if (h < 19) "Buenas tardes, David" else "Buenas noches, David"
        val n = NotifService.count()
        return listOf(g, if (n > 0) "$n avisos pendientes" else "", nextEventText(), nextAlarmText(), batteryPct().let { if (it in 0..100) "Batería al $it por ciento" else "" }).filter { it.isNotEmpty() }.joinToString(". ")
    }
    private fun notesPkg() = dockCandidates("notes").firstOrNull { packageManager.getLaunchIntentForPackage(it) != null }

    /** Una frase, varias acciones. */
    private fun chain(kind: String): String {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        return when (kind) {
            "estudiar" -> {
                val r = setFocus(true); val pk = notesPkg()
                if (pk != null && r.startsWith("Enfoque")) web.postDelayed({ launchPkg(pk) }, 2800)
                r + (if (pk != null) ". Abro tus apuntes" else "") + ". La racha cuenta sola con tus apps de estudio. " + nextEventText()
            }
            "gym" -> {
                am.ringerMode = AudioManager.RINGER_MODE_NORMAL
                if (nm.isNotificationPolicyAccessGranted) nm.setInterruptionFilter(android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                web.postDelayed({ resumeKnownMusic() }, 2200)
                "Gimnasio: solo llamadas importantes y retomo tu música. La racha cuenta sola con tu app de gimnasio"
            }
            "salgo" -> {
                am.ringerMode = AudioManager.RINGER_MODE_NORMAL
                if (bp().getBoolean("focusOn", false)) setFocus(false)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * 0.5).toInt(), 0)
                "Volumen arriba y sin enfoque. " + nextEventText().ifEmpty { "Que te vaya bien" }
            }
            else -> ""
        }
    }

    /** Manda un play/pause de botón de medios directo a [pkg], sin abrirla. Solo funciona si
     *  esa app declaró su propio receptor para MEDIA_BUTTON (ej. Namida, por su librería
     *  audio_service) -no todas lo hacen-; si no existe tal receptor, no manda nada y avisa. */
    private fun sendMediaButtonTo(pkg: String): Boolean {
        return try {
            val probe = Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg)
            if (packageManager.queryBroadcastReceivers(probe, 0).isEmpty()) return false
            val kc = android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            sendBroadcast(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg)
                .putExtra(Intent.EXTRA_KEY_EVENT, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, kc)))
            sendBroadcast(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg)
                .putExtra(Intent.EXTRA_KEY_EVENT, android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, kc)))
            true
        } catch (_: Exception) { false }
    }

    private var namidaBrowser: android.support.v4.media.MediaBrowserCompat? = null

    /** Namida solo declara en su manifest un MediaBrowserService (para que otras apps listen su
     *  música), no un servicio que el botón de medios pueda arrancar en frío -confirmado leyendo
     *  el manifest real de Namida y el código de audio_service: su MediaButtonReceiver reenvía a
     *  una sesión YA viva, o si no hay ninguna, busca un <service> con intent-filter de
     *  MEDIA_BUTTON para arrancarlo, y Namida no declara ese segundo-. Por eso sendMediaButtonTo
     *  "funcionaba" (el receptor existe) pero no sonaba nada cuando Namida estaba fría.
     *  Este sí es el mecanismo correcto: conectarse como MediaBrowser a su servicio -eso arranca
     *  el proceso de Namida en segundo plano, sin abrir su pantalla- y, una vez conectado, mandar
     *  play por el MediaController real de esa sesión. */
    private fun connectAndPlayNamida() {
        try {
            // Importante: NUNCA reutilizar una conexión vieja. Si Namida se cerró o Android la
            // mató de fondo (ej. tras una llamada larga), la conexión anterior queda muerta pero
            // isConnected puede seguir reportando true -eso causaba el botón sin efecto real y la
            // sesión fantasma sin álbum/estado-. Por eso siempre se desconecta la anterior (si
            // existe) y se pide una conexión nueva, cada vez que se toca play.
            try { namidaBrowser?.disconnect() } catch (_: Exception) {}
            namidaBrowser = null
            val cn = android.content.ComponentName(NAMIDA_PKG, "com.ryanheise.audioservice.AudioService")
            val cb = object : android.support.v4.media.MediaBrowserCompat.ConnectionCallback() {
                override fun onConnected() {
                    val b = namidaBrowser ?: return
                    try {
                        val mc = android.support.v4.media.session.MediaControllerCompat(this@MainActivity, b.sessionToken)
                        mc.transportControls.play()
                        // Namida en frío a veces ya expone su sesión -con los datos de la última
                        // canción- antes de que su motor de audio esté listo para aceptar play();
                        // el primer intento puede quedar en pausa y en silencio, sin dar error.
                        // Por eso se revisa una vez, 900ms después, y si de verdad no quedó
                        // sonando se reintenta -solo una vez, para no encubrir un fallo real-.
                        web.postDelayed({
                            try {
                                if (mc.playbackState?.state != android.support.v4.media.session.PlaybackStateCompat.STATE_PLAYING)
                                    mc.transportControls.play()
                            } catch (_: Exception) {}
                        }, 900)
                    } catch (_: Exception) {}
                }
                override fun onConnectionSuspended() { namidaBrowser = null }
                override fun onConnectionFailed() {
                    namidaBrowser = null
                    // Último recurso real: si ni conectarse al servicio funcionó, abrir Namida.
                    val i = packageManager.getLaunchIntentForPackage(NAMIDA_PKG)
                    if (i != null) try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                }
            }
            val br = android.support.v4.media.MediaBrowserCompat(this, cn, cb, null)
            namidaBrowser = br
            br.connect()
        } catch (_: Exception) {}
    }

    /** Intenta retomar Namida, sin abrirla: manda el botón de medios por si ya hay una sesión
     *  dormida (barato, no hace daño) y, de todas formas, se conecta a su MediaBrowserService
     *  -el mecanismo que sí funciona con Namida fría, ver connectAndPlayNamida()-. Apunta
     *  siempre a Namida (NAMIDA_PKG), nunca a "lo último que sonó" -eso podía ser TikTok o
     *  YouTube-. Usado por el botón de play de Panel 2 y por la cadena "gym". */
    private fun resumeKnownMusic(): String {
        sendMediaButtonTo(NAMIDA_PKG)
        connectAndPlayNamida()
        return "ok"
    }

    // ---- recordatorios por voz ----
    private fun remind(t: String, raw: String): String {
        val body0 = t.replace(Regex("^(recuerdame|recordame|avisame)\\s+(que\\s+)?"), "")
        val m = Regex("\\ba las?\\s+(\\d{1,2})(?::(\\d{2}))?(\\s+y\\s+(media|cuarto))?").find(body0)
        val msg = (if (m != null) body0.substring(0, m.range.first) else body0).trim().replaceFirstChar { it.uppercase() }
        if (msg.isEmpty()) return "¿Qué te recuerdo?"
        if (m == null) { addIdea("Recordar: $msg"); return "No dijiste hora; lo guardé como idea" }
        var h = m.groupValues[1].toInt(); var mi = m.groupValues[2].toIntOrNull() ?: 0
        if (m.groupValues[4] == "media") mi = 30 else if (m.groupValues[4] == "cuarto") mi = 15
        if (Regex("tarde|noche").containsMatchIn(body0) && h < 12) h += 12
        if (h > 23) return "Hora inválida"
        startActivity(Intent(android.provider.AlarmClock.ACTION_SET_ALARM).putExtra(android.provider.AlarmClock.EXTRA_HOUR, h).putExtra(android.provider.AlarmClock.EXTRA_MINUTES, mi)
            .putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, msg).putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "Te aviso a las %d:%02d: %s".format(h, mi, msg)
    }

    // ---- repaso oral con Gemini ----
    private fun gemOnce(key: String, system: String, user: String): String {
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", user)))))
            .put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put("thinkingBudget", 0)).put("maxOutputTokens", 220))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
        for (model in gModels()) {
            try {
                val c = java.net.URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.connectTimeout = 8000; c.readTimeout = 20000; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-goog-api-key", key)
                c.outputStream.use { it.write(gemBody(body, model).toString().toByteArray()) }
                if (c.responseCode == 200) {
                    val parts = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                    val sb = StringBuilder(); for (i in 0 until parts.length()) sb.append(parts.getJSONObject(i).optString("text"))
                    val a = sb.toString().replace(Regex("[*_#`]"), "").trim(); if (a.isNotEmpty()) return a
                }
            } catch (_: Exception) {}
        }
        return ""
    }
    private fun quiz(topic: String): String {
        val key = bp().getString("gk", "") ?: ""
        if (key.isEmpty()) { runOnUiThread { keyDialog() }; return "Para repasar necesito tu clave de Gemini" }
        js("window.onThink&&onThink('')")
        quizStep(key, topic, "", "")
        return "__QUIET__"
    }
    private fun quizStep(key: String, topic: String, lastQ: String, lastA: String) {
        Thread {
            val sys = "Eres un tutor oral de Odontología (UNIANDES, Ecuador). Tema: $topic. Español, sin markdown, se leerá en voz alta. " +
                if (lastQ.isEmpty()) "Haz UNA pregunta corta (máximo 25 palabras) sobre lo que más suelen preguntar en exámenes. No des la respuesta."
                else "El estudiante respondió. Di en una frase si está correcto, incorrecto o incompleto, da la respuesta ideal en máximo 25 palabras y luego haz UNA pregunta nueva y distinta (máximo 25 palabras)."
            val r = gemOnce(key, sys, if (lastQ.isEmpty()) "Empieza." else "Pregunta: $lastQ\nRespuesta del estudiante: $lastA")
            if (r.isEmpty()) { deliver(lastA.ifEmpty { "Repaso de $topic" }, "No pude contactar a Gemini"); return@Thread }
            val nq = r.substringAfterLast(". ", r)
            askState = { a ->
                if (Regex("\\b(terminar|termina|basta|salir|ya no|detente|suficiente|paremos)\\b").containsMatchIn(norm(a))) "Listo, repaso terminado"
                else { quizStep(key, topic, nq, a); "__QUIET__" }
            }
            askAt = System.currentTimeMillis(); askTtl = 150000L; askRaw = true; followUp = true
            deliver(lastA.ifEmpty { "Repaso de $topic" }, r)
        }.start()
    }

    // ---- perfiles por wifi ----
    private fun wifiSsid(): String? {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        @Suppress("DEPRECATION")
        val s = (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo?.ssid?.trim('"') ?: return null
        return if (s.isEmpty() || s == "<unknown ssid>") null else s
    }
    private fun learnWifi(profile: String): String {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 14); return "Permite la ubicación: solo la uso para leer el nombre del wifi. Luego repite la orden"
        }
        val s = wifiSsid() ?: return "No veo un wifi conectado, o tiene la ubicación apagada"
        val m = JSONObject(bp().getString("wifis", "{}") ?: "{}"); m.put(s, profile); bp().edit().putString("wifis", m.toString()).apply()
        lastSsid = ""; onWifiChanged()
        return "Guardado: «$s» es $profile"
    }
    private fun onWifiChanged() {
        val s = wifiSsid(); if (s == lastSsid) return
        val prev = lastSsid; lastSsid = s
        val m = JSONObject(bp().getString("wifis", "{}") ?: "{}")
        val newP = if (s != null && m.has(s)) m.getString(s) else ""
        val oldP = if (prev != null && m.has(prev)) m.getString(prev) else ""
        if (newP == oldP) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (oldP == "universidad" && bp().getBoolean("profFocus", false)) { setFocus(false); bp().edit().putBoolean("profFocus", false).apply() }
        if (oldP == "gimnasio" && nm.isNotificationPolicyAccessGranted) nm.setInterruptionFilter(android.app.NotificationManager.INTERRUPTION_FILTER_ALL)
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (newP) {
            "universidad" -> { if (!bp().getBoolean("focusOn", false)) { setFocus(true); bp().edit().putBoolean("profFocus", true).apply() }; Toast.makeText(this, "Perfil universidad: enfoque", Toast.LENGTH_SHORT).show() }
            "casa" -> { am.ringerMode = AudioManager.RINGER_MODE_NORMAL; Toast.makeText(this, "Perfil casa", Toast.LENGTH_SHORT).show() }
            "gimnasio" -> { if (nm.isNotificationPolicyAccessGranted) nm.setInterruptionFilter(android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY); Toast.makeText(this, "Perfil gimnasio", Toast.LENGTH_SHORT).show() }
        }
    }
    private fun watchWifi() {
        try {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: android.net.Network) { runOnUiThread { web.postDelayed({ onWifiChanged() }, 800) } }
                override fun onLost(n: android.net.Network) { runOnUiThread { web.postDelayed({ onWifiChanged() }, 800) } }
            })
        } catch (_: Exception) {}
    }

    // ---- batería y cargador ----
    private fun batteryWatch() {
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val pct = i.getIntExtra("level", -1) * 100 / i.getIntExtra("scale", 100); val chg = i.getIntExtra("plugged", 0) != 0
                if (chg || pct > 25) { lowAlerted = false; if (battSaveOn) exitBatterySave() }
                else if (pct in 0..20 && !lowAlerted) {
                    lowAlerted = true
                    Toast.makeText(c, "Batería al $pct%", Toast.LENGTH_LONG).show()
                    if (resumedNow) speak("David, la batería está al $pct por ciento. Conecta el cargador")
                    try {
                        val nmg = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                        nmg.createNotificationChannel(android.app.NotificationChannel("jarvis", "Avisos de Jarvis", android.app.NotificationManager.IMPORTANCE_DEFAULT))
                        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED)
                            nmg.notify(7, android.app.Notification.Builder(c, "jarvis").setSmallIcon(android.R.drawable.ic_lock_idle_low_battery).setContentTitle("Batería al $pct%").setContentText("Conecta el cargador").build())
                    } catch (_: Exception) {}
                }
                if (!chg && pct in 0..15 && !battSaveOn) enterBatterySave(c, pct)
            }
        }, IntentFilter(Intent.ACTION_BATTERY_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
                if ((h >= 22 || h <= 4) && Actions.autoOn(c) && !Actions.isNight(c) && Actions.noche(c)) {
                    Toast.makeText(c, "Modo noche", Toast.LENGTH_SHORT).show()
                    if (resumedNow) speak("Modo noche activado. " + nextEventText() + ". " + nextAlarmText())
                }
            }
        }, IntentFilter(Intent.ACTION_POWER_CONNECTED), Context.RECEIVER_NOT_EXPORTED)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED && !bp().getBoolean("askedNotif", false)) {
            bp().edit().putBoolean("askedNotif", true).apply(); web.postDelayed({ requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 13) }, 9000)
        }
    }

    /** Modo batería baja (≤15%, sin cargador): lo único que Jarvis puede hacer de verdad por su
     *  cuenta es bajar su propio brillo y pausar su animación de fondo -eso sí reduce lo que
     *  consume-. Activar el ahorro de batería del sistema (o algo en otras apps) no lo puede
     *  hacer ninguna app normal sin permisos de sistema que Jarvis no tiene; por eso, en vez de
     *  fingir que lo prende solo, le da a David un atajo de un toque a esa pantalla de Ajustes. */
    private fun enterBatterySave(c: Context, pct: Int) {
        battSaveOn = true
        try { window.attributes = window.attributes.apply { screenBrightness = 0.12f } } catch (_: Exception) {}
        try { web.evaluateJavascript("window.__battSave=true;window.__stopParallax&&window.__stopParallax()", null) } catch (_: Exception) {}
        Toast.makeText(c, "Batería al $pct%: bajo el brillo de Jarvis y pauso animaciones", Toast.LENGTH_LONG).show()
        if (resumedNow) speak("Batería al $pct por ciento. Bajé el brillo de Jarvis y pausé animaciones para ahorrar. Toca el aviso para abrir el ahorro de batería de Android")
        try {
            val nmg = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nmg.createNotificationChannel(android.app.NotificationChannel("jarvis", "Avisos de Jarvis", android.app.NotificationManager.IMPORTANCE_DEFAULT))
            val settingsIntent = Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = android.app.PendingIntent.getActivity(this, 8, settingsIntent, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
            if (Build.VERSION.SDK_INT < 33 || checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED)
                nmg.notify(8, android.app.Notification.Builder(c, "jarvis").setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
                    .setContentTitle("Modo batería baja activado")
                    .setContentText("Toca para abrir el ahorro de batería de Android")
                    .setContentIntent(pi).setAutoCancel(true).build())
        } catch (_: Exception) {}
    }

    /** Sale del modo batería baja: devuelve el brillo al automático y reactiva la animación. */
    private fun exitBatterySave() {
        battSaveOn = false
        try { window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE } } catch (_: Exception) {}
        try { web.evaluateJavascript("window.__battSave=false;window.__startParallax&&window.__startParallax()", null) } catch (_: Exception) {}
    }


    // ---- números en palabras para temporizador, alarma, volumen y brillo ----
    private fun wnum(t0: String): String {
        var t = t0
        t = t.replace(Regex("\\btres cuartos de hora\\b"), "45 minutos").replace(Regex("\\b(un )?cuarto de hora\\b"), "15 minutos")
            .replace(Regex("\\bhora y media\\b"), "90 minutos").replace(Regex("\\bmedia hora\\b"), "30 minutos")
        val u = mapOf("uno" to 1, "una" to 1, "un" to 1, "dos" to 2, "tres" to 3, "cuatro" to 4, "cinco" to 5, "seis" to 6, "siete" to 7, "ocho" to 8, "nueve" to 9)
        val tens = mapOf("treinta" to 30, "cuarenta" to 40, "cincuenta" to 50, "sesenta" to 60, "setenta" to 70, "ochenta" to 80, "noventa" to 90)
        val sp = mapOf("diez" to 10, "once" to 11, "doce" to 12, "trece" to 13, "catorce" to 14, "quince" to 15, "dieciseis" to 16, "diecisiete" to 17, "dieciocho" to 18, "diecinueve" to 19, "veinte" to 20,
            "veintiuno" to 21, "veintiuna" to 21, "veintidos" to 22, "veintitres" to 23, "veinticuatro" to 24, "veinticinco" to 25, "veintiseis" to 26, "veintisiete" to 27, "veintiocho" to 28, "veintinueve" to 29)
        t = t.replace(Regex("\\b(treinta|cuarenta|cincuenta|sesenta|setenta|ochenta|noventa) y (uno|dos|tres|cuatro|cinco|seis|siete|ocho|nueve)\\b")) { m -> ((tens[m.groupValues[1]] ?: 0) + (u[m.groupValues[2]] ?: 0)).toString() }
        t = t.replace(Regex("\\bveinte y (uno|dos|tres|cuatro|cinco|seis|siete|ocho|nueve)\\b")) { m -> (20 + (u[m.groupValues[1]] ?: 0)).toString() }
        sp.forEach { (k, v) -> t = t.replace(Regex("\\b$k\\b"), v.toString()) }
        tens.forEach { (k, v) -> t = t.replace(Regex("\\b$k\\b"), v.toString()) }
        // "un/una/uno" solo cuando van delante de una unidad de tiempo o tras «a la/las»
        t = t.replace(Regex("\\b(un|una|uno) (minuto|hora|segundo)"), "1 $2").replace(Regex("\\ba las? (uno|una|un)\\b"), "a la 1")
        u.filter { it.key !in listOf("un", "una", "uno") }.forEach { (k, v) -> t = t.replace(Regex("\\b$k\\b"), v.toString()) }
        return t
    }
    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val c = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    private fun beep(kind: Int) { try { android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 55).startTone(kind, 90) } catch (_: Exception) {} }
    private fun launchPkg(pkg: String) { packageManager.getLaunchIntentForPackage(pkg)?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    private fun openUrl(url: String, pkg: String) {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (try { packageManager.getPackageInfo(pkg, 0); true } catch (e: Exception) { false }) i.setPackage(pkg)
        startActivity(i)
    }
    private val sinManos = "Para eso necesitaría accesibilidad, y con ella tu banco no abre"
    /** Baja el panel de avisos o el de ajustes rápidos sin accesibilidad. */
    private fun panel(metodo: String, ok: String): String = try {
        val sb: Any = getSystemService("statusbar") ?: throw IllegalStateException("sin barra de estado")
        Class.forName("android.app.StatusBarManager").getMethod(metodo).invoke(sb); ok
    } catch (e: Exception) { Report.add(this, "panel $metodo: " + e.javaClass.simpleName); "Este teléfono no me deja abrirlo" }

    /** «responde a X que…»: contesta desde el aviso de WhatsApp, preguntando antes. */
    private fun replyChat(name: String, msg: String): String {
        val hits = NotifService.chats(name) ?: return "No tengo acceso a los avisos"
        if (hits.isEmpty()) return "No veo un aviso de WhatsApp de $name. Para escribirle igual, di: manda un mensaje a $name que diga…"
        if (hits.size > 1) return "Hay varios: " + hits.joinToString(", ") { it.second } + ". Repite la orden con el nombre completo"
        val (key, who) = hits[0]
        return ask("¿Le respondo a $who «$msg»?") { a ->
            if (!(yes(a) && !nope(a))) "Va, no lo envío"
            else if (NotifService.reply(key, msg)) "Respuesta enviada a $who"
            else { Report.add(this, "responder aviso: falló"); "No pude responder, ese aviso ya no está" }
        }
    }

    /** Bloquea como administrador del dispositivo. La primera vez abre la pantalla para que David lo active. */
    private fun lockScreen(): String {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        val me = android.content.ComponentName(this, LockAdmin::class.java)
        return try {
            if (dpm.isAdminActive(me)) { dpm.lockNow(); "Bloqueado" } else {
                startActivity(Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                    .putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, me)
                    .putExtra(android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Jarvis solo lo usa para bloquear la pantalla cuando se lo pides."))
                "Actívalo en la pantalla que abrí y repite la orden"
            }
        } catch (e: Exception) { Report.add(this, "bloqueo: " + e.javaClass.simpleName); "Este teléfono no me dejó bloquear" }
    }

    private fun addIdea(t: String) {
        val a = try { JSONArray(bp().getString("ideas", "[]")) } catch (e: Exception) { JSONArray() }
        val n = JSONArray(); n.put(JSONObject().put("t", t.trim()).put("at", System.currentTimeMillis()))
        for (i in 0 until minOf(a.length(), 29)) n.put(a.get(i))
        bp().edit().putString("ideas", n.toString()).apply()
    }

    private fun setPitch(d: Float): String {
        initTts(); val p = bp(); val v = (p.getFloat("pitch", 0.82f) + d).coerceIn(0.4f, 1.5f)
        p.edit().putFloat("pitch", v).apply(); tts?.setPitch(v); speak("Así suena mi voz ahora"); return "Tono " + "%.2f".format(v)
    }

    // ---- diálogo por voz: Jarvis pregunta y la siguiente frase se responde aquí ----
    private var askState: ((String) -> String)? = null
    private var askAt = 0L
    private var followUp = false
    private var followN = 0
    private var quietNext = false
    private var resumedNow = false

    private fun ask(q: String, h: (String) -> String): String { askTtl = 45000L; askRaw = false; askState = h; askAt = System.currentTimeMillis(); followUp = true; return q }
    private fun yes(a: String) = Regex("\\b(si|claro|dale|ok|okay|okey|llama|llamalo|llamala|hazlo|confirmo|afirmativo|por favor|ya|yes|adelante|correcto|exacto)\\b").containsMatchIn(norm(a))
    private fun nope(a: String) = Regex("\\b(no|cancela|cancelar|nada|dejalo|olvidalo|mejor no|negativo)\\b").containsMatchIn(norm(a))

    private fun contactList(): ArrayList<Pair<String, String>> {
        val list = ArrayList<Pair<String, String>>()
        contentResolver.query(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI, arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)?.use { c ->
            while (c.moveToNext()) list.add(Pair(c.getString(0) ?: "", c.getString(1) ?: ""))
        }
        return list
    }

    /** Busca en la agenda (solo cuando se lo pides): tolera apodos («negra Belén» si dices «Belén») y pregunta si hay varios. */
    private fun withContact(name: String, f: (Pair<String, String>) -> String): String {
        if (name.isEmpty()) return "¿A quién?"
        val digits = name.filter { it.isDigit() || it == '+' }
        if (digits.count { it.isDigit() } >= 7 && name.none { it.isLetter() }) return try { f(Pair(digits, digits)) } catch (e: Exception) { "No pude abrir esa acción" }
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 10); return "Permite el acceso a contactos y repite la orden"
        }
        val stop = setOf("mi", "la", "el", "a", "al", "de", "del", "mis")
        val qt = norm(name).split(" ").filter { it.length >= 2 && it !in stop }
        if (qt.isEmpty()) return "¿A quién?"
        val all = contactList().filter { it.first.isNotBlank() }.distinctBy { norm(it.first) + "|" + it.second.filter { ch -> ch.isDigit() } }
        fun toks(n: String) = norm(n).split(" ")
        var hits = all.filter { c -> norm(c.first) == qt.joinToString(" ") }
        if (hits.isEmpty()) hits = all.filter { c -> val t = toks(c.first); qt.all { q -> t.any { it.startsWith(q) } } }
        if (hits.isEmpty()) hits = all.filter { c -> val t = norm(c.first); qt.all { q -> t.contains(q) } }
        if (hits.isEmpty()) hits = all.filter { c -> val t = toks(c.first); qt.any { q -> q.length >= 4 && t.any { it.startsWith(q) } } }
        if (hits.isEmpty()) return "No encontré a «$name» en tu agenda"
        // misma persona con varios números → usa solo el primero por nombre
        val byName = hits.groupBy { norm(it.first) }.map { it.value.first() }.sortedBy { it.first.length }.take(4)
        val run = { c: Pair<String, String> -> try { f(c) } catch (e: Exception) { "No pude abrir esa acción" } }
        if (byName.size == 1) return run(byName[0])
        val ord = listOf(listOf("primer", "uno", "1"), listOf("segund", "dos", "2"), listOf("tercer", "tres", "3"), listOf("cuart", "cuatro", "4"))
        return ask("Tengo ${byName.size}: " + byName.joinToString(", ") { it.first } + ". ¿Cuál?") { a ->
            val na = norm(a)
            val pick = ord.indexOfFirst { o -> o.any { k -> Regex("\\b" + k).containsMatchIn(na) } }.let { i -> if (i in byName.indices) byName[i] else null }
                ?: byName.firstOrNull { c -> toks(c.first).any { t -> t.length >= 3 && na.contains(t) } }
            if (pick == null) "No te entendí, lo dejo así" else run(pick)
        }
    }

    private fun doCall(c: Pair<String, String>): String {
        val uri = Uri.parse("tel:" + Uri.encode(c.second))
        return if (checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
            startActivity(Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Llamando a ${c.first}"
        } else {
            requestPermissions(arrayOf(Manifest.permission.CALL_PHONE), 12)
            startActivity(Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Permite las llamadas para que la próxima sea directa. Por ahora toca llamar"
        }
    }

    private fun media(code: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code)); am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
    }

    private fun norm(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
        .replace(Regex("wi[\\s-]*fi"), "wifi").replace(Regex("blue[\\s-]*tooth"), "bluetooth").replace("whats app", "whatsapp").replace("tik tok", "tiktok").replace(Regex("[¿?¡!,.]"), " ").replace(Regex("\\s+"), " ").trim()
    private fun q(s: String) = org.json.JSONObject.quote(s)


    // ---- oído propio: graba, detecta silencio y transcribe con Gemini (evita el cuadro de Google) ----
    @Volatile private var gemTok = 0
    private fun wavOf(pcm: ByteArray, sr: Int): ByteArray {
        val o = java.io.ByteArrayOutputStream(); val d = java.io.DataOutputStream(o)
        fun le32(v: Int) { d.write(v and 255); d.write((v shr 8) and 255); d.write((v shr 16) and 255); d.write((v shr 24) and 255) }
        fun le16(v: Int) { d.write(v and 255); d.write((v shr 8) and 255) }
        d.writeBytes("RIFF"); le32(36 + pcm.size); d.writeBytes("WAVEfmt "); le32(16); le16(1); le16(1); le32(sr); le32(sr * 2); le16(2); le16(16)
        d.writeBytes("data"); le32(pcm.size); d.write(pcm); return o.toByteArray()
    }
    private fun gemAudio(key: String, wav: ByteArray): String? {
        val b64 = android.util.Base64.encodeToString(wav, android.util.Base64.NO_WRAP)
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray()
            .put(JSONObject().put("text", "Transcribe literalmente lo que se dice en este audio (español de Ecuador). Responde SOLO con la transcripción, sin comillas ni comentarios. Si no hay voz clara, no respondas nada."))
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/wav").put("data", b64))))))
            .put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put("thinkingBudget", 0)).put("maxOutputTokens", 120))
        for (model in gModels()) {
            try {
                val c = java.net.URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.connectTimeout = 6000; c.readTimeout = 15000; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-goog-api-key", key)
                c.outputStream.use { it.write(gemBody(body, model).toString().toByteArray()) }
                if (c.responseCode == 200) {
                    val j = JSONObject(c.inputStream.bufferedReader().readText())
                    val parts = j.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                    val sb = StringBuilder(); for (i in 0 until parts.length()) sb.append(parts.getJSONObject(i).optString("text"))
                    return sb.toString().trim().trim('"')
                }
            } catch (_: Exception) {}
        }
        return null
    }
    private fun startGemListen() {
        val key = bp().getString("gk", "") ?: ""
        stopListen(); val tok = ++gemTok
        if (!isOnline()) { beep(android.media.ToneGenerator.TONE_SUP_ERROR); js("window.onHeardErr&&onHeardErr('SIN INTERNET · LA VOZ NECESITA CONEXIÓN')"); return }
        if (!quietNext) beep(android.media.ToneGenerator.TONE_PROP_BEEP)
        js("window.onListen&&onListen()")
        Thread {
            Thread.sleep(if (quietNext) 0L else 160L)
            val sr = 16000
            val minBuf = android.media.AudioRecord.getMinBufferSize(sr, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
            val rec = try { android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC, sr, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 8192)) } catch (e: Exception) { null }
            if (rec == null || rec.state != android.media.AudioRecord.STATE_INITIALIZED) { js("window.onHeardErr&&onHeardErr('No pude abrir el micrófono')"); return@Thread }
            val out = java.io.ByteArrayOutputStream(); val buf = ShortArray(320)
            var floor = -1.0; var started = false; var silentMs = 0; var speechMs = 0; val t0 = System.currentTimeMillis()
            rec.startRecording()
            try {
                while (gemTok == tok) {
                    val n = rec.read(buf, 0, buf.size); if (n <= 0) continue
                    var sum = 0.0; val bb = ByteArray(n * 2)
                    for (i in 0 until n) { sum += buf[i] * buf[i].toDouble(); bb[2 * i] = (buf[i].toInt() and 255).toByte(); bb[2 * i + 1] = ((buf[i].toInt() shr 8) and 255).toByte() }
                    out.write(bb)
                    val rms = Math.sqrt(sum / n); val el = System.currentTimeMillis() - t0
                    if (el < 300) floor = if (floor < 0) rms else floor * 0.8 + rms * 0.2
                    js("window.onMic&&onMic(${(20 * Math.log10(rms + 1) - 30) / 5})")
                    val thr = maxOf(floor.coerceAtLeast(0.0) * 2.5, 450.0)
                    if (rms > thr) { started = true; silentMs = 0; speechMs += 20 } else if (started) silentMs += 20
                    if (started && silentMs >= 650) break
                    if (!started && el > 6500) break
                    if (el > 14000) break
                }
            } finally { try { rec.stop() } catch (_: Exception) {}; rec.release() }
            if (gemTok != tok) return@Thread
            if (!started || speechMs < 120) {
                runOnUiThread { if (quietNext) { quietNext = false; askState = null; js("window.onListenEnd&&onListenEnd()") } else js("window.onHeardErr&&onHeardErr('No te escuché')") }
                return@Thread
            }
            beep(android.media.ToneGenerator.TONE_PROP_ACK)
            js("window.onThink&&onThink('')")
            val raw = askGemini(key, "", wavOf(out.toByteArray(), sr))
            if (gemTok != tok) return@Thread
            val mm = Regex("(?s)OIDO:\\s*(.*?)\\s*\\n\\s*RESP:\\s*(.*)").find(raw)
            if (mm == null) {
                if (raw.startsWith("Gemini no responde") || raw.startsWith("Esa clave")) { beep(android.media.ToneGenerator.TONE_SUP_ERROR); js("window.onHeardErr&&onHeardErr(${q(if (raw.startsWith("Esa clave")) "CLAVE DE GEMINI NO VÁLIDA" else "SIN RESPUESTA · " + raw.substringAfter("(").removeSuffix(")").take(60))})") }
                else js("window.onHeardErr&&onHeardErr('No te escuché')")
                return@Thread
            }
            val heard = mm.groupValues[1].trim().trim('"'); val resp = mm.groupValues[2].trim()
            if (heard.isEmpty()) { js("window.onHeardErr&&onHeardErr('No te escuché')"); return@Thread }
            quietNext = false
            js("window.onHeard&&onHeard(${q(heard)},false)")
            runOnUiThread { handleVoice(heard, resp) }
        }.start()
    }

    private val vLangs = listOf("es-EC", "es-419", "es-MX", "es-US", "es-ES")
    private fun startListen(useGoogle: Boolean = true, li: Int = bp().getInt("vlang", 0)) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 9); return
        }
        if (bp().getString("stt", "native") == "gemini" && !(bp().getString("gk", "") ?: "").isEmpty()) { startGemListen(); return }
        if (!android.speech.SpeechRecognizer.isRecognitionAvailable(this)) { js("window.onHeardErr&&onHeardErr('Sin reconocimiento de voz en este teléfono')"); return }
        stopListen()
        val g = android.content.ComponentName("com.google.android.googlequicksearchbox", "com.google.android.voicesearch.serviceapi.GoogleRecognitionService")
        val googleOk = useGoogle && try { packageManager.getServiceInfo(g, 0); true } catch (e: Exception) { false }
        val r = if (googleOk) android.speech.SpeechRecognizer.createSpeechRecognizer(this, g) else android.speech.SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        r.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { js("window.onListen&&onListen()") }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) { js("window.onMic&&onMic($v)") }
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(e: Int) {
                if (e == android.speech.SpeechRecognizer.ERROR_CLIENT || e == 12 || e == 13) {
                    if (!(bp().getString("gk", "") ?: "").isEmpty()) { bp().edit().putString("stt", "gemini").apply(); runOnUiThread { startGemListen() }; return }
                    if (li + 1 < vLangs.size && (e == 12 || e == 13 || li < 2)) { runOnUiThread { startListen(useGoogle, li + 1) }; return }
                    if (googleOk) { runOnUiThread { startListen(false, 0) }; return }
                    runOnUiThread { Toast.makeText(this@MainActivity, "Voz propia no disponible (código $e); uso el cuadro de Google", Toast.LENGTH_LONG).show(); voiceDialog() }; return
                }
                if (quietNext && (e == android.speech.SpeechRecognizer.ERROR_NO_MATCH || e == android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                    quietNext = false; askState = null; js("window.onListenEnd&&onListenEnd()"); return
                }
                val m = if (e == android.speech.SpeechRecognizer.ERROR_NO_MATCH || e == android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT) "No te escuché" else if (e == android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) "Falta permiso de micrófono" else if (e == android.speech.SpeechRecognizer.ERROR_NETWORK || e == android.speech.SpeechRecognizer.ERROR_NETWORK_TIMEOUT) "Sin internet para la voz" else "Error de voz ($e)"
                js("window.onHeardErr&&onHeardErr(${q(m)})")
            }
            override fun onPartialResults(b: Bundle?) {
                val t = b?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                js("window.onHeard&&onHeard(${q(t)},false)")
            }
            override fun onResults(b: Bundle?) {
                val t = b?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                if (t.isEmpty()) { js("window.onHeardErr&&onHeardErr('No te escuché')"); return }
                quietNext = false; bp().edit().putInt("vlang", li).apply(); handle(t)
            }
            override fun onEvent(t: Int, b: Bundle?) {}
        })
        r.startListening(Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, vLangs[li.coerceIn(0, vLangs.size - 1)])
            putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(android.speech.RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 500L)
            putExtra(android.speech.RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 350L)
            putExtra(android.speech.RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        })
    }

    /** Plan B: el cuadro de voz de Google (no tiene ondas propias, pero siempre funciona). */
    private fun voiceDialog() {
        stopListen()
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "es-EC")
                .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Jarvis te escucha"), 11)
        } catch (e: Exception) { js("window.onHeardErr&&onHeardErr('Este teléfono no tiene reconocimiento de voz')") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 42) {
            val id = data?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1) ?: -1
            val info = pendingWidgetProvider
            if (resultCode == RESULT_OK && id != -1 && info != null) {
                getSharedPreferences("jarvis", MODE_PRIVATE).edit().putInt("namidaWidgetId", id).apply()
                attachWidget(id, info)
                js("window.onNamidaWidget&&onNamidaWidget(true)")
            } else {
                if (id != -1) try { widgetHost.deleteAppWidgetId(id) } catch (_: Exception) {}
                js("window.onNamidaWidget&&onNamidaWidget(false)")
            }
            pendingWidgetProvider = null
            return
        }
        if (requestCode != 11) return
        val t = data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (resultCode != RESULT_OK || t.isNullOrEmpty()) { js("window.onHeardErr&&onHeardErr('No te escuché')"); return }
        handle(t)
    }

    private fun stopListen() { gemTok++; try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) {}; recognizer = null }

    private fun attachWidget(id: Int, info: AppWidgetProviderInfo) {
        try {
            // por seguridad, nunca dejar más de una vista de widget alojada a la vez
            for (i in root.childCount - 1 downTo 0) { val ch = root.getChildAt(i); if (ch is AppWidgetHostView) root.removeViewAt(i) }
            widgetView = null
            val hv = widgetHost.createView(this, id, info)
            hv.setAppWidget(id, info)
            val lp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            hv.layoutParams = lp
            hv.visibility = View.GONE // se hace visible cuando el panel 2 manda su rect real
            root.addView(hv)
            widgetView = hv
            lastWidgetRect?.let { placeWidget(hv, it) }
        } catch (_: Exception) {}
    }

    private fun placeWidget(hv: AppWidgetHostView, rect: JSONObject) {
        try {
            val d = resources.displayMetrics.density
            val wPx = (rect.optDouble("width", 0.0) * d).toInt().coerceAtLeast(1)
            val hPx = (rect.optDouble("height", 0.0) * d).toInt().coerceAtLeast(1)
            val lp = hv.layoutParams as FrameLayout.LayoutParams
            lp.width = wPx
            lp.height = hPx
            lp.leftMargin = (rect.optDouble("left", 0.0) * d).toInt()
            lp.topMargin = (rect.optDouble("top", 0.0) * d).toInt()
            hv.layoutParams = lp
            // avisarle al widget el tamaño real en el que se está mostrando, para que no se quede
            // con el layout por defecto (esto es lo oficial para que un AppWidgetHost no deforme el widget)
            val wDp = (wPx / d).toInt(); val hDp = (hPx / d).toInt()
            val opts = Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, wDp); putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, wDp)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, hDp); putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, hDp)
            }
            hv.updateAppWidgetOptions(opts)
            hv.requestLayout()
            hv.visibility = View.VISIBLE
        } catch (_: Exception) {}
    }

    /** Órdenes locales (sin internet de por medio). Devuelve lo que Jarvis responde. */
    private fun runCommand(raw: String): String {
        val t0n = norm(raw).replace(Regex("[,.;!?¡¿]"), " ").replace(Regex("\\s+"), " ").trim()
            .let { z -> var r = z; repeat(3) { r = r.replace(Regex("^(hola |oye |hey |ey |ok |okay |bueno |pues |entonces |ahora |jarvis |por favor |porfa |me podrias |podrias |puedes |podemos |quiero que |necesito que |me gustaria que |haz que |hazme el favor de |dime |ya )"), "") }; r.replace(Regex("( por favor| porfa| jarvis| gracias)$"), "").trim() }
        val t = if (Regex("temporizador|alarma|volumen|brillo|recuerda|recordame|avisame|minuto|segundo|hora").containsMatchIn(t0n)) wnum(t0n) else t0n
        fun has(vararg k: String) = k.any { t.contains(it) }
        val off = has("desactiva", "apaga", "quita", "cancela")
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val num = Regex("(\\d{1,3})").find(t)?.value?.toIntOrNull()
        val perm = { m: String -> Actions.openPermission(this, m); "Falta un permiso, actívalo y repite" }
        fun act(f: (Context) -> Boolean, ok: String): String {
            val m = Actions.missing(this); if (m.isNotEmpty()) return perm(m)
            return if (f(this)) ok else "No se pudo"
        }
        val ideaM = Regex("^\\s*(idea|anota|apunta|nota|guarda la idea)\\b\\s*[:,]?\\s*(.+)", RegexOption.IGNORE_CASE).find(raw)
        val replyM = Regex("(?i)^\\W*(?:(?:oye|jarvis|por favor|porfa)\\W+)*(?:resp[oó]nde(?:le)?|cont[eé]sta(?:le)?)\\s+(?:a\\s+|al\\s+)?(.+?)\\s*(?:,|:|\\bque\\s+diga\\b|\\bdiciendo\\b|\\bque\\b)\\s*(.+)$").find(raw)
        return when {
            ideaM != null -> { addIdea(ideaM.groupValues[2]); "Idea guardada" }
            replyM != null -> replyChat(replyM.groupValues[1].trim(), replyM.groupValues[2].trim().replaceFirstChar { it.uppercase() })
            has("reporte") -> { Report.share(this); "Abriendo el reporte" }
            // ---- cadenas, recordatorios, repaso, perfiles ----
            Regex("^(recuerdame|recordame|avisame)\\b").containsMatchIn(t) -> remind(t, raw)
            Regex("^(repasa|repasame|repaso de|repaso|hazme preguntas de|hazme preguntas sobre|tomame la leccion de|quiz de|examen de)\\s+").containsMatchIn(t) -> quiz(t.replace(Regex("^(repasa|repasame|repaso de|repaso|hazme preguntas de|hazme preguntas sobre|tomame la leccion de|quiz de|examen de)\\s+(de\\s+|sobre\\s+)?"), "").trim())
            Regex("^(este|esta|esto) es\\b").containsMatchIn(t) && has("universidad", "uni ", "casa", "gimnasio", "gym") -> learnWifi(if (has("universidad", "uni ")) "universidad" else if (has("gimnasio", "gym")) "gimnasio" else "casa")
            Regex("\\b(wifi|red)\\s+(actual\\s+)?(es|se llama)\\s+").containsMatchIn(t) || Regex("^(este|esta) wifi es\\b").containsMatchIn(t) -> {
                val nm = t.replace(Regex("^.*?\\b(es|se llama)\\s+(el\\s+|la\\s+|de\\s+|mi\\s+)*"), "").trim()
                when {
                    Regex("universidad|uni$|uniandes|clase").containsMatchIn(nm) -> learnWifi("universidad")
                    Regex("casa|hogar").containsMatchIn(nm) -> learnWifi("casa")
                    Regex("gym|gimnasio").containsMatchIn(nm) -> learnWifi("gimnasio")
                    else -> "No tengo un perfil llamado «$nm». Los perfiles son universidad, casa y gimnasio"
                }
            }
            has("permisos") && has("revisa", "muestra", "pide", "abre", "faltan", "necesitas") -> { getSharedPreferences("act", MODE_PRIVATE).edit().remove("permsDismiss").apply(); runOnUiThread { showPerms() }; "Te muestro los permisos" }
            has("olvida este wifi", "olvida esta red") -> { val sd = wifiSsid(); if (sd == null) "No veo un wifi conectado" else { val m = JSONObject(bp().getString("wifis", "{}") ?: "{}"); m.remove(sd); bp().edit().putString("wifis", m.toString()).apply(); "Olvidé «$sd»" } }
            has("voy a estudiar", "a estudiar", "modo estudio", "me voy a estudiar", "voy a ponerme a estudiar", "ponme a estudiar", "toca estudiar", "hora de estudiar", "ponme en modo estudio") -> chain("estudiar")
            has("voy al gym", "voy al gimnasio", "vamos al gym", "hora del gym", "voy a salir al gym", "voy a salir al gimnasio", "ya voy al gym", "ya voy al gimnasio", "salgo al gym", "salgo al gimnasio", "voy a entrenar", "hora de entrenar", "toca gym", "toca entrenar") -> chain("gym")
            Regex("^(salgo|ya salgo|salgo ya|voy a salir|ya me voy|me voy|me retiro|ya me retiro|voy saliendo|ya sali)$").containsMatchIn(t) -> chain("salgo")
            Regex("^(buenos dias|buenas tardes|buenas|resumen|dame el resumen|resumen del dia|que hay para hoy)( jarvis)?$").containsMatchIn(t) || Regex("^(buenos dias|buenas)\\b").containsMatchIn(t) && t.split(" ").size <= 4 && !has("noches") -> {
                if (Actions.isNight(this) && has("buenos dias", "buenas")) Actions.dia(this)
                daySummary()
            }
            // ---- atajos por app (WhatsApp, Truecaller, Notas, Brave), sin accesibilidad ----
            Regex("^(que botones ves|que ves en pantalla|botones de esta pantalla)").containsMatchIn(t) -> sinManos
            Regex("^(envia|enviar|enviado|enviala|envialo|manda el mensaje|mandalo|mandala|dale a enviar)$").containsMatchIn(t) -> sinManos
            Regex("^(escribe|teclea|dicta|escribe aqui)\\s+(?!a\\s|le\\s|al\\s)").containsMatchIn(t) && !has("que diga", "que dice") -> sinManos
            Regex("^(abre\\s+)?(el\\s+)?chat\\s+(de|con)\\s+").containsMatchIn(t) || Regex("^abre (el )?whatsapp de ").containsMatchIn(t) -> {
                val nm = t.replace(Regex("^(abre\\s+)?(el\\s+)?(chat\\s+(de|con)|whatsapp de)\\s+(mi\\s+)?"), "").trim()
                withContact(nm) { c ->
                    val num = c.second.filter { it.isDigit() || it == '+' }.let { n -> if (n.startsWith("+")) n.drop(1) else if (n.startsWith("0") && n.length == 10) "593" + n.drop(1) else n }
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$num")).setPackage("com.whatsapp").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Chat con ${c.first}"
                }
            }
            has("en whatsapp") && has("busca", "buscar") -> { launchPkg("com.whatsapp"); "Abro WhatsApp. Para ir directo a alguien, dime: abre el chat de y su nombre" }
            has("truecaller") && Regex("\\d{6,}").containsMatchIn(t.replace(" ", "")) || Regex("^(quien es el|de quien es el) ").containsMatchIn(t) -> {
                val dg = t.filter { it.isDigit() }
                if (dg.length < 6) "Dime el número completo" else {
                    (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("número", dg))
                    launchPkg("com.truecaller"); "Copié el número: pégalo en el buscador de Truecaller"
                }
            }
            Regex("^(nueva nota|crea una nota|crear nota|abre una nota nueva|nota nueva)").containsMatchIn(t) -> {
                val body = Regex("(?i)^\\s*(?:nueva nota|nota nueva|crea una nota|crear nota|abre una nota nueva)\\s*(?:que diga|que dice|con|:|,)?\\s*(.*)$").find(raw)?.groupValues?.get(1)?.trim().orEmpty()
                val pk = dockCandidates("notes").firstOrNull { packageManager.getLaunchIntentForPackage(it) != null }
                when {
                    pk == null -> "No encuentro tu app de notas"
                    body.isEmpty() -> { launchPkg(pk); "Abriendo tus notas" }
                    else -> try {
                        startActivity(Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(pk).putExtra(Intent.EXTRA_TEXT, body.replaceFirstChar { c -> c.uppercase() }).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Te paso el texto a tus notas"
                    } catch (e: Exception) { addIdea(body); launchPkg(pk); "Tu app de notas no recibe texto, lo guardé en tus ideas" }
                }
            }
            has("youtube music", "you tube music") && has("pon", "reproduce", "busca") -> {
                val qy = t.replace(Regex("^(pon|ponme|reproduce|busca)\\s+(la\\s+)?(musica|cancion)?\\s*(de\\s+)?"), "").replace(Regex("\\s+en (youtube|you tube) music$"), "").trim()
                openUrl("https://music.youtube.com/search?q=" + Uri.encode(qy), "com.brave.browser"); "Buscando $qy en YouTube Music"
            }
            has("en brave") && has("busca", "buscar") -> {
                val qy = t.replace(Regex("^(busca|buscar)(me)?\\s+"), "").replace(Regex("\\s+en brave$"), "").trim()
                openUrl("https://www.google.com/search?q=" + Uri.encode(qy), "com.brave.browser"); "Buscando $qy en Brave"
            }
            Regex("^(nueva pestana|abre una pestana|pestana nueva)").containsMatchIn(t) -> { openUrl("https://www.google.com", "com.brave.browser"); "Pestaña nueva" }

            has("termina el enfoque", "fin del enfoque", "desactiva el enfoque", "ya termine de estudiar", "termine de estudiar", "salir del modo estudio", "quita el modo estudio") -> setFocus(false)
            Regex("\\b(bloquea|bloquear|bloqueate)\\b").containsMatchIn(t) || has("apaga la pantalla") -> lockScreen()
            has("captura de pantalla", "pantallazo", "haz una captura", "toma una captura", "ve atras", "vuelve atras", "da atras", "regresa", "apps recientes", "aplicaciones recientes", "recientes", "desplaza abajo", "desplazate abajo", "scroll abajo", "baja la pagina", "desplaza arriba", "desplazate arriba", "scroll arriba", "sube la pagina", "activa el control", "activar control total", "permiso de accesibilidad") -> sinManos
            has("ve al inicio", "pantalla de inicio", "ir al inicio") -> { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Inicio" }
            has("abre las notificaciones", "abre notificaciones", "baja las notificaciones", "panel de notificaciones") -> panel("expandNotificationsPanel", "Notificaciones")
            has("ajustes rapidos", "panel rapido") -> panel("expandSettingsPanel", "Ajustes rápidos")
            Regex("^(toca|pulsa|presiona|dale a|haz clic en)\\b").containsMatchIn(t) -> sinManos
            has("configurar cerebro", "configura el cerebro", "clave de gemini", "cambiar clave") -> { runOnUiThread { keyDialog() }; "Pega tu clave de Gemini" }
            has("pausa", "pausar", "deten la musica", "para la musica") -> { media(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE); "Pausado" }
            // "pon música"/"reproduce música" SIN nombre de canción o artista = retomar Namida
            // (lo mismo que el botón de play de Panel 2). Antes esto caía en la búsqueda genérica
            // de la línea de abajo, que al no tener qué buscar le preguntaba a Android qué app usar
            // y mostraba YouTube/YouTube Music -nunca Namida-, justo lo que David reportó.
            Regex("^(pon|ponme|reproduce|reproduceme|dale play a|sigue con)\\s+(la\\s+)?musica$").containsMatchIn(t) -> { resumeKnownMusic(); "Retomo tu música" }
            has("reanuda", "continua la musica", "dale play", "play") && !has("pon ", "busca") -> { resumeKnownMusic(); "Retomo tu música" }
            has("reproduce") && !has("pon ", "busca") -> { media(android.view.KeyEvent.KEYCODE_MEDIA_PLAY); "Reproduciendo" }
            has("siguiente", "salta", "pasa la cancion", "next") -> { media(android.view.KeyEvent.KEYCODE_MEDIA_NEXT); "Siguiente" }
            has("anterior", "atras la cancion", "cancion anterior") -> { media(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS); "Anterior" }
            has("pon musica de", "pon la cancion", "pon ", "reproduce ") && has("musica", "cancion", "de ") && !has("alarma", "volumen", "brillo") -> {
                val qy = t.replace(Regex("^(pon|ponme|reproduce|reproduceme)\\s+(la\\s+)?(musica|cancion)?\\s*(de\\s+)?"), "").trim()
                try { startActivity(Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra(android.app.SearchManager.QUERY, qy).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Buscando $qy" } catch (e: Exception) { "No tengo app de música" }
            }
            has("busca ", "buscar ", "googlea") -> {
                val qy = t.replace(Regex("^(busca|buscar|googlea)(me)?\\s+(en google\\s+)?"), "").trim()
                try { startActivity(Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, qy).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Buscando $qy" } catch (e: Exception) { "No pude buscar" }
            }
            has("como llego a", "llevame a", "navega a", "ruta a", "direccion a") -> {
                val d = t.replace(Regex("^.*?(como llego a|llevame a|navega a|ruta a|direccion a)\\s+"), "").trim()
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(d))).setPackage("com.google.android.apps.maps").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Navegando a $d" } catch (e: Exception) { "No tengo Maps" }
            }
            has("que tengo hoy", "mi agenda", "proximo evento", "que tengo manana", "mi calendario") -> {
                val o = JSONObject(Bridge().nextEvent())
                if (!o.optBoolean("perm")) "Falta el permiso de calendario" else if (!o.has("event")) "No tienes eventos próximos" else {
                    val e = o.getJSONObject("event"); val h = if (e.optBoolean("allDay")) "todo el día" else java.text.SimpleDateFormat("EEEE d 'a las' HH:mm", java.util.Locale("es")).format(java.util.Date(e.getLong("begin")))
                    "Tu próximo evento: " + e.getString("title") + ", " + h
                }
            }
            has("notificaciones", "avisos pendientes", "tengo mensajes") -> { val c = NotifService.count(); if (c < 0) "No tengo acceso a los avisos" else if (c == 0) "Sin avisos pendientes" else "Tienes $c avisos pendientes" }
            has("modo estudio", "a estudiar", "voy a estudiar", "concentracion", "modo enfoque", "activa el enfoque") -> setFocus(true)
            has("modo vibrar", "pon vibrar", "vibracion") -> { am.ringerMode = AudioManager.RINGER_MODE_VIBRATE; "Teléfono en vibración" }
            has("modo normal", "quita el silencio", "activa el sonido", "activa timbre") -> { am.ringerMode = AudioManager.RINGER_MODE_NORMAL; "Timbre activado" }
            has("voz mas grave", "mas grave", "voz mas profunda") -> setPitch(-0.1f)
            has("voz mas aguda", "mas agudo", "voz mas fina") -> setPitch(0.1f)
            Regex("^(llama|llamar|llamale|marca|telefonea|haz una llamada)\\b").containsMatchIn(t) -> {
                val nm = t.replace(Regex("^(llama|llamar|llamale|marca|telefonea|haz una llamada)\\s+(a\\s+|al\\s+)?(mi\\s+)?"), "").trim()
                withContact(nm) { c -> ask("¿Llamo a ${c.first}?") { a -> if (yes(a) && !nope(a)) doCall(c) else "Va, no llamo" } }
            }
            Regex("^(manda|envia|enviale|mandale|escribe|escribele|dile|dale)\\b").containsMatchIn(t) && (has("mensaje", "whatsapp", "escribe", "dile", "texto")) -> {
                val m = Regex("(?i)^\\s*(?:manda|mándale|mandale|envía|envia|envíale|enviale|escribe|escríbele|escribele|dile)\\s+(?:un\\s+|el\\s+)?(?:mensaje|whatsapp|wasap|texto)?\\s*(?:de\\s+texto\\s+)?(?:a\\s+|al\\s+)?(.+?)\\s*(?:,|:|\\bque\\s+diga\\b|\\bque\\s+dice\\b|\\bdiciendo\\b|\\bque\\b)\\s*(.+)$").find(raw)
                if (m == null) "Dime: mensaje a NOMBRE que diga TEXTO" else {
                    val nm = norm(m.groupValues[1]); val msg = m.groupValues[2].trim().replaceFirstChar { it.uppercase() }
                    val sms = has("sms", "mensaje de texto")
                    withContact(nm) { c ->
                        ask("¿Le envío a ${c.first} «$msg»?") { a ->
                            if (!(yes(a) && !nope(a))) "Va, no lo envío" else {
                            val num = c.second.filter { it.isDigit() || it == '+' }.let { n -> if (n.startsWith("+")) n.drop(1) else if (n.startsWith("0") && n.length == 10) "593" + n.drop(1) else n }
                            val wa = !sms && (try { packageManager.getPackageInfo("com.whatsapp", 0); true } catch (e: Exception) { false })
                            if (wa) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$num?text=" + Uri.encode(msg))).setPackage("com.whatsapp").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            else startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$num")).putExtra("sms_body", msg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            "Mensaje listo para ${c.first}: toca enviar"
                            }
                        }
                    }
                }
            }
            has("cambiar voz", "cambia la voz", "otra voz", "cambia de voz") -> nextVoice()
            has("habla mas rapido", "mas rapido", "habla rapido") && has("habla", "voz", "rapido") -> setRate(0.15f)
            has("habla mas despacio", "mas despacio", "mas lento", "habla lento") -> setRate(-0.15f)
            has("modo noche", "a dormir", "buenas noches", "voy a dormir", "me duermo", "hora de dormir") -> act({ Actions.noche(it) }, "Modo noche activado. " + nextEventText() + ". " + nextAlarmText())
            has("modo dia", "ya desperte", "me desperte", "despierta") -> act({ Actions.dia(it) }, "Modo día activado")
            has("linterna", "flash", "lampara", "luz del celular", "alumbra", "ilumina") -> try {
                val cm = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                val id = cm.cameraIdList.first { cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                cm.setTorchMode(id, !off); if (off) "Linterna apagada" else "Linterna encendida"
            } catch (e: Exception) { "No pude usar la linterna" }
            has("no molest", "no me molesten", "no me interrumpas") -> {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                if (!nm.isNotificationPolicyAccessGranted) perm("dnd")
                else { nm.setInterruptionFilter(if (off) android.app.NotificationManager.INTERRUPTION_FILTER_ALL else android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS); if (off) "No molestar apagado" else "No molestar activado" }
            }
            has("volumen", "silencio", "sonido", "mas fuerte", "mas bajito", "mas alto", "callate", "mute") -> {
                val mx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC); val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val v = when { has("silencio", "mute", "callate") -> 0; has("maximo") -> mx; has("baja", "bajar", "menos", "mas bajito", "mas bajo", "disminuye") -> maxOf(0, cur - mx / 6 - 1); has("sube", "subir", "mas fuerte", "mas alto", "aumenta") -> minOf(mx, cur + mx / 6 + 1); num != null -> mx * num.coerceIn(0, 100) / 100; else -> -1 }
                if (v < 0) "¿A qué volumen?" else { am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0); "Volumen al " + (v * 100 / mx) + "%" }
            }
            has("brillo", "pantalla mas oscura", "pantalla mas clara", "muy oscuro", "muy claro", "mucha luz") -> {
                if (!Settings.System.canWrite(this)) perm("write")
                else if (has("automatic")) { Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 1); "Brillo automático" }
                else if (num == null && has("oscur", "baja", "menos", "mucha luz", "muy claro")) { val cur = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128); Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0); Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, maxOf(1, cur - 50)); "Brillo más bajo" }
                else if (num == null && has("clara", "sube", "mas", "muy oscuro", "aumenta")) { val cur = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128); Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0); Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, minOf(255, cur + 50)); "Brillo más alto" }
                else if (num != null) { Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0); Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, maxOf(1, 255 * num.coerceIn(0, 100) / 100)); "Brillo al $num%" }
                else "¿A qué porcentaje?"
            }
            has("alarma") -> {
                val m = Regex("(\\d{1,2})(?::(\\d{2}))?").find(t)
                if (m == null) "¿A qué hora?" else {
                    var h = m.groupValues[1].toInt(); var mi = m.groupValues[2].toIntOrNull() ?: 0
                    if (has("y media")) mi = 30 else if (has("y cuarto")) mi = 15
                    if (has("tarde", "noche") && h < 12) h += 12
                    if (h > 23) "Hora inválida" else {
                        startActivity(Intent(android.provider.AlarmClock.ACTION_SET_ALARM).putExtra(android.provider.AlarmClock.EXTRA_HOUR, h).putExtra(android.provider.AlarmClock.EXTRA_MINUTES, mi).putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        "Alarma a las %d:%02d".format(h, mi)
                    }
                }
            }
            has("temporizador") -> {
                if (num == null) "¿Cuánto tiempo?" else {
                    val sec = if (has("segundo")) num else if (has("hora")) num * 3600 else num * 60
                    startActivity(Intent(android.provider.AlarmClock.ACTION_SET_TIMER).putExtra(android.provider.AlarmClock.EXTRA_LENGTH, sec).putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Temporizador de " + (if (has("segundo")) "$num s" else if (has("hora")) "$num h" else "$num min")
                }
            }
            has("wifi", "internet", "la red") -> { startActivity(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Panel de internet" }
            has("bluetooth") -> { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Ajustes de Bluetooth" }
            has("ajustes", "configuracion", "configuraciones") -> { startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Abriendo ajustes" }
            has("bateria", "cuanta carga", "cuanto me queda") -> { val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)); "Batería al " + ((b?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0) * 100 / maxOf(1, b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100)) + "%" }
            has("que hora") -> java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date()).let { "Son las $it" }
            Regex("^(abre|abrir|abri|ejecuta|inicia|lanza)\\b").containsMatchIn(t) -> {
                val name = t.replace(Regex("^(abre|abrir|abri|ejecuta|inicia|lanza)\\s+(la\\s+|el\\s+|mi\\s+)?(app\\s+|aplicacion\\s+)?"), "").trim()
                val list = packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .map { Pair(norm(it.loadLabel(packageManager).toString()), it.activityInfo.packageName) }
                    .filter { it.second != packageName }
                val hit = list.firstOrNull { it.first == name } ?: list.filter { it.first.contains(name) || name.contains(it.first) }.minByOrNull { it.first.length }
                if (name.isEmpty() || hit == null) "No encontré «$name»" else { launchPkg(hit.second); "Abriendo " + name }
            }
            else -> {
                val list = packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .map { Pair(norm(it.loadLabel(packageManager).toString()), it.activityInfo.packageName) }
                    .filter { it.second != packageName }
                val hit = list.filter { it.first.length >= 4 && (" $t ").contains(" ${it.first} ") }.maxByOrNull { it.first.length }
                    ?: list.filter { it.first.length >= 5 && t.split(" ").any { w -> w.length >= 4 && (it.first.startsWith(w) || w.startsWith(it.first)) } }.minByOrNull { it.first.length }
                if (hit != null) { launchPkg(hit.second); "Abriendo " + hit.first }
                else "__ASK__"
            }
        }
    }


    // ---------- cerebro (Gemini gratis) y voz de respuesta ----------
    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false
    private val chat = ArrayList<Pair<String, String>>()

    private var pending: String? = null
    private fun voices() = (tts?.voices ?: emptySet()).filter { it.locale.language == "es" && !it.features.contains("notInstalled") }.sortedBy { it.name }

    private fun initTts() {
        if (tts != null) return
        val prefs = getSharedPreferences("brain", MODE_PRIVATE)
        val listener = android.speech.tts.TextToSpeech.OnInitListener { st ->
            if (st != android.speech.tts.TextToSpeech.SUCCESS) return@OnInitListener
            val t = tts ?: return@OnInitListener
            val saved = prefs.getString("voice", null)
            val v = voices().firstOrNull { it.name == saved } ?: voices().filter { it.locale.country in listOf("US", "MX", "EC", "419", "CO") }.maxByOrNull { it.quality } ?: voices().maxByOrNull { it.quality }
            if (v != null) t.voice = v else t.language = java.util.Locale("es", "ES")
            t.setSpeechRate(prefs.getFloat("rate", 0.97f)); t.setPitch(prefs.getFloat("pitch", 0.82f))
            ttsReady = true
            t.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { runOnUiThread { scheduleFollow(250) } }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { runOnUiThread { scheduleFollow(250) } }
            })
            pending?.let { t.speak(it, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "j"); pending = null }
        }
        val eng = if (try { packageManager.getPackageInfo("org.woheller69.ttsengine", 0); true } catch (e: Exception) { false }) "org.woheller69.ttsengine" else "com.google.android.tts"
        tts = try { android.speech.tts.TextToSpeech(this, listener, eng) } catch (e: Exception) { android.speech.tts.TextToSpeech(this, listener) }
    }

    private fun scheduleFollow(ms: Long) {
        if (!followUp) return
        followUp = false
        if (!resumedNow) return
        if (askState == null) followN++
        web.postDelayed({ if (resumedNow) { quietNext = true; startListen() } }, ms)
    }

    private fun speak(t: String) {
        val clean = t.replace(Regex("[*_#`]"), "")
        initTts()
        if (ttsReady) tts?.speak(clean, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "j") else pending = clean
    }

    private fun nextVoice(): String {
        initTts(); val vs = voices(); if (vs.isEmpty()) return "No encuentro otras voces en español"
        val prefs = getSharedPreferences("brain", MODE_PRIVATE)
        val i = (vs.indexOfFirst { it.name == (tts?.voice?.name ?: prefs.getString("voice", "")) } + 1) % vs.size
        tts?.voice = vs[i]; prefs.edit().putString("voice", vs[i].name).apply()
        speak("Esta es mi nueva voz, número ${i + 1} de ${vs.size}")
        return "Voz ${i + 1} de ${vs.size}"
    }

    private fun setRate(delta: Float): String {
        initTts(); val prefs = getSharedPreferences("brain", MODE_PRIVATE)
        val r = (prefs.getFloat("rate", 0.97f) + delta).coerceIn(0.6f, 1.8f)
        prefs.edit().putFloat("rate", r).apply(); tts?.setSpeechRate(r); speak("Así hablo ahora"); return "Velocidad " + "%.2f".format(r)
    }

    private fun deliver(heard: String, reply: String, say: Boolean = true) {
        if (reply == "__QUIET__") { followUp = false; js("window.onThink&&onThink(${q(heard)})"); return }
        js("window.onHeard&&onHeard(${q(heard)},true,${q(reply)})")
        if (reply.startsWith("Abriendo") || reply.startsWith("Permite el acceso")) followUp = false
        else if (askState == null && followN >= 2) followUp = false
        else if (askState == null) followUp = true
        if (say && !reply.startsWith("Abriendo")) runOnUiThread { speak(reply) }
        else if (followUp) runOnUiThread { scheduleFollow(300) }
    }

    /** Voz con una sola llamada a Gemini: ya trae transcripción y respuesta; lo local se ejecuta sin esperar más. */
    private fun handleVoice(heard: String, resp: String) {
        if (askState != null) { handle(heard); return }
        val r = try { runCommand(heard) } catch (e: Exception) { "No pude hacerlo" }
        if (r != "__ASK__") { deliver(heard, r); return }
        chat.add("user" to heard); while (chat.size > 8) chat.removeAt(0)
        if (resp.startsWith("CMD:")) {
            val cmd = resp.removePrefix("CMD:").trim(); chat.add("model" to "(ejecuté: $cmd)")
            val r2 = try { runCommand(cmd) } catch (e: Exception) { "No pude hacerlo" }
            deliver(heard, if (r2 == "__ASK__") "Eso todavía no sé hacerlo" else r2)
        } else { chat.add("model" to resp); deliver(heard, resp.ifEmpty { "No supe qué responder" }) }
    }

    private fun handle(t: String) {
        val st = askState
        if (st != null) {
            askState = null
            val ttl = askTtl; val rw = askRaw; askTtl = 45000L; askRaw = false
            if (System.currentTimeMillis() - askAt < ttl) {
                if (!rw && nope(t) && norm(t).split(" ").size <= 3) { deliver(t, "Va, lo cancelo"); return }
                val r = try { st(t) } catch (e: Exception) { "No pude hacerlo" }
                deliver(t, r); return
            }
        }
        val r = try { runCommand(t) } catch (e: Exception) { "No pude hacerlo" }
        if (r != "__ASK__") { deliver(t, r); return }
        val key = getSharedPreferences("brain", MODE_PRIVATE).getString("gk", "") ?: ""
        if (key.isEmpty()) { runOnUiThread { keyDialog() }; deliver(t, "Para conversar necesito tu clave gratuita de Gemini", false); return }
        js("window.onThink&&onThink(${q(t)})")
        Thread {
            val ans = askGemini(key, t)
            if (ans.startsWith("CMD:")) {
                val cmd = ans.removePrefix("CMD:").trim()
                if (chat.isNotEmpty() && chat.last().first == "model") { chat.removeAt(chat.size - 1); chat.add("model" to "(ejecuté: $cmd)") }
                runOnUiThread {
                    val r = try { runCommand(cmd) } catch (e: Exception) { "No pude hacerlo" }
                    deliver(t, if (r == "__ASK__") "Eso todavía no sé hacerlo" else r)
                }
            } else deliver(t, ans)
        }.start()
    }

    private fun brainPrompt(voiceNote: String): String = voiceNote + "Eres JARVIS, el mayordomo digital de David, que vive en su teléfono. Español latinoamericano sereno y con ingenio seco, como el Jarvis de las películas. Lo llamas solo «David», nunca «señor». Respuestas MUY breves: una frase corta, máximo 20 palabras, porque se leen en voz alta; solo si David pide explicar o profundizar, hasta unas 80 palabras. Nada de markdown, listas, asteriscos ni emojis. Si pregunta por salud o estudio (Odontología), sé técnicamente preciso. No inventes datos; si no sabes, dilo. " +
                "IMPORTANTE: si David pide una acción que Jarvis puede ejecutar en el teléfono, responde ÚNICAMENTE con una línea que empiece por CMD: seguida de la orden en forma canónica, elegida de esta lista (rellena los datos que dijo): modo noche; modo día; enciende la linterna; apaga la linterna; volumen al N; sube el volumen; baja el volumen; silencio; brillo al N; brillo automático; activa no molestar; desactiva no molestar; alarma a las HH:MM (24 horas); temporizador N minutos; wifi; bluetooth; ajustes; batería; qué hora es; abre NOMBRE_DE_APP; pausa; reanuda; siguiente; anterior; pon música de X; busca X; cómo llego a LUGAR; qué tengo hoy; cuántas notificaciones; modo estudio; termina el enfoque; modo vibrar; modo normal; bloquea; ve al inicio; abre las notificaciones; ajustes rápidos; llama a NOMBRE; manda un mensaje a NOMBRE que diga TEXTO; responde a NOMBRE que TEXTO; idea TEXTO; abre el chat de NOMBRE; busca TEXTO en whatsapp; busca el número N en truecaller; nueva nota TEXTO; busca TEXTO en brave; pon TEXTO en youtube music; nueva pestaña; voy a estudiar; voy al gym; me voy a dormir; salgo; buenos días; repasa TEMA; recuérdame TEXTO a las HH:MM; este es la universidad|mi casa|el gimnasio. Ejemplo: «ponle el brillo bien bajito» → CMD: brillo al 10. Si no es una acción de esa lista, conversa normalmente."

    private fun gModels(): List<String> {
        val all = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3.6-flash", "gemini-2.5-flash-lite")
        val last = bp().getString("gm", "") ?: ""
        return if (last in all) listOf(last) + (all - last) else all
    }
    private fun gemBody(body: JSONObject, model: String): JSONObject {
        if (model.startsWith("gemini-2.5")) return body
        // los modelos 3 no usan thinkingBudget y gastan parte del cupo pensando
        return JSONObject(body.toString()).also { val g = it.getJSONObject("generationConfig"); g.remove("thinkingConfig"); g.put("maxOutputTokens", 1024) }
    }

    /** Gemini con un tope real de espera (subir el audio no tiene tiempo límite propio) y, si falla, el respaldo. */
    private fun askGemini(key: String, text: String, wav: ByteArray? = null): String {
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val ans = try {
            pool.submit(java.util.concurrent.Callable { askGeminiOnce(key, text, wav) }).get(9, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) { if (wav == null) chat.removeLastOrNull(); "Gemini no responde (tardó demasiado)" }
        finally { pool.shutdownNow() }
        if (!ans.startsWith("Gemini no responde") && !ans.startsWith("Esa clave")) return ans
        Report.add(this, "cerebro: " + ans.take(140))
        val gq = bp().getString("qk", "") ?: ""
        if (gq.isEmpty()) return ans
        return try { askGroq(gq, text, wav) } catch (e: Exception) { Report.add(this, "respaldo: " + (e.message ?: e.javaClass.simpleName).take(90)); ans }
    }

    private fun groqPost(url: String, key: String, type: String, data: ByteArray): JSONObject {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.requestMethod = "POST"; c.connectTimeout = 5000; c.readTimeout = 12000; c.doOutput = true
        c.setRequestProperty("Authorization", "Bearer $key"); c.setRequestProperty("Content-Type", type)
        c.outputStream.use { it.write(data) }
        if (c.responseCode != 200) throw IllegalStateException("Groq ${c.responseCode}")
        return JSONObject(c.inputStream.bufferedReader().readText())
    }

    /** Respaldo: Whisper transcribe y un modelo de Groq contesta. Devuelve el mismo formato que Gemini. */
    private fun askGroq(key: String, text: String, wav: ByteArray?): String {
        var said = text
        if (wav != null) {
            val b = "jarvis" + System.currentTimeMillis()
            val body = ByteArrayOutputStream()
            fun put(x: String) = body.write(x.toByteArray())
            listOf("model" to "whisper-large-v3-turbo", "language" to "es").forEach { (k, v) -> put("--$b\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n") }
            put("--$b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"voz.wav\"\r\nContent-Type: audio/wav\r\n\r\n"); body.write(wav); put("\r\n--$b--\r\n")
            said = groqPost("https://api.groq.com/openai/v1/audio/transcriptions", key, "multipart/form-data; boundary=$b", body.toByteArray()).optString("text").trim()
            if (said.isEmpty()) return "OIDO: \nRESP: "
        }
        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", brainPrompt("")))
        chat.toList().forEach { (role, tx) -> msgs.put(JSONObject().put("role", if (role == "model") "assistant" else "user").put("content", tx)) }
        if (wav != null || chat.lastOrNull()?.second != said) msgs.put(JSONObject().put("role", "user").put("content", said))
        val req = JSONObject().put("model", "openai/gpt-oss-20b").put("messages", msgs).put("reasoning_effort", "low").put("max_completion_tokens", 1024)
        val out = groqPost("https://api.groq.com/openai/v1/chat/completions", key, "application/json", req.toString().toByteArray())
            .getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content").replace(Regex("[*_#`]"), "").trim()
        if (out.isEmpty()) throw IllegalStateException("respuesta vacía")
        if (wav != null) return "OIDO: ${said.replace("\n", " ")}\nRESP: $out"
        chat.add("user" to said); chat.add("model" to out); return out
    }

    private fun askGeminiOnce(key: String, text: String, wav: ByteArray? = null): String {
        if (wav == null) { chat.add("user" to text); while (chat.size > 8) chat.removeAt(0) }
        val contents = org.json.JSONArray()
        chat.forEach { (role, tx) -> contents.put(JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", tx)))) }
        if (wav != null) contents.put(JSONObject().put("role", "user").put("parts", JSONArray()
            .put(JSONObject().put("text", "(audio de David)"))
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/wav").put("data", android.util.Base64.encodeToString(wav, android.util.Base64.NO_WRAP))))))
        val voiceNote = if (wav != null) "El mensaje de David llega como AUDIO. Responde SIEMPRE en exactamente dos líneas: la primera empieza por «OIDO: » y es la transcripción literal de lo que dijo (vacía si no hay voz clara); la segunda empieza por «RESP: » y es tu respuesta normal o la línea CMD: según las reglas siguientes. " else ""
        val body = JSONObject().put("contents", contents)
            .put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put("thinkingBudget", 0)).put("maxOutputTokens", 200))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text",
                brainPrompt(voiceNote)))))
        var last = "sin conexión"
        val limit = System.currentTimeMillis() + 7000 // pasar rápido a Groq si Gemini se demora, en vez de hacer esperar a David
        for (model in gModels()) {
            val left = (limit - System.currentTimeMillis()).toInt()
            if (left < 1500) break
            try {
                val c = java.net.URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.connectTimeout = minOf(3000, left); c.readTimeout = minOf(5000, left); c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-goog-api-key", key)
                c.outputStream.use { it.write(gemBody(body, model).toString().toByteArray()) }
                val code = c.responseCode
                if (code == 200) {
                    val j = JSONObject(c.inputStream.bufferedReader().readText())
                    val parts = j.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                    val sb = StringBuilder(); for (i in 0 until parts.length()) sb.append(parts.getJSONObject(i).optString("text"))
                    val ans = sb.toString().trim()
                    if (ans.isNotEmpty()) { bp().edit().putString("gm", model).apply(); if (wav == null) chat.add("model" to ans); return ans }
                    last = "respuesta vacía"; continue
                }
                val err = try { JSONObject(c.errorStream.bufferedReader().readText()).getJSONObject("error").optString("message").take(90) } catch (e: Exception) { "" }
                last = "$code $model · $err"
                if (code == 400 && err.contains("API key", true)) { if (wav == null) chat.removeLastOrNull(); return "Esa clave de Gemini no es válida. Di «configurar cerebro» para cambiarla" }
            } catch (e: Exception) { last = "red: " + (e.message ?: e.javaClass.simpleName).take(60) }
        }
        if (wav == null) chat.removeLastOrNull()
        return "Gemini no responde ($last)"
    }

    private fun keyDialog() {
        val g = android.widget.EditText(this); g.hint = "Clave de Gemini (vacío = no cambiar)"; g.setSingleLine(true)
        val q = android.widget.EditText(this); q.hint = "Clave de Groq, respaldo (opcional)"; q.setSingleLine(true)
        val box = android.widget.LinearLayout(this); box.orientation = android.widget.LinearLayout.VERTICAL; box.addView(g); box.addView(q)
        android.app.AlertDialog.Builder(this).setTitle("Cerebro de Jarvis")
            .setMessage("Gemini: aistudio.google.com/apikey\nRespaldo: console.groq.com/keys\nCon el respaldo, si Gemini falla, tu voz y la orden van a Groq.")
            .setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val e = getSharedPreferences("brain", MODE_PRIVATE).edit()
                g.text.toString().trim().let { if (it.isNotEmpty()) e.putString("gk", it) }
                q.text.toString().trim().let { if (it.isNotEmpty()) e.putString("qk", it) }
                e.apply(); Toast.makeText(this, "Guardado", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun js(code: String) { if (code.startsWith("window.onHeardErr")) Report.add(this, "voz: " + code.substringAfter("onHeardErr(").removeSuffix(")")); runOnUiThread { web.evaluateJavascript(code, null) } }

    private val iconCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Icono 96px en base64, con caché en memoria y en disco (así el cajón abre con todo ya listo). */
    private fun iconFor(pkg: String): String {
        iconCache[pkg]?.let { return it }
        return try {
            val stamp = try { packageManager.getPackageInfo(pkg, 0).lastUpdateTime } catch (e: Exception) { 0L }
            val dir = java.io.File(filesDir, "icons"); dir.mkdirs()
            val f = java.io.File(dir, "$pkg-$stamp.png")
            val bytes = if (f.exists()) f.readBytes() else {
                val d = packageManager.getApplicationIcon(pkg)
                val sz = 96
                val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
                d.setBounds(0, 0, sz, sz); d.draw(Canvas(bmp))
                val out = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
                dir.listFiles { x -> x.name.startsWith("$pkg-") }?.forEach { it.delete() }
                out.toByteArray().also { f.writeBytes(it) }
            }
            ("data:image/png;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)).also { iconCache[pkg] = it }
        } catch (e: Exception) { "" }
    }

    private fun preloadIcons() {
        Thread {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0).forEach { iconFor(it.activityInfo.packageName) }
            } catch (e: Exception) {}
        }.start()
    }

    inner class Bridge {

        @JavascriptInterface
        fun info(): String {
            val o = JSONObject()
            val st = StatFs(Environment.getDataDirectory().path)
            o.put("isHome", try { packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == packageName } catch (e: Exception) { true })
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
            if (perm) {
                val arr = JSONArray()
                val lastTimes = NotifService.lastTimeByPkg()
                NotifService.byPkg().entries.sortedByDescending { it.value }.take(4).forEach { (pkg, n) ->
                    val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
                    val it2 = JSONObject().put("app", label).put("n", n)
                    lastTimes[pkg]?.let { it2.put("lastMs", it) }
                    arr.put(it2)
                }
                o.put("byApp", arr)
                // qué dicen los avisos más recientes (David lo pidió explícitamente, dic/2026)
                val recent = JSONArray()
                NotifService.recent(6).forEach { recent.put(it) }
                o.put("recent", recent)
            }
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
        fun permGo() { runOnUiThread { permAsked.clear(); permRtAsked = false; permNext() } }

        @JavascriptInterface
        fun permSkip() { runOnUiThread { permRun = false; getSharedPreferences("act", MODE_PRIVATE).edit().putString("permsDismiss", curVer()).apply(); js("window.hidePerms&&hidePerms()") } }

        @JavascriptInterface
        fun listen() { runOnUiThread { try { tts?.stop() } catch (_: Exception) {}; followN = 0; quietNext = false; followUp = false; askState?.let { }; startListen() } }

        @JavascriptInterface
        fun cmd(t: String): String = try { val r = runCommand(t); if (r == "__ASK__") "No sé hacer eso" else r } catch (e: Exception) { "No pude hacerlo" }

        @JavascriptInterface
        fun stopListen() { runOnUiThread { this@MainActivity.stopListen() } }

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
        fun mediaFull(): String {
            val o = JSONObject(); val c = activeMedia() ?: return o.put("active", false).toString()
            val md = c.metadata; val ps = c.playbackState
            o.put("active", true)
            o.put("title", md?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) ?: "")
            o.put("artist", md?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST) ?: "")
            o.put("playing", ps?.state == android.media.session.PlaybackState.STATE_PLAYING)
            val dur = md?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            var pos = ps?.position ?: 0L
            if (ps != null && ps.state == android.media.session.PlaybackState.STATE_PLAYING) pos += ((android.os.SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime) * ps.playbackSpeed).toLong()
            o.put("dur", dur); o.put("pos", pos.coerceIn(0, if (dur > 0) dur else pos))
            o.put("pkg", c.packageName)
            // Android no expone getShuffleMode()/getRepeatMode() en la MediaController pública
            // (solo existen, ocultos, en la plataforma); por eso Jarvis no puede saber ni cambiar
            // el estado real de aleatorio/repetir de la app de música. Se deja en false/0 para
            // ser honesto: el botón en pantalla avisa de esta limitación en vez de fingir que funciona.
            o.put("shuffle", false); o.put("repeat", 0)
            return o.toString()
        }

        // Para que David pueda, con un toque, sacar a su app de música de la optimización de
        // batería de su Honor sin tener que buscarla en Ajustes: abre la pantalla de la app
        // (la que esté sonando ahora mismo, o Namida si no hay nada activo).
        @JavascriptInterface
        fun mediaAppSettings(): Boolean {
            val pkg = activeMedia()?.packageName ?: NAMIDA_PKG
            return try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (e: Exception) { false }
        }

        @JavascriptInterface
        fun mediaArt(): String {
            val c = activeMedia() ?: return ""
            val md = c.metadata ?: return ""
            val b = md.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART) ?: return ""
            val sc = Bitmap.createScaledBitmap(b, 300, 300, true)
            val bo = java.io.ByteArrayOutputStream(); sc.compress(Bitmap.CompressFormat.JPEG, 82, bo)
            return "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
        }

        /** Botones propios que declara la app que está sonando (p. ej. aleatorio/repetir/me gusta en Namida),
         *  leídos en vivo de su MediaSession — nada fijo a una app, si la app no declara nada no sale nada. */
        @JavascriptInterface
        fun mediaActions(): String {
            val arr = JSONArray()
            val c = activeMedia() ?: return arr.toString()
            val ps = c.playbackState ?: return arr.toString()
            val pkg = try { c.packageName } catch (_: Exception) { null }
            val res = if (pkg != null) try { packageManager.getResourcesForApplication(pkg) } catch (_: Exception) { null } else null
            for (ca in ps.customActions) {
                val o = JSONObject().put("action", ca.action).put("label", ca.name?.toString() ?: "")
                try {
                    if (res != null && ca.icon != 0) {
                        val d = res.getDrawable(ca.icon, null)
                        if (d != null) {
                            val sz = 64
                            val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
                            val cv = Canvas(bmp)
                            d.setBounds(0, 0, sz, sz)
                            d.setTint(Color.parseColor("#FFD27A"))
                            d.draw(cv)
                            val bo = java.io.ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.PNG, 100, bo)
                            o.put("icon", "data:image/png;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP))
                        }
                    }
                } catch (_: Exception) {}
                arr.put(o)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun mediaCustomCmd(action: String) { try { activeMedia()?.transportControls?.sendCustomAction(action, null) } catch (_: Exception) {} }

        // --- widget nativo de la app que está sonando (p.ej. Namida), alojado dentro del panel 2 ---
        @JavascriptInterface
        fun mediaWidgetInfo(): String {
            val o = JSONObject()
            try {
                val pkg = activeMedia()?.packageName ?: return o.put("has", false).toString()
                val mgr = getSystemService(Context.APPWIDGET_SERVICE) as AppWidgetManager
                val infos = mgr.getInstalledProvidersForPackage(pkg, android.os.Process.myUserHandle())
                val info = infos.firstOrNull() ?: return o.put("has", false).toString()
                val already = getSharedPreferences("jarvis", MODE_PRIVATE).getInt("namidaWidgetId", -1) != -1
                o.put("has", true).put("pkg", pkg).put("label", info.loadLabel(packageManager).toString()).put("bound", already)
            } catch (_: Exception) { o.put("has", false) }
            return o.toString()
        }

        @JavascriptInterface
        fun mediaWidgetBind() {
            runOnUiThread {
                try {
                    val pkg = activeMedia()?.packageName ?: run { js("window.onNamidaWidget&&onNamidaWidget(false,'sin reproduccion activa')"); return@runOnUiThread }
                    val mgr = getSystemService(Context.APPWIDGET_SERVICE) as AppWidgetManager
                    val info = mgr.getInstalledProvidersForPackage(pkg, android.os.Process.myUserHandle()).firstOrNull()
                        ?: run { js("window.onNamidaWidget&&onNamidaWidget(false,'sin widget')"); return@runOnUiThread }
                    val id = widgetHost.allocateAppWidgetId()
                    if (mgr.bindAppWidgetIdIfAllowed(id, info.provider)) {
                        getSharedPreferences("jarvis", MODE_PRIVATE).edit().putInt("namidaWidgetId", id).apply()
                        attachWidget(id, info)
                        js("window.onNamidaWidget&&onNamidaWidget(true)")
                    } else {
                        pendingWidgetProvider = info
                        val bindIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND).apply {
                            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                            putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
                        }
                        @Suppress("DEPRECATION") startActivityForResult(bindIntent, 42)
                    }
                } catch (e: Exception) { js("window.onNamidaWidget&&onNamidaWidget(false,'error')") }
            }
        }

        @JavascriptInterface
        fun mediaWidgetUnbind() {
            runOnUiThread {
                try {
                    val id = getSharedPreferences("jarvis", MODE_PRIVATE).getInt("namidaWidgetId", -1)
                    widgetView?.let { root.removeView(it) }
                    widgetView = null
                    if (id != -1) { widgetHost.deleteAppWidgetId(id) }
                    getSharedPreferences("jarvis", MODE_PRIVATE).edit().remove("namidaWidgetId").apply()
                } catch (_: Exception) {}
            }
        }

        // rect en px CSS (mismas unidades que dp aquí, el WebView no usa zoom) del hueco donde debe caber el widget
        @JavascriptInterface
        fun mediaWidgetShow(rectJson: String) {
            runOnUiThread {
                try {
                    lastWidgetRect = JSONObject(rectJson)
                    widgetView?.let { placeWidget(it, lastWidgetRect!!) }
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun mediaWidgetHideView() { runOnUiThread { widgetView?.visibility = View.GONE } }

        @JavascriptInterface
        fun mediaWidgetShowView() { runOnUiThread { widgetView?.visibility = View.VISIBLE } }

        @JavascriptInterface
        fun mediaCmd(cmd: String) {
            val c = activeMedia() ?: return
            when {
                cmd == "prev" -> c.transportControls.skipToPrevious()
                cmd == "next" -> c.transportControls.skipToNext()
                cmd.startsWith("seek:") -> c.transportControls.seekTo(cmd.substring(5).toLongOrNull() ?: 0L)
                // Android no deja a un launcher leer ni cambiar el aleatorio/repetir real de otra
                // app (esos métodos existen en la plataforma pero están ocultos para apps de
                // terceros); por eso aquí no se hace nada: el botón en pantalla avisa de esto.
            }
        }

        // Volumen real de música del teléfono (stream de música), no un control falso.
        @JavascriptInterface
        fun mediaVolume(): String {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            val cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            return JSONObject().put("cur", cur).put("max", max).toString()
        }

        @JavascriptInterface
        fun mediaSetVolume(v: Int) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, v, 0)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun focusState(): String = JSONObject().put("on", bp().getBoolean("focusOn", false)).put("since", bp().getLong("focusSince", 0)).toString()

        @JavascriptInterface
        fun focus(on: Boolean): String { var r = ""; val l = java.util.concurrent.CountDownLatch(1); runOnUiThread { r = setFocus(on); l.countDown() }; l.await(); return r }

        @JavascriptInterface
        fun ideas(): String = bp().getString("ideas", "[]") ?: "[]"

        @JavascriptInterface
        fun addIdea(t: String) { this@MainActivity.addIdea(t) }

        @JavascriptInterface
        fun delIdea(i: Int) {
            val a = try { JSONArray(bp().getString("ideas", "[]")) } catch (e: Exception) { return }
            val n = JSONArray(); for (k in 0 until a.length()) if (k != i) n.put(a.get(k))
            bp().edit().putString("ideas", n.toString()).apply()
        }

        @JavascriptInterface
        fun ask(id: String, title: String, initial: String) {
            runOnUiThread {
                val et = android.widget.EditText(this@MainActivity); et.setText(initial); et.setSelectAllOnFocus(true); et.setSingleLine(true)
                android.app.AlertDialog.Builder(this@MainActivity).setTitle(title).setView(et)
                    .setPositiveButton("Guardar") { _, _ -> js("window.onAsk&&onAsk(${q(id)},${q(et.text.toString().trim())})") }
                    .setNegativeButton("Cancelar", null).show()
            }
        }

        /** Un solo diálogo con los 3 campos del agua a la vez (vasos/día, hora inicio, hora fin),
         *  en vez de 3 preguntas seguidas. */
        @JavascriptInterface
        fun askWater(target: String, startH: String, endH: String) {
            runOnUiThread {
                val ctx = this@MainActivity
                val pad = (18 * resources.displayMetrics.density).toInt()
                val padSm = (4 * resources.displayMetrics.density).toInt()
                val ll = android.widget.LinearLayout(ctx)
                ll.orientation = android.widget.LinearLayout.VERTICAL
                ll.setPadding(pad, padSm, pad, 0)
                fun field(label: String, value: String): android.widget.EditText {
                    val tv = android.widget.TextView(ctx); tv.text = label; tv.setPadding(0, pad, 0, padSm)
                    ll.addView(tv)
                    val et = android.widget.EditText(ctx); et.setText(value); et.setSelectAllOnFocus(true); et.setSingleLine(true)
                    et.inputType = android.text.InputType.TYPE_CLASS_NUMBER
                    ll.addView(et)
                    return et
                }
                val eTarget = field("Meta de agua al día (litros)", target)
                eTarget.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                val eStart = field("Empezar a recordarme a las (0-23)", startH)
                val eEnd = field("Dejar de recordarme a las (0-23)", endH)
                android.app.AlertDialog.Builder(ctx).setTitle("Recordatorio de agua").setView(ll)
                    .setPositiveButton("Guardar") { _, _ ->
                        js("window.onAskWater&&onAskWater(${q(eTarget.text.toString().trim())},${q(eStart.text.toString().trim())},${q(eEnd.text.toString().trim())})")
                    }
                    .setNegativeButton("Cancelar", null).show()
            }
        }

        // "Play siempre listo": si ya hay una app de música con sesión activa, la controla
        // directo (pausa/reanuda). Si NO hay ninguna, delega en resumeKnownMusic() (ver más
        // abajo, junto a chain()) para intentar el botón de medios directo o abrir la app.
        @JavascriptInterface
        fun mediaToggle(): String {
            val c = activeMedia()
            if (c != null) {
                if (c.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING) c.transportControls.pause()
                else c.transportControls.play()
                return "ok"
            }
            return resumeKnownMusic()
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
            Report.add(this@MainActivity, "pantalla: " + msg.take(160))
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
                // un evento de "todo el día" se guarda con fecha en UTC, no como un instante real;
                // hay que convertirlo primero a la fecha local de verdad, o parece de ayer o de mañana según la zona horaria
                val startOfToday = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                val endOfToday = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59); set(Calendar.SECOND, 59)
                }.timeInMillis
                val endRange = now + 14L * 24 * 3600 * 1000
                val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
                    android.content.ContentUris.appendId(it, startOfToday)
                    android.content.ContentUris.appendId(it, endRange)
                }.build()
                val cur = contentResolver.query(
                    uri,
                    arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY),
                    null, null, CalendarContract.Instances.BEGIN + " ASC"
                )
                var today = 0
                var first: JSONObject? = null
                val list = JSONArray()
                cur?.use {
                    while (it.moveToNext()) {
                        val allDay = it.getInt(3) == 1
                        var begin = it.getLong(1); val end = it.getLong(2)
                        if (allDay) {
                            val u = Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply { timeInMillis = begin }
                            begin = Calendar.getInstance().apply {
                                set(u.get(Calendar.YEAR), u.get(Calendar.MONTH), u.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
                                set(Calendar.MILLISECOND, 0)
                            }.timeInMillis
                            if (begin < startOfToday) continue // ya pasó
                        } else {
                            if (end < now) continue
                        }
                        if (begin <= endOfToday) today++
                        val ev = JSONObject().put("title", it.getString(0) ?: "").put("begin", begin).put("allDay", allDay)
                        if (first == null) first = ev
                        if (list.length() < 10) list.put(ev)
                    }
                }
                o.put("today", today)
                if (first != null) o.put("event", first)
                o.put("events", list)
            } catch (e: Exception) { o.put("error", e.message ?: "error") }
            return o.toString()
        }

        @JavascriptInterface
        fun requestCalendar() {
            runOnUiThread { requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), 1) }
        }

        // ---- recordatorio de agua (configurable: cuántos vasos, entre qué horas) ----
        @JavascriptInterface
        fun waterStatus(): String = Actions.waterStatus(this@MainActivity)

        @JavascriptInterface
        fun waterAdd(delta: Int) { Actions.waterAdd(this@MainActivity, delta) }

        /** Devuelve "ok" si quedó programado, o "perm" si falta el permiso de alarma exacta. */
        @JavascriptInterface
        fun waterConfig(target: Int, startH: Int, endH: Int): String =
            if (Actions.waterConfig(this@MainActivity, target, startH, endH)) "ok" else "perm"

        @JavascriptInterface
        fun waterOff() { Actions.waterOff(this@MainActivity) }

        @JavascriptInterface
        fun waterRequestPerm() { runOnUiThread { Actions.openPermission(this@MainActivity, "alarm") } }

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
        fun brainConfig() { runOnUiThread { keyDialog() } }

        @JavascriptInterface
        fun report() { runOnUiThread { Report.share(this@MainActivity) } }

        @JavascriptInterface
        fun icon(pkg: String): String = iconFor(pkg)

        @JavascriptInterface
        fun launch(pkg: String): Boolean {
            val it = packageManager.getLaunchIntentForPackage(pkg) ?: return false
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(it); return true
        }

        @JavascriptInterface
        fun dockPkg(id: String): String = dockCandidates(id).firstOrNull { packageManager.getLaunchIntentForPackage(it) != null } ?: ""

        @JavascriptInterface
        fun badges(): String { val o = JSONObject(); NotifService.byPkg().forEach { (k, v) -> o.put(k, v) }; return o.toString() }

        @JavascriptInterface
        fun launchDock(id: String): Boolean {
            val candidates = dockCandidates(id)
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
