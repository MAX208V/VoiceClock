package com.example.voiceclock

import android.content.Context
import java.time.ZonedDateTime

/**
 * 提示音来源。
 *
 * DEFAULT —— 内置三声「滴」（res/raw/time_chime.wav）
 * SYSTEM  —— 用户从系统铃声选择器选定的铃声（存 URI）
 * SILENT  —— 不播提示音，直接念正文
 */
enum class ChimeSource { DEFAULT, SYSTEM, SILENT }

/** 播报片段，可由用户调整先后顺序（例如先报当前时间、再报日期）。 */
enum class BroadcastSegment {
    CLOCK, DATE, WEATHER, SOLAR_TERM;

    fun label(): String = when (this) {
        CLOCK -> "当前时间"
        DATE -> "日期星期"
        WEATHER -> "天气"
        SOLAR_TERM -> "节气"
    }

    companion object {
        /** 默认顺序：日期星期 → 当前时间 → 天气 → 节气（与旧版本一致）。 */
        val DEFAULT_ORDER = listOf(DATE, CLOCK, WEATHER, SOLAR_TERM)

        /** 去重并补齐缺失片段，保证四段齐全、顺序合法。 */
        fun normalize(order: List<BroadcastSegment>): List<BroadcastSegment> {
            val result = order.distinct().toMutableList()
            DEFAULT_ORDER.forEach { if (it !in result) result.add(it) }
            return result
        }
    }
}

/**
 * 播报内容的细粒度开关。
 *
 * 时间：时间本体 / 日期 / 星期 / 时段词
 * 天气：天气现象 / 当前气温 / 体感温度 / 降水量
 * 节气：是否播报
 */
data class Extras(
    // ---- 时间 ----
    /** 时间总开关：关闭后整块时间内容（时:分、日期、星期）都不播报。 */
    val timeEnabled: Boolean = true,
    val speakClock: Boolean = true,
    val speakDate: Boolean = true,
    val speakWeekday: Boolean = true,
    val speakPeriod: Boolean = true,
    // ---- 天气 ----
    val weatherEnabled: Boolean = true,
    val speakWeatherText: Boolean = true,
    val speakTemperature: Boolean = true,
    val speakApparent: Boolean = true,
    val speakPrecipitation: Boolean = true,
    // ---- 节气 ----
    val solarTermEnabled: Boolean = true,
    /** 播报片段顺序（当前时间/日期星期/天气/节气）。 */
    val broadcastOrder: List<BroadcastSegment> = BroadcastSegment.DEFAULT_ORDER,
    // ---- 定位与音频 ----
    val autoLocate: Boolean = true,
    val duckOthers: Boolean = true,
    /** 播放设备策略：总是播报 / 仅耳机静默 / 仅扬声器只振动。 */
    val devicePolicy: DevicePolicy = DevicePolicy.ALWAYS,
    /** 扬声器下只振动时，用哪种振动模式。 */
    val vibrateMode: VibrateMode = VibrateMode.SHORT,
    val chimeSource: ChimeSource = ChimeSource.DEFAULT,
    val chimeUri: String = "",
    val chimeLabel: String = "",
    /** 提示音截断长度（秒）；0 表示完整播放。 */
    val chimeMaxSeconds: Int = 0,
    val placeName: String = "",
    val latitude: Double = Double.NaN,
    val longitude: Double = Double.NaN
) {
    val hasLocation: Boolean
        get() = !latitude.isNaN() && !longitude.isNaN()

    /** 按设备策略决定本次报时「是否出声」「是否振动」。 */
    fun decideOutput(headset: Boolean): Output = when (devicePolicy) {
        DevicePolicy.ALWAYS -> Output(speak = true, vibrate = false)
        DevicePolicy.HEADSET_ONLY -> Output(speak = headset, vibrate = false)
        DevicePolicy.HEADSET_SPEAK_ELSE_VIBRATE -> Output(speak = headset, vibrate = !headset)
    }

    /** 一次报时的输出决策。 */
    data class Output(val speak: Boolean, val vibrate: Boolean)

    /** 时间部分是否有任何内容可播报。 */
    val hasTimeContent: Boolean
        get() = timeEnabled && (speakClock || speakDate || speakWeekday)

    /** 时间细节里是否至少开了一项（用于界面提示总开关是否有意义）。 */
    val hasTimeDetail: Boolean
        get() = speakClock || speakDate || speakWeekday

    /** 天气部分是否有任何内容可播报。 */
    val hasWeatherContent: Boolean
        get() = weatherEnabled && (speakWeatherText || speakTemperature || speakApparent || speakPrecipitation)

    companion object {
        /**
         * 由「开关 + 当前来源」推导要保存的铃声来源。
         *
         * 打开开关时若来源仍是 SILENT，必须回退成内置提示音，
         * 否则会出现「开关打开了却依然静音」的死锁。
         */
        fun resolveChimeSource(enabled: Boolean, current: ChimeSource): ChimeSource = when {
            !enabled -> ChimeSource.SILENT
            current == ChimeSource.SILENT -> ChimeSource.DEFAULT
            else -> current
        }

        /** 提示音可选时长（秒）：0 = 完整。 */
        val CHIME_SECONDS = listOf(0, 5, 3, 2, 1)

        fun chimeSecondsLabel(seconds: Int): String =
            if (seconds <= 0) "完整播放" else "$seconds 秒"
    }
}

/** 本地设置读写。 */
object Settings {
    private const val PREFS = "settings"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): Schedule {
        val p = prefs(context)
        val days = p.getString("days", "1,2,3,4,5,6,7")!!.split(',').mapNotNull { it.toIntOrNull() }.filter { it in 1..7 }.toSet()
        val slots = p.getString("slots", "0-0")!!.split(',').mapNotNull {
            val values = it.split('-').mapNotNull(String::toIntOrNull)
            if (values.size == 2 && values.all { n -> n in 0..1439 }) TimeSlot(values[0], values[1]) else null
        }
        return Schedule(days, slots, p.getInt("mode", 0).coerceIn(0, 3), p.getInt("interval", 30).coerceAtLeast(1))
    }

    fun save(context: Context, schedule: Schedule) {
        prefs(context).edit()
            .putString("days", schedule.days.sorted().joinToString(","))
            .putString("slots", schedule.slots.joinToString(",") { "${it.start}-${it.end}" })
            .putInt("mode", schedule.mode).putInt("interval", schedule.interval).apply()
    }

    fun enabled(context: Context) = prefs(context).getBoolean("enabled", false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("enabled", enabled).apply()
    }

    // ---- 天气、节气与音频 ----

    fun extras(context: Context): Extras {
        val p = prefs(context)
        val sourceRaw = p.getString("chimeSource", ChimeSource.DEFAULT.name) ?: ChimeSource.DEFAULT.name
        val source = runCatching { ChimeSource.valueOf(sourceRaw) }.getOrDefault(ChimeSource.DEFAULT)
        return Extras(
            timeEnabled = p.getBoolean("timeEnabled", true),
            speakClock = p.getBoolean("speakClock", true),
            speakDate = p.getBoolean("speakDate", true),
            speakWeekday = p.getBoolean("speakWeekday", true),
            speakPeriod = p.getBoolean("speakPeriod", true),
            weatherEnabled = p.getBoolean("weatherEnabled", true),
            speakWeatherText = p.getBoolean("speakWeatherText", true),
            speakTemperature = p.getBoolean("speakTemperature", true),
            speakApparent = p.getBoolean("speakApparent", true),
            speakPrecipitation = p.getBoolean("speakPrecipitation", true),
            solarTermEnabled = p.getBoolean("solarTermEnabled", true),
            broadcastOrder = BroadcastSegment.normalize(
                (p.getString("broadcastOrder", "") ?: "")
                    .split(',').mapNotNull { runCatching { BroadcastSegment.valueOf(it.trim()) }.getOrNull() }
            ),
            autoLocate = p.getBoolean("autoLocate", true),
            duckOthers = p.getBoolean("duckOthers", true),
            devicePolicy = runCatching {
                DevicePolicy.valueOf(p.getString("clock_devicePolicy", DevicePolicy.ALWAYS.name) ?: DevicePolicy.ALWAYS.name)
            }.getOrDefault(DevicePolicy.ALWAYS),
            vibrateMode = runCatching {
                VibrateMode.valueOf(p.getString("clock_vibrateMode", VibrateMode.SHORT.name) ?: VibrateMode.SHORT.name)
            }.getOrDefault(VibrateMode.SHORT),
            chimeSource = source,
            chimeUri = p.getString("chimeUri", "") ?: "",
            chimeLabel = p.getString("chimeLabel", "") ?: "",
            chimeMaxSeconds = p.getInt("chimeMaxSeconds", 0).coerceAtLeast(0),
            placeName = p.getString("placeName", "") ?: "",
            latitude = p.getFloat("latitude", Float.NaN).toDouble(),
            longitude = p.getFloat("longitude", Float.NaN).toDouble()
        )
    }

    fun saveExtras(context: Context, extras: Extras) {
        prefs(context).edit()
            .putBoolean("timeEnabled", extras.timeEnabled)
            .putBoolean("speakClock", extras.speakClock)
            .putBoolean("speakDate", extras.speakDate)
            .putBoolean("speakWeekday", extras.speakWeekday)
            .putBoolean("speakPeriod", extras.speakPeriod)
            .putBoolean("weatherEnabled", extras.weatherEnabled)
            .putBoolean("speakWeatherText", extras.speakWeatherText)
            .putBoolean("speakTemperature", extras.speakTemperature)
            .putBoolean("speakApparent", extras.speakApparent)
            .putBoolean("speakPrecipitation", extras.speakPrecipitation)
            .putBoolean("solarTermEnabled", extras.solarTermEnabled)
            .putString(
                "broadcastOrder",
                BroadcastSegment.normalize(extras.broadcastOrder).joinToString(",") { it.name }
            )
            .putBoolean("autoLocate", extras.autoLocate)
            .putBoolean("duckOthers", extras.duckOthers)
            .putString("clock_devicePolicy", extras.devicePolicy.name)
            .putString("clock_vibrateMode", extras.vibrateMode.name)
            .putString("chimeSource", extras.chimeSource.name)
            .putString("chimeUri", extras.chimeUri)
            .putString("chimeLabel", extras.chimeLabel)
            .putInt("chimeMaxSeconds", extras.chimeMaxSeconds)
            .putString("placeName", extras.placeName)
            .putFloat("latitude", extras.latitude.toFloat())
            .putFloat("longitude", extras.longitude.toFloat())
            .apply()
    }

    /** 保存定位得到的坐标，并记录时间戳。 */
    fun saveLocation(context: Context, latitude: Double, longitude: Double) {
        prefs(context).edit()
            .putFloat("latitude", latitude.toFloat())
            .putFloat("longitude", longitude.toFloat())
            .putLong("locationAt", ZonedDateTime.now().toInstant().toEpochMilli())
            .apply()
    }

    /** 上次成功定位的时间戳，用于判断缓存是否过期。 */
    fun locationTimestamp(context: Context): Long = prefs(context).getLong("locationAt", 0L)

    /** 缓存天气文本，天气获取失败时可兑底播报。 */
    fun cachedWeather(context: Context): String = prefs(context).getString("cachedWeather", "") ?: ""

    fun saveCachedWeather(context: Context, text: String) {
        prefs(context).edit().putString("cachedWeather", text).apply()
    }
}
