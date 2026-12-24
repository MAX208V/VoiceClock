package com.example.voiceclock

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File

/**
 * 提示音播放器。
 *
 * 支持三种来源：
 * - DEFAULT：内置三声「滴」（res/raw/time_chime.wav）
 * - SYSTEM：用户从系统铃声选择器选定的铃声（URI）
 * - SILENT：不播提示音
 *
 * 使用 MediaPlayer 而不是 Ringtone，因为 MediaPlayer 能精确得知「播完了」，
 * 并且可以通过 stop() 实现按时长截断。
 *
 * 音频属性与播报一致，因此同样会跟随耳机 / 蓝牙路由。
 */
class ChimePlayer(context: Context) {

    private val appContext = context.applicationContext
    private var player: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var cutRunnable: Runnable? = null

    private var progressCallback: ((Float) -> Unit)? = null
    private var progressTick: Runnable? = null

    /** 本次实际播放时长（毫秒），用于波形进度归一化。0 表示按音频全长。 */
    private var effectiveMs: Long = 0L

    /**
     * 播放会话令牌。
     * 每次 play() 递增；异步回调（prepareAsync 的 onPrepared、onError）
     * 都要校验令牌，过期回调一律丢弃，避免上一首迟到的回调又把音频播出来。
     */
    private var session: Int = 0

    /**
     * 最近一次播放遇到的问题（用于在界面上告知用户真实原因）。
     * 每次 play() 开始时清空；系统铃声无法播放时会写明原因。
     */
    var lastProblem: String? = null
        private set

    /** 设置播放进度回调（0f..1f），用于界面波形动画。传入 null 停止回调。 */
    fun setProgressCallback(callback: ((Float) -> Unit)?) {
        progressCallback = callback
        stopProgressLoop()
        if (callback != null) startProgressLoop()
    }

    companion object {
        private const val TAG = "ChimePlayer"
        private const val PROGRESS_INTERVAL_MS = 50L
        /** 铃声缓存文件的保留时长，超过即清理。 */
        private const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
    }

    init {
        pruneCache()
    }

    /** 清理过期的铃声/波形缓存，避免长期占用存储。 */
    private fun pruneCache() {
        try {
            val now = System.currentTimeMillis()
            appContext.cacheDir.listFiles()?.forEach { file ->
                val generated = file.name.startsWith("chime_") || file.name.startsWith("wave_")
                if (generated && now - file.lastModified() > CACHE_TTL_MS) {
                    file.delete()
                }
            }
        } catch (_: Throwable) {
            // 清理失败不影响播放
        }
    }

    private fun audioAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /**
     * 播放提示音。
     * onDone 一定会被调用（播完、被截断、失败、静音），保证后续 TTS 能继续。
     * 必须在主线程调用。
     */
    fun play(extras: Extras, onDone: () -> Unit) {
        play(extras.chimeSource, extras.chimeUri, extras.chimeMaxSeconds, onDone)
    }

    /**
     * 按铃声来源直接播放。
     *
     * 抽成独立入口，让「上下班提醒」这类不持有完整 Extras 的调用方也能复用，
     * 避免为了放一个提示音去构造整个报时配置。
     */
    fun play(
        source: ChimeSource,
        uri: String,
        maxSeconds: Int,
        onDone: () -> Unit
    ) {
        release()
        lastProblem = null
        // 开启新会话，之前所有在途的异步回调都会失效
        val token = ++session
        when (source) {
            ChimeSource.SILENT -> onDone()
            ChimeSource.DEFAULT -> playRaw(builtInChimeRes(), maxSeconds, token, onDone)
            ChimeSource.SYSTEM -> {
                if (uri.isBlank()) {
                    playRaw(builtInChimeRes(), maxSeconds, token, onDone)
                } else {
                    playUri(uri, maxSeconds, token, onDone)
                }
            }
        }
    }

    /** 内置提示音：宝钗主题用红楼梦风格古筝琶音，默认主题用三声滴。 */
    private fun builtInChimeRes(): Int =
        if (ThemeSettings.isBaochai(appContext)) R.raw.chime_baochai else R.raw.time_chime

    private fun playRaw(resId: Int, maxSeconds: Int, token: Int, onDone: () -> Unit) {
        if (token != session) {
            onDone()
            return
        }
        try {
            val created = MediaPlayer.create(appContext, resId)
            if (created == null) {
                onDone()
                return
            }
            start(created, maxSeconds, token, onDone)
        } catch (error: Throwable) {
            Log.w(TAG, "播放内置提示音失败", error)
            onDone()
        }
    }

    /**
     * 把 content:// 之类的 URI 复制成本地缓存文件。
     *
     * 直接让 MediaPlayer 打开 content:// 在部分机型（缺少音频读取权限、
     * provider 返回流异常）会失败，失败后回退内置音，表现就是「试听只播默认提示音」。
     * 复制成本地文件后统一走文件路径，行为稳定，波形解码也能复用同一份字节。
     */
    private fun materializeUri(uriString: String): File? {
        return try {
            val uri = Uri.parse(uriString)
            val source: File? = if (uri.scheme == "file") {
                uri.path?.let { path -> File(path).takeIf { it.exists() && it.length() > 0L } }
            } else {
                val key = Integer.toHexString(uriString.hashCode())
                val cached = File(appContext.cacheDir, "chime_$key.dat")
                // 每次都重新读取覆盖缓存：系统铃声 URI 可能是别名
                // （如 content://settings/system/...），指向的声音会变，
                // 沿用旧缓存会播出之前的/默认的铃声，表现为「选了却还是默认音」。
                val input = appContext.contentResolver.openInputStream(uri)
                if (input == null) {
                    null
                } else {
                    // 先复制到临时文件再改名替换，避免覆盖正在播放的缓存；
                    // 复制一半失败时只删临时文件，不留残缺音频
                    val temp = File(appContext.cacheDir, "chime_$key.tmp${System.nanoTime()}")
                    try {
                        input.use { src ->
                            temp.outputStream().use { dst -> src.copyTo(dst, 64 * 1024) }
                        }
                        if (cached.exists()) cached.delete()
                        if (temp.renameTo(cached)) cached else temp
                    } catch (error: Throwable) {
                        try { temp.delete() } catch (_: Throwable) { }
                        throw error
                    }
                }
            }
            source?.takeIf { it.length() > 0L }
        } catch (error: Throwable) {
            Log.w(TAG, "系统铃声复制到缓存失败: $uriString", error)
            null
        }
    }

    private fun playUri(uriString: String, maxSeconds: Int, token: Int, onDone: () -> Unit) {
        // 先把 URI 落到本地缓存文件。content:// 直接交给 MediaPlayer，在缺少
        // 音频读取权限或 provider 行为异常的机型上会失败，而失败被回退逻辑吞掉，
        // 用户看到的就是「选了系统铃声，试听却只响内置提示音」。
        // 复制在后台线程做：铃声文件大或系统铃声服务响应慢时，
        // 不阻塞主线程界面，也不拖慢后续播报的调度。
        Thread {
            val local = materializeUri(uriString)
            handler.post {
                // 复制期间用户已停止或改播别的，丢弃这次结果
                if (token != session) return@post
                startUriPlayer(uriString, local, maxSeconds, token, onDone)
            }
        }.start()
    }

    private fun startUriPlayer(
        uriString: String,
        local: File?,
        maxSeconds: Int,
        token: Int,
        onDone: () -> Unit
    ) {
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(audioAttributes())
            if (local != null) {
                mp.setDataSource(local.absolutePath)
            } else {
                // 复制读取失败时再直连 URI 试一次（部分机型直连可播、
                // openInputStream 却被权限拦），都失败才回退内置音
                Log.w(TAG, "系统铃声复制失败，改直连 URI 播放: $uriString")
                mp.setDataSource(appContext, Uri.parse(uriString))
            }
            mp.setOnPreparedListener { prepared ->
                // 关键：迟到的 prepared 回调（用户已重新点试听）必须丢弃，
                // 否则会与新的播放器同时出声，造成重叠。
                if (token != session) {
                    Log.d(TAG, "丢弃过期的 prepared 回调")
                    try {
                        prepared.release()
                    } catch (_: Throwable) {
                        // 忽略
                    }
                    return@setOnPreparedListener
                }
                start(prepared, maxSeconds, token, onDone)
            }
            mp.setOnErrorListener { errored, what, extra ->
                Log.w(TAG, "系统铃声播放失败 what=$what extra=$extra")
                if (token != session) {
                    return@setOnErrorListener true
                }
                // 回退前先释放这个失败的实例，避免与内置提示音叠加
                try {
                    errored.release()
                } catch (_: Throwable) {
                    // 忽略
                }
                if (player === errored) player = null
                lastProblem = "系统铃声解码失败（what=$what），已改用内置提示音"
                playRaw(builtInChimeRes(), maxSeconds, token, onDone)
                true
            }
            mp.prepareAsync()
            player = mp
        } catch (error: Throwable) {
            Log.w(TAG, "无法加载系统铃声，回退内置提示音", error)
            lastProblem = "系统铃声无法播放：${error.javaClass.simpleName}"
            try {
                mp.release()
            } catch (_: Throwable) {
                // 忽略
            }
            if (player === mp) player = null
            playRaw(builtInChimeRes(), maxSeconds, token, onDone)
        }
    }

    /**
     * 开始播放并按需截断。
     *
     * 时长策略：
     * - maxSeconds <= 0 → 完整播放
     * - 否则在 min(maxSeconds, 实际时长) 后停止，然后继续播报
     */
    private fun start(mp: MediaPlayer, maxSeconds: Int, token: Int, onDone: () -> Unit) {
        // 过期会话直接丢弃，绝不再出声
        if (token != session) {
            try {
                mp.release()
            } catch (_: Throwable) {
                // 忽略
            }
            return
        }

        player = mp
        var finished = false
        val finish = {
            if (!finished) {
                finished = true
                cancelCut()
                onDone()
            }
        }

        mp.setOnCompletionListener { media ->
            finish()
            try {
                media.release()
            } catch (_: Throwable) {
                // 忽略
            }
            if (player === media) player = null
        }

        val actualDuration = try {
            mp.duration.coerceAtLeast(0)
        } catch (_: Throwable) {
            0
        }

        // 实际会播放的时长（0 表示按音频全长）
        effectiveMs = when {
            maxSeconds <= 0 -> actualDuration.toLong()
            actualDuration > 0 -> minOf(maxSeconds * 1000L, actualDuration.toLong())
            else -> maxSeconds * 1000L
        }

        try {
            mp.start()
        } catch (error: Throwable) {
            Log.w(TAG, "提示音启动失败", error)
            finish()
            release()
            return
        }

        // 只有显式设置了较短时长时才安装截断定时器。
        // 完整播放交给 onCompletion，不再用 15 秒硬上限误切长铃声。
        if (maxSeconds > 0 && actualDuration > 0 && maxSeconds * 1000L < actualDuration) {
            val cutMillis = maxSeconds * 1000L
            val cut = Runnable {
                if (!finished && token == session) {
                    Log.d(TAG, "提示音达到设定时长 ${cutMillis}ms，截断")
                    try {
                        mp.stop()
                    } catch (_: Throwable) {
                        // 忽略
                    }
                    finish()
                    try {
                        mp.release()
                    } catch (_: Throwable) {
                        // 忽略
                    }
                    if (player === mp) player = null
                }
            }
            cutRunnable = cut
            handler.postDelayed(cut, cutMillis)
        } else if (maxSeconds > 0) {
            // 时长未知（actualDuration <= 0）时仍按设定秒数兜底截断
            val cutMillis = maxSeconds * 1000L
            val cut = Runnable {
                if (!finished && token == session) {
                    try {
                        mp.stop()
                    } catch (_: Throwable) {
                        // 忽略
                    }
                    finish()
                    try {
                        mp.release()
                    } catch (_: Throwable) {
                        // 忽略
                    }
                    if (player === mp) player = null
                }
            }
            cutRunnable = cut
            handler.postDelayed(cut, cutMillis)
        }
    }

    /** 清理截断任务。 */
    private fun cancelCut() {
        cutRunnable?.let { handler.removeCallbacks(it) }
        cutRunnable = null
    }

    /** 播放进度轮询，驱动界面波形动画。 */
    private fun startProgressLoop() {
        val tick = object : Runnable {
            override fun run() {
                val current = player
                val callback = progressCallback
                if (current == null || callback == null) return
                try {
                    val duration = current.duration
                    // 进度基准是「实际会播放的时长」：若设置了截断，则用截断值做分母，
                    // 这样选 1 秒时，波形会在 1 秒内走完对应比例，而不是按整首曲子算。
                    val basis = if (effectiveMs > 0) effectiveMs else duration.toLong()
                    if (basis > 0) {
                        callback((current.currentPosition.toFloat() / basis).coerceIn(0f, 1f))
                    }
                } catch (_: Throwable) {
                    // 忽略
                }
                progressTick = this
                handler.postDelayed(this, PROGRESS_INTERVAL_MS)
            }
        }
        progressTick = tick
        handler.post(tick)
    }

    private fun stopProgressLoop() {
        progressTick?.let { handler.removeCallbacks(it) }
        progressTick = null
    }

    /** 当前是否正在播放。 */
    fun isPlaying(): Boolean = try {
        player?.isPlaying == true
    } catch (_: Throwable) {
        false
    }

    /** 停止并释放当前提示音。 */
    fun release() {
        cancelCut()
        // 使所有在途的异步回调失效（例如 prepareAsync 尚未返回）
        session++
        try {
            player?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Throwable) {
            // 释放失败忽略
        }
        player = null
        effectiveMs = 0L
        try {
            progressCallback?.invoke(0f)
        } catch (_: Throwable) {
            // 忽略
        }
    }
}
