package com.example.voiceclock

import java.time.ZonedDateTime

/**
 * 播报文案拼装。
 *
 * 按 Extras 中的开关动态拼接，支持任意组合：
 * - 只播时间不播日期星期
 * - 天气只播当前气温
 * 全部为纯函数，不依赖 Android 框架，可直接单元测试。
 */
object BroadcastText {

    private val weekdays = listOf("星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")

    /**
     * 构造完整播报语句。
     *
     * 参数均为已按开关裁剪好的片段，null 或空白会被跳过。
     */
    fun build(timeSentence: String?, weatherSentence: String?, solarTermSentence: String?): String {
        val sentences = ArrayList<String>(3)
        timeSentence?.takeIf { it.isNotBlank() }?.let { sentences.add(ensureEnd(it)) }
        weatherSentence?.takeIf { it.isNotBlank() }?.let { sentences.add(ensureEnd(it)) }
        solarTermSentence?.takeIf { it.isNotBlank() }?.let { sentences.add(ensureEnd(it)) }
        return sentences.joinToString("")
    }

    /**
     * 按用户设置的片段顺序拼装完整播报。
     *
     * 相邻的「当前时间/日期星期」合成一句（现在是…，…），
     * 被天气/节气隔开时各自成句（现在是…。今天是…。）。
     */
    fun buildOrdered(
        order: List<BroadcastSegment>,
        clockPiece: String?,
        datePiece: String?,
        weatherSentence: String?,
        solarTermSentence: String?
    ): String {
        val pieces = mapOf(
            BroadcastSegment.CLOCK to clockPiece,
            BroadcastSegment.DATE to datePiece,
            BroadcastSegment.WEATHER to weatherSentence,
            BroadcastSegment.SOLAR_TERM to solarTermSentence
        )
        val sentences = ArrayList<String>()
        val timeGroup = ArrayList<Pair<BroadcastSegment, String>>()
        fun flushTimeGroup() {
            if (timeGroup.isEmpty()) return
            val hasClock = timeGroup.any { it.first == BroadcastSegment.CLOCK }
            val prefix = if (hasClock) "现在是" else "今天是"
            sentences.add(ensureEnd(prefix + timeGroup.joinToString("，") { it.second }))
            timeGroup.clear()
        }
        BroadcastSegment.normalize(order).forEach { segment ->
            val piece = pieces[segment]?.takeIf { it.isNotBlank() } ?: return@forEach
            when (segment) {
                BroadcastSegment.CLOCK, BroadcastSegment.DATE -> timeGroup.add(segment to piece.trim())
                BroadcastSegment.WEATHER, BroadcastSegment.SOLAR_TERM -> {
                    flushTimeGroup()
                    sentences.add(ensureEnd(piece))
                }
            }
        }
        flushTimeGroup()
        return sentences.joinToString("")
    }

    /** 按开关与顺序组装完整播报（正式播报与试听共用）。 */
    fun buildBroadcast(
        time: ZonedDateTime,
        extras: Extras,
        weatherSentence: String?,
        solarTermSentence: String?
    ): String = buildOrdered(
        order = extras.broadcastOrder,
        clockPiece = clockPiece(time, extras),
        datePiece = datePiece(time, extras),
        weatherSentence = weatherSentence,
        solarTermSentence = solarTermSentence
    )

    /** 当前时间片段，如「下午1点1分」；未开启时为 null。 */
    fun clockPiece(time: ZonedDateTime, extras: Extras): String? {
        if (!extras.timeEnabled || !extras.speakClock) return null
        val minutePart = if (time.minute == 0) "整" else "${time.minute}分"
        val hour12 = when {
            time.hour == 0 -> 12
            time.hour == 12 -> 12
            time.hour > 12 -> time.hour - 12
            else -> time.hour
        }
        val period = if (extras.speakPeriod) periodOf(time.hour) else ""
        val hourPart = if (extras.speakPeriod) "${hour12}点" else "${time.hour}点"
        return "${period}${hourPart}${minutePart}"
    }

    /** 日期星期片段，如「11月20日 星期五」；未开启时为 null。 */
    fun datePiece(time: ZonedDateTime, extras: Extras): String? {
        if (!extras.timeEnabled) return null
        val pieces = ArrayList<String>(2)
        if (extras.speakDate) pieces.add("${time.monthValue}月${time.dayOfMonth}日")
        if (extras.speakWeekday) {
            val weekday = weekdays.getOrElse(time.dayOfWeek.value - 1) { "" }
            if (weekday.isNotEmpty()) pieces.add(weekday)
        }
        return pieces.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    /** 确保句子以中文句号结尾，避免 TTS 把两句连读成一个词。 */
    private fun ensureEnd(sentence: String): String {
        val trimmed = sentence.trim()
        if (trimmed.isEmpty()) return trimmed
        val ends = trimmed.endsWith("。") || trimmed.endsWith("！") || trimmed.endsWith("？")
        return if (ends) trimmed else trimmed + "。"
    }

    /** 时段词：凌晨 / 上午 / 中午 / 下午 / 晚上。 */
    fun periodOf(hour: Int): String = when (hour) {
        0 -> "凌晨"
        in 1..5 -> "凌晨"
        in 6..11 -> "上午"
        12 -> "中午"
        in 13..17 -> "下午"
        else -> "晚上"
    }

    /**
     * 时间语句。
     *
     * 根据开关输出不同形式：
     * - 全开：现在时间，11月20日 星期五 下午1点1分。
     * - 只时间：现在是下午1点1分。
     * - 只时间（无时段词）：现在是13点1分。
     * - 只日期星期：今天是11月20日 星期五。
     * - 无任何时间内容：null
     */
    fun timeSentence(time: ZonedDateTime, extras: Extras): String? {
        if (!extras.hasTimeContent) return null
        val pieces = listOfNotNull(datePiece(time, extras), clockPiece(time, extras))
        if (pieces.isEmpty()) return null
        return "现在是" + pieces.joinToString(" ")
    }

    /**
     * 天气语句。
     *
     * 按开关组合：例如只开气温 → 「上海，气温 12 摄氏度」。
     */
    fun weatherSentence(weather: WeatherClient.Weather?, extras: Extras, placeName: String?): String? {
        if (!extras.hasWeatherContent) return null
        if (weather == null) return null

        val temp = weather.temperature.toInt()
        val feels = weather.apparentTemperature.toInt()
        val pieces = ArrayList<String>(4)

        val prefix = placeName?.takeIf { it.isNotBlank() }
        if (prefix != null) pieces.add(prefix)

        if (extras.speakWeatherText) {
            val desc = weather.description
            if (!weather.isDay && weather.weatherCode in 0..3) pieces.add("$desc（夜间）") else pieces.add(desc)
        }
        if (extras.speakTemperature) pieces.add("气温 $temp 摄氏度")
        if (extras.speakApparent && feels != temp) pieces.add("体感 $feels 度")
        if (extras.speakPrecipitation && weather.precipitation > 0.0) {
            pieces.add("降水量 " + String.format(java.util.Locale.US, "%.1f", weather.precipitation) + " 毫米")
        }

        if (pieces.isEmpty()) return null
        return "天气，" + pieces.joinToString("，")
    }

    /** 缓存用的简短天气描述（用于天气获取失败时的兑底播报）。 */
    fun simpleWeatherSentence(weatherText: String): String = "天气，$weatherText"

    /** 试听用的简短时间语句。 */
    fun shortTime(time: ZonedDateTime): String {
        val minutePart = if (time.minute == 0) "整" else "${time.minute}分"
        return "现在是${time.hour}点${minutePart}"
    }
}
