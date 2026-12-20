package com.example.voiceclock

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.util.Log
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ClockService : Service(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var initialized = false
    private var pendingSpeech: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private var schedule = Schedule()
    private var next: ZonedDateTime? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val tracker = SpeechTracker()
    private var activeId: String? = null
    private var problem: String? = null
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private var buildToken = 0
    private var workTimeout: Runnable? = null
    private var audioFocus: AudioFocusHelper? = null
    private var chime: ChimePlayer? = null

    private val speechTimeout = Runnable {
        val current = activeId
        if (current != null) {
            tracker.fail(current)
            activeId = null
        }
        pendingSpeech = null
        chime?.release()
        tts?.stop()
        problem = "语音播放超时，请检查中文语音和后台运行设置"
        releaseWakeLock()
        updateNotification()
    }

    override fun onCreate() {
        super.onCreate()
        audioFocus = AudioFocusHelper(applicationContext)
        chime = ChimePlayer(applicationContext)
        try {
            SpeechHistory(this).use { it.clearExpired() }
        } catch (_: Throwable) {
            // 历史库异常不得阻止服务启动
        }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("voice_clock", "语音报时", NotificationManager.IMPORTANCE_LOW)
            )
        } catch (_: Throwable) {
            // 通知渠道创建失败不致命
        }
        tts = TextToSpeech(this, this)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) = Unit

            override fun onDone(utteranceId: String) {
                // 前导停顿不记录，也不触发结束逻辑。
                if (TimeSpeech.isAuxiliary(utteranceId)) return
                tracker.finish(utteranceId)?.let { record ->
                    try {
                        SpeechHistory(this@ClockService).use { it.add(record) }
                    } catch (_: Throwable) {
                        // 写入历史失败不影响播报流程
                    }
                }
                handler.post { finished(utteranceId, null) }
            }

            override fun onError(utteranceId: String) {
                if (TimeSpeech.isAuxiliary(utteranceId)) return
                val id = TimeSpeech.speechId(utteranceId)
                tracker.fail(id)
                handler.post { finished(id, "报时失败，请检查系统语音设置") }
            }

            override fun onStop(utteranceId: String, interrupted: Boolean) {
                if (TimeSpeech.isAuxiliary(utteranceId)) return
                val id = TimeSpeech.speechId(utteranceId)
                tracker.fail(id)
                handler.post { finished(id, "报时被中断") }
            }
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.enabled(this)) { ClockAlarms.cancel(this); stopSelf(); return START_NOT_STICKY }
        // 图标变体切换后只刷新常驻通知，不重置排程锚点、不重登闹钟
        if (intent?.action == REFRESH_NOTIFICATION) {
            return try {
                schedule = Settings.load(this)
                next = ClockAlarms.next(this)
                val updated = notification()
                startForeground(1, updated)
                // 同 ID notify 是更新已显示通知的可靠路径（个别机型只调
                // startForeground 不刷新已挂出的通知图标）
                getSystemService(NotificationManager::class.java).notify(1, updated)
                START_STICKY
            } catch (_: Throwable) {
                START_STICKY
            }
        }
        return try {
            schedule = Settings.load(this)
            next = ClockAlarms.next(this)
            startForeground(1, notification())
            val now = ZonedDateTime.now()
            val prefs = getSharedPreferences("settings", MODE_PRIVATE)
            val reset = intent?.action == START || intent?.action == RELOAD
            val savedAnchor = prefs.getLong("anchor", 0)
            val anchor = if (reset || savedAnchor == 0L) now
            else Instant.ofEpochMilli(savedAnchor).atZone(ZoneId.systemDefault())
            if (reset || savedAnchor == 0L) {
                prefs.edit().putLong("anchor", anchor.toInstant().toEpochMilli()).apply()
            }
            val alarmDue = intent?.getLongExtra("due", 0) ?: 0
            val knownNext = next
            val validAlarm = intent?.action == ALARM && alarmDue != 0L && knownNext != null &&
                alarmDue == knownNext.toInstant().toEpochMilli() && !now.isBefore(knownNext)
            val speak = (intent?.action == START || validAlarm) && schedule.allows(now)
            // Ignore old alarm deliveries after stop/reload and consume a due alarm only once.
            val nextRun = next
            if (reset || validAlarm || nextRun == null || !nextRun.isAfter(now) || intent?.action == RESCHEDULE) {
                next = schedule.next(now, anchor)
            }
            // Re-register even a future persisted alarm: package updates or OS cleanup may have removed it.
            if (!ClockAlarms.schedule(this, next)) {
                next = null
                problem = "请打开应用，允许“闹钟和提醒”权限后恢复报时"
            } else {
                problem = null
            }
            if (speak) {
                holdForSpeech()
                pendingSpeech = if (intent?.action == START) "开启报时" else "自动报时"
                if (ready) {
                    announce()
                } else if (initialized) {
                    pendingSpeech = null
                    problem = "中文语音不可用，请检查系统语音设置"
                    releaseWakeLock()
                }
            }
            updateNotification()
            START_STICKY
        } catch (error: Throwable) {
            problem = "服务启动异常：${error.message}"
            updateNotification()
            START_STICKY
        }
    }

    override fun onInit(status: Int) {
        initialized = true
        try {
            if (status == TextToSpeech.SUCCESS) {
                val language = tts?.setLanguage(Locale.SIMPLIFIED_CHINESE)
                val helper = audioFocus ?: AudioFocusHelper(applicationContext).also { audioFocus = it }
                ready = language != null && language >= TextToSpeech.LANG_AVAILABLE &&
                    tts?.let { TimeSpeech.configure(it, helper) } == true
            }
        } catch (_: Throwable) {
            ready = false
        }
        if (pendingSpeech != null) {
            if (ready) {
                announce()
            } else {
                pendingSpeech = null
                problem = "中文语音不可用，请检查系统语音设置"
                releaseWakeLock()
            }
        }
        updateNotification()
    }

    /**
     * 播报：先在后台线程取天气（带超时），再拼装「时间 + 天气 + 节气」，
     * 然后先播提示音，提示音结束后才送入 TTS。
     */
    private fun announce() {
        val source = pendingSpeech ?: return
        pendingSpeech = null
        val now = ZonedDateTime.now()
        if (!schedule.allows(now)) { releaseWakeLock(); return }
        activeId?.let(tracker::fail)
        activeId = null
        val token = ++buildToken
        val extras = Settings.extras(this)

        // 所有内容都关闭时不播提示音、也不念空句子，避免无意义打扰
        if (!extras.hasTimeContent && !extras.hasWeatherContent && !extras.solarTermEnabled) {
            releaseWakeLock()
            return
        }

        // 整体超时兜底：定位 + 网络不应无限等待。
        val timeout = Runnable {
            if (token == buildToken && activeId == null) {
                beginPlayback(
                    composeSentence(now, null, extras),
                    source, now, extras, token
                )
            }
        }
        workTimeout = timeout
        handler.postDelayed(timeout, 12_000)

        io.execute {
            // 总开关或全部细节都关闭时，不定位也不请求网络
            val weather = if (extras.hasWeatherContent) resolveWeather(extras) else null
            val fallback = if (weather == null) cachedWeatherSentence(extras) else null
            handler.post {
                if (token != buildToken) return@post
                workTimeout?.let { handler.removeCallbacks(it) }
                if (activeId != null) return@post
                val text = composeSentence(now, weather, extras, fallback)
                beginPlayback(text, source, now, extras, token)
            }
        }
    }

    /** 先播提示音，播完后才开始 TTS 正文。token 用于丢弃过期的播报请求。 */
    private fun beginPlayback(text: String, source: String, now: ZonedDateTime, extras: Extras, token: Int) {
        if (activeId != null || token != buildToken) return

        // 按播放设备策略决定「是否出声」。与上下班提醒共用同一套判定逻辑：
        // - 仅耳机播报：没有耳机就完全静默
        // - 耳机播报、扬声器只振动：没有耳机时不发声，改为振动提示
        val headset = OutputHelper.isHeadsetConnected(this)
        val decision = extras.decideOutput(headset)
        if (!decision.speak) {
            Log.i(TAG, "设备策略=${extras.devicePolicy} 耳机=$headset -> 跳过语音")
            if (decision.vibrate) {
                OutputHelper.vibrate(this, extras.vibrateMode)
                // 给振动留出时间再收尾，否则服务立即销毁会打断振动
                handler.postDelayed({ finishedSilently(token) }, 1_200L)
            } else {
                finishedSilently(token)
            }
            return
        }

        // 申请 duck 焦点：duck=false 时完全不干预其他应用。
        audioFocus?.request(extras.duckOthers)
        val player = chime
        if (player == null) {
            speakText(text, source, now, token)
            return
        }
        player.play(extras) {
            handler.post {
                player.lastProblem?.let { android.util.Log.w("ClockService", "提示音回退：$it") }
                if (token != buildToken) return@post
                speakText(text, source, now, token)
            }
        }
    }

    /** 不出声时收尾：释放唤醒锁、更新通知，保持与正常播报一致的清理。 */
    private fun finishedSilently(token: Int) {
        if (token != buildToken) return
        workTimeout?.let { handler.removeCallbacks(it) }
        audioFocus?.release()
        releaseWakeLock()
        updateNotification()
    }

    /** 按当前开关组装完整播报语句。 */
    private fun composeSentence(
        now: ZonedDateTime,
        weather: WeatherClient.Weather?,
        extras: Extras,
        weatherFallback: String? = null
    ): String {
        val timeSentence = BroadcastText.timeSentence(now, extras)
        val weatherSentence = BroadcastText.weatherSentence(
            weather,
            extras,
            extras.placeName.takeIf { it.isNotBlank() }
        ) ?: weatherFallback
        val termSentence = if (extras.solarTermEnabled) solarTerm(extras, now) else null
        return BroadcastText.build(timeSentence, weatherSentence, termSentence)
    }

    private fun solarTerm(extras: Extras, now: ZonedDateTime): String? {
        if (!extras.solarTermEnabled) return null
        return try {
            SolarTerms.infoFor(now.toLocalDate(), now.zone).speech
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 在后台线程调用。返回天气对象，供 BroadcastText 按开关裁剪字段。
     * 获取失败时返回 null，由 [cachedWeatherSentence] 用缓存文本兜底。
     */
    private fun resolveWeather(extras: Extras): WeatherClient.Weather? {
        return try {
            var lat = extras.latitude
            var lon = extras.longitude

            // 自动定位：缓存超过 3 小时或从未定位时重新定位
            val stale = System.currentTimeMillis() - Settings.locationTimestamp(this) > 3 * 3600_000L
            if (extras.autoLocate && LocationHelper.hasPermission(this) && (stale || !extras.hasLocation)) {
                val latch = CountDownLatch(1)
                val holder = AtomicReference<LocationHelper.Point?>(null)
                handler.post {
                    LocationHelper.request(this, 6_000L) { p ->
                        holder.set(p)
                        latch.countDown()
                    }
                }
                try { latch.await(7, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
                val point = holder.get()
                if (point != null) {
                    lat = point.latitude
                    lon = point.longitude
                    Settings.saveLocation(this, lat, lon)
                }
            }

            if (lat.isNaN() || lon.isNaN()) return null

            val result = WeatherClient.fetch(lat, lon)
            result.getOrNull()?.also { weather ->
                // 缓存完整描述，作为下次失败的兜底
                Settings.saveCachedWeather(this, weather.speech(extras.placeName.takeIf { it.isNotBlank() }))
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** 天气获取失败时的兜底语句（用上次缓存的完整描述）。 */
    private fun cachedWeatherSentence(extras: Extras): String? {
        if (!extras.hasWeatherContent) return null
        val cached = Settings.cachedWeather(this)
        return cached.takeIf { it.isNotBlank() }?.let { BroadcastText.simpleWeatherSentence(it) }
    }

    private fun speakText(text: String, source: String, now: ZonedDateTime, token: Int) {
        if (activeId != null || token != buildToken) return
        val id = tracker.begin(SpeechRecord(now, text, source))
        activeId = id
        val result = try {
            TimeSpeech.speak(tts, text, id)
        } catch (_: Throwable) {
            -1
        }
        if (result != TextToSpeech.SUCCESS) {
            tracker.fail(id)
            finished(id, "报时失败，请检查系统中文语音设置")
        }
    }

    private fun holdForSpeech() {
        releaseWakeLock()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voiceclock:speech")
            .apply { acquire(90_000) }
        handler.postDelayed(speechTimeout, 80_000)
    }

    private fun releaseWakeLock() {
        handler.removeCallbacks(speechTimeout)
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = null
    }

    private fun finished(id: String, error: String?) {
        if (id != activeId) return
        activeId = null
        problem = error
        workTimeout?.let { handler.removeCallbacks(it) }
        // 播报结束立即释放焦点，其他应用音量恢复。
        audioFocus?.release()
        releaseWakeLock()
        updateNotification()
    }

    private fun updateNotification() {
        try {
            if (Settings.enabled(this)) getSystemService(NotificationManager::class.java).notify(1, notification())
        } catch (_: Throwable) {
            // 通知更新失败不影响播报
        }
    }

    private fun notification(): Notification {
        val pending = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val nextText = next?.format(DateTimeFormatter.ofPattern("M月d日 HH:mm")) ?: "没有可用时间"
        val detail = problem ?: if (!ready) "正在准备中文语音；如无声音请检查系统语音设置"
        else "下次：$nextText"
        val modeIndex = schedule.mode.coerceIn(0, Schedule.modes.size - 1)
        val style = Notification.BigTextStyle()
            .bigText("${Schedule.modes[modeIndex]} · $detail")
        val builder = Notification.Builder(this, "voice_clock")
            .setContentTitle("语音报时已开启")
            .setContentText(detail)
            .setStyle(style)
            .setContentIntent(pending)
            .setOngoing(true)
        // 通知图标跟随设置里选中的应用图标变体同步切换；
        // 展开态默认隐藏大图标，显式设置后展开也能看到变体全图
        val largeIcon = AppIcon.applyToNotification(this, builder)
        if (largeIcon != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            style.setBigLargeIcon(largeIcon)
        }
        return builder.build()
    }

    override fun onDestroy() {
        tracker.clear()
        handler.removeCallbacksAndMessages(null)
        audioFocus?.release()
        chime?.release()
        chime = null
        releaseWakeLock()
        io.shutdownNow()
        tts?.stop()
        tts?.shutdown()
        tts = null
        // Keep the system alarm when Android reclaims the service; explicit stop cancels it in the UI.
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "ClockService"
        const val START = "com.example.voiceclock.START"
        const val RELOAD = "com.example.voiceclock.RELOAD"
        const val RESTORE = "com.example.voiceclock.RESTORE"
        const val RESCHEDULE = "com.example.voiceclock.RESCHEDULE"
        const val ALARM = "com.example.voiceclock.ALARM"
        const val REFRESH_NOTIFICATION = "com.example.voiceclock.REFRESH_NOTIFICATION"
    }
}
