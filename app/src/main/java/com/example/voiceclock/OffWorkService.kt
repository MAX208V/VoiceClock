package com.example.voiceclock

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * 下班提醒播报服务。
 *
 * 与 ClockService（定时报时）完全独立：
 * - 由 OffWorkReceiver 在闹钟到点时拉起
 * - 文案只有两句：「还有 N 分钟下班」/「下班时间到了」
 * - 可选「只在耳机时播报」和振动
 */
class OffWorkService : Service(), TextToSpeech.OnInitListener {
    companion object {
        private const val TAG = "OffWorkService"
        private const val CHANNEL = "off_work"
        private const val NOTIFICATION_ID = 2
        /** 服务最长存活时间，兜底防止 TTS 卡死导致通知常驻。 */
        /**
         * 服务最长存活时间，仅作为兜底。
         * 正常流程是「正文播完 -> onDone -> 停止」，这里只是防止引擎卡死导致通知常驻。
         */
        private const val MAX_ALIVE_MS = 90_000L
        /** 正文的 utteranceId。 */
        private const val TEXT_ID = "offwork:text"
    }

    private var tts: TextToSpeech? = null
    private var ready = false
    private var initialized = false
    private var stopped = false
    private var audioFocus: AudioFocusHelper? = null
    private var speechText: String? = null
    private var speechStarted = false
    private var utteranceStarted = false
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var chime: ChimePlayer? = null

    override fun onCreate() {
        super.onCreate()
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "上下班提醒", NotificationManager.IMPORTANCE_LOW)
            )
        } catch (_: Throwable) {
            // 渠道已存在时忽略
        }
        tts = TextToSpeech(this, this)
        try {
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    utteranceStarted = true
                    Log.i(TAG, "开始发声 $utteranceId")
                }

                override fun onDone(utteranceId: String?) {
                    Log.i(TAG, "发声完成 $utteranceId")
                    // 只有正文播完才收尾；前导停顿结束不算
                    if (utteranceId == TEXT_ID) {
                        handler.postDelayed({ stopSelf() }, 800L)
                    }
                }

                @Deprecated("兼容旧接口")
                override fun onError(utteranceId: String?) {
                    Log.w(TAG, "发声失败 $utteranceId")
                    if (utteranceId == TEXT_ID || utteranceId == null) {
                        handler.postDelayed({ stopSelf() }, 800L)
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    Log.w(TAG, "发声失败 $utteranceId code=$errorCode")
                    if (utteranceId == TEXT_ID || utteranceId == null) {
                        handler.postDelayed({ stopSelf() }, 800L)
                    }
                }
            })
        } catch (error: Throwable) {
            Log.w(TAG, "设置发声监听失败", error)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 关键：必须最先调用 startForeground。
        // 之前把「总开关关闭」的判断放在它前面，试听时若开关没开就直接 stopSelf()，
        // 系统会在 5 秒后抛 ForegroundServiceDidNotStartInTimeException 导致闪退。
        startForeground(NOTIFICATION_ID, notification("上下班提醒"))

        val settings = OffWorkSettingsStorage.load(this)
        // 试听不依赖总开关；只有正式到点提醒才检查开关
        val preview = intent?.getBooleanExtra("preview", false) == true
        if (!preview && !settings.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }

        val kindName = intent?.getStringExtra("kind")
        val kind = runCatching { ReminderKind.valueOf(kindName ?: "") }.getOrNull() ?: ReminderKind.ON_END
        val minutes = intent?.getIntExtra("minutes", 0) ?: 0
        speechText = kind.text(minutes)
        Log.i(TAG, "触发提醒 kind=$kind text=$speechText")

        // 按播放设备策略决定「是否出声、是否振动」（判定逻辑为纯函数，有单测覆盖）
        val headset = OutputHelper.isHeadsetConnected(this)
        val decision = settings.decideOutput(headset)
        val shouldSpeak = decision.speak
        val shouldVibrate = decision.vibrate
        Log.i(TAG, "设备策略=${settings.devicePolicy} 耳机=$headset 播报=$shouldSpeak 振动=$shouldVibrate")

        acquireWakeLock()
        holdFor(MAX_ALIVE_MS)

        // 休息与上下班使用各自的振动模式，便于不看手机也能分辨提醒类型
        if (shouldVibrate) OutputHelper.vibrate(this, settings.vibrateModeFor(kind))

        if (!shouldSpeak) {
            // 不出声：振动已完成，直接收尾
            Log.i(TAG, "按设备策略跳过语音播报")
            handler.postDelayed({ stopSelf() }, if (shouldVibrate) 1_200L else 100L)
            return START_NOT_STICKY
        }

        // 申请音频焦点并跟随系统路由（耳机/蓝牙）；这里不压低其他应用，
        // 提醒很短，避免打断用户正在听的音乐
        audioFocus?.request(false)

        // 先播提示音，播完再念正文。与定时报时保持一致的体验。
        if (settings.chimeEnabled) {
            val player = chime ?: ChimePlayer(applicationContext).also { chime = it }
            player.play(settings.chimeSource, settings.chimeUri, 0) {
                handler.post {
                    if (stopped) return@post
                    player.lastProblem?.let { Log.w(TAG, "提示音回退：$it") }
                    // TTS 可能还在初始化，等 onInit 回调后再播；两边都调 maybeSpeak 保证只播一次
                    maybeSpeak()
                }
            }
        } else {
            // 不播放提示音，直接念正文
            maybeSpeak()
        }
        return START_NOT_STICKY
    }

    override fun onInit(status: Int) {
        try {
            if (status == TextToSpeech.SUCCESS) {
                val language = tts?.setLanguage(Locale.SIMPLIFIED_CHINESE)
                val languageOk = language != null && language >= TextToSpeech.LANG_AVAILABLE
                // 必须设置音频属性与语速，否则部分机型会走通话/媒体通道而听不到，
                // 或语速声音与报时页不一致。
                val helper = audioFocus ?: AudioFocusHelper(applicationContext).also { audioFocus = it }
                val configured = tts?.let { TimeSpeech.configure(it, helper) } == true
                ready = languageOk && configured
            }
        } catch (error: Throwable) {
            Log.w(TAG, "TTS 初始化异常", error)
            ready = false
        }
        initialized = true
        Log.i(TAG, "TTS 初始化 status=$status ready=$ready")
        // 只有确认不可用时才停止；能播就播，speechText 可能还没赋值，交给 maybeSpeak
        if (!ready) {
            Log.w(TAG, "语音引擎不可用，放弃本次播报")
            stopSelf()
        } else {
            maybeSpeak()
        }
    }

    /**
     * 同时等待「TTS 就绪」与「文案已赋值」两个条件。
     *
     * 之前 onInit 里直接调 speakNow()，若 TTS 初始化早于 onStartCommand，
     * speechText 还是 null，speakNow 直接 return，结果什么都不播。
     */
    private fun maybeSpeak() {
        if (stopped || speechStarted) return
        if (!initialized || !ready) return
        if (speechText == null) return
        speakNow()
    }

    /** 播报正文（只播一次）。 */
    private fun speakNow() {
        if (stopped || speechStarted) return
        val text = speechText ?: return
        speechStarted = true
        val engine = tts
        if (engine == null) {
            Log.w(TAG, "TTS 实例为空，无法播报")
            stopSelf()
            return
        }
        try {
            // 停顿与正文合并成一句，避免「前导停顿 + QUEUE_ADD 正文」的排队竞态。
            // 之前分开两次 speak，部分引擎在前导逗号结束时就把队列清空，
            // 正文只念出开头两个字就戛然而止。
            ThemeSettings.applyVoice(this, engine)
            val result = engine.speak(
                TimeSpeech.LEAD_TEXT + text,
                TextToSpeech.QUEUE_FLUSH,
                null,
                TEXT_ID
            )
            Log.i(TAG, "播报「$text」result=$result lang=${engine.voice?.locale}")
            if (result != TextToSpeech.SUCCESS) {
                Log.w(TAG, "TTS 拒绝播报，result=$result")
            }
            // 若 6 秒内引擎没有真正开始发声，说明静默失败，记日志便于排查
            handler.postDelayed({
                if (!utteranceStarted) Log.w(TAG, "6 秒内未开始发声，可能是引擎静默失败")
            }, 6_000L)
        } catch (error: Throwable) {
            Log.w(TAG, "播报失败", error)
            stopSelf()
        }
    }

    /**
     * 当前**实际**是否有耳机/蓝牙在出声。
     *
     * 注意不能只看 GET_DEVICES_OUTPUTS 里是否存在蓝牙设备：
     * 只要系统里存在已配对的 A2DP 设备（例如已关机但仍在列表中的耳机、
     * 车机、手表），该接口也会把它列出来，导致明明在用扬声器却判定为「有耳机」，
     * 于是「仅扬声器只振动」模式失效、仍然出声。
     *
     * 因此改为读取系统**当前生效的输出路由**（系统已为我们选好的设备），
     * 只有当真正播放到耳机类设备时才算「有耳机」。
     */
    private fun acquireWakeLock() {
        try {
            val manager = getSystemService(PowerManager::class.java) ?: return
            wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voiceclock:offwork")
                .apply { acquire(MAX_ALIVE_MS) }
        } catch (_: Throwable) {
            // 拿不到锁也能尝试播报
        }
    }

    private fun holdFor(millis: Long) {
        handler.postDelayed({ stopSelf() }, millis)
    }

    private fun notification(title: String): Notification {
        val pending = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(speechText ?: "正在播报提醒")
            .setContentIntent(pending)
            .setOngoing(true)
        // 通知图标跟随设置里选中的应用图标变体同步切换
        AppIcon.applyToNotification(this, builder)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopped = true
        // 注意：这里不重排下一次。重排由 OffWorkReceiver 在拉起服务之前完成，
        // 因为服务可能因「仅耳机模式跳过」或系统回收而提前结束，
        // 放在这里会造成「跳过→重排→再次触发」的反复循环。
        handler.removeCallbacksAndMessages(null)
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {
            // 忽略
        }
        tts = null
        try {
            chime?.release()
        } catch (_: Throwable) {
            // 忽略
        }
        chime = null
        try {
            audioFocus?.release()
        } catch (_: Throwable) {
            // 忽略
        }
        audioFocus = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
            // 忽略
        }
        wakeLock = null
        super.onDestroy()
    }
}
