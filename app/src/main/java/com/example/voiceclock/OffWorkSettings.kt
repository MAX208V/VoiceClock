package com.example.voiceclock

import android.content.Context
import java.time.ZonedDateTime

enum class VibrateMode { SHORT, LONG, DOUBLE }

/** 提前提醒分钟数的上限，避免误填过大。 */
const val MAX_ADVANCE_MINUTES = 180

/**
 * 提醒过期宽限（秒）。
 * 重排闹钟时，刚过去不到这个时长的提醒仍会保留并立即触发，
 * 避免因界面操作引发的重排把正要响的提醒丢掉。
 */
const val GRACE_SECONDS = 90L

/**
 * 提前类提醒（上班前/下班前/休息前）允许的最大迟到秒数。
 * 超过则不再补发，否则会出现「说还有 N 分钟，实际只剩 1 分钟」的错报。
 */
const val ADVANCE_LATE_TOLERANCE_SECONDS = 15L

/**
 * 播放设备策略：决定不同输出设备下「是否出声、是否振动」。
 *
 * 振动开关仍独立生效，这里只控制「要不要发声」。
 */
enum class DevicePolicy {
    /** 任何设备都播报。 */
    ALWAYS,

    /** 只有耳机/蓝牙连接时才播报；否则完全静默（不播也不振）。 */
    HEADSET_ONLY,

    /** 耳机/蓝牙时播报；只有扬声器时**不发声、只振动**。 */
    HEADSET_SPEAK_ELSE_VIBRATE;

    /** 界面显示用。 */
    fun label(): String = when (this) {
        ALWAYS -> "总是播报（跟随当前输出设备）"
        HEADSET_ONLY -> "仅耳机/蓝牙时播报，否则静默"
        HEADSET_SPEAK_ELSE_VIBRATE -> "耳机/蓝牙时播报，仅扬声器时只振动"
    }
}

/** 提醒种类。文案在此集中定义，避免多处硬编码不一致。 */
enum class ReminderKind {
    /** 上班前 N 分钟。 */
    BEFORE_START,
    /** 上班到点。 */
    ON_START,
    /** 下班前 N 分钟。 */
    BEFORE_END,
    /** 下班到点。 */
    ON_END,
    /** 休息开始（上一段下班那一刻）。 */
    BREAK_START,
    /** 休息结束（下一段上班那一刻）。 */
    BREAK_END,
    /** 休息前 N 分钟。 */
    BEFORE_BREAK;

    /** 是否为「提前 N 分钟」类提醒（这类一旦迟到就应跳过）。 */
    fun isAdvanceKind(): Boolean = this == BEFORE_START || this == BEFORE_END || this == BEFORE_BREAK

    /** 播报正文。 */
    fun text(minutes: Int): String = when (this) {
        BEFORE_START -> "还有 $minutes 分钟上班"
        ON_START -> "上班时间到了"
        BEFORE_END -> "还有 $minutes 分钟下班"
        ON_END -> "下班时间到了"
        BREAK_START -> "休息时间到了"
        BREAK_END -> "休息结束，继续上班"
        BEFORE_BREAK -> "还有 $minutes 分钟休息"
    }
}

/**
 * 一个工作时段，例如 09:00–12:00。
 *
 * 休息由相邻两段之间的间隙自动推导（上一段 endTime → 下一段 startTime），
 * 因此不需要单独配置休息段。
 */
data class TimeRange(
    val startHour: Int = 9,
    val startMinute: Int = 0,
    val endHour: Int = 18,
    val endMinute: Int = 0,
    val enabled: Boolean = true,
    /** 提前多少分钟提醒上班（0 表示不提前）。 */
    val advanceStartMinutes: Int = 10,
    /** 提前多少分钟提醒下班（0 表示不提前）。 */
    val advanceEndMinutes: Int = 5,
    /** 上班提醒总开关：关闭后 BEFORE_START / ON_START 都不播。 */
    val remindWorkStart: Boolean = false,
    /** 下班提醒总开关：关闭后 BEFORE_END / ON_END 都不播。 */
    val remindWorkEnd: Boolean = true,
    val remindBeforeStart: Boolean = false,
    val remindOnStart: Boolean = false,
    val remindBeforeEnd: Boolean = true,
    val remindOnEnd: Boolean = true,
    val remindBreakStart: Boolean = true,
    val remindBreakEnd: Boolean = true,
    /** 休息前提醒（提前 N 分钟）。 */
    val remindBeforeBreak: Boolean = false,
    /** 提前多少分钟提醒休息（0 表示不提前）。 */
    val advanceBreakMinutes: Int = 5,
    /**
     * 阶梯提前提醒的分钟列表（如 [30, 15, 5] 表示提前 30/15/5 分钟各提醒一次，
     * 上班/下班/休息统一使用，支持自定义任意分钟）。
     * 为空时回退到旧的单值字段（advanceStartMinutes 等），兼容旧数据与旧测试构造。
     */
    val advanceMinutesList: List<Int> = emptyList(),
    /**
     * 自定义休息区间（分钟，从 0 点起算）。
     * 为空表示按相邻时段之间的自然间隙休息。
     */
    val breakStartMinuteOfDay: Int = -1,
    val breakEndMinuteOfDay: Int = -1
) {
    /** 是否使用了自定义休息时间。 */
    val hasCustomBreak: Boolean
        get() = breakStartMinuteOfDay in 0..1439 && breakEndMinuteOfDay in 0..1439

    fun startOn(day: ZonedDateTime): ZonedDateTime =
        day.withHour(startHour).withMinute(startMinute).withSecond(0).withNano(0)

    fun endOn(day: ZonedDateTime): ZonedDateTime =
        day.withHour(endHour).withMinute(endMinute).withSecond(0).withNano(0)

    /** 该段是否跨午夜（结束时刻不晚于开始时刻）。 */
    val crossesMidnight: Boolean
        get() = endHour < startHour || (endHour == startHour && endMinute <= startMinute)

    /** 界面显示用，如「09:00–18:00」。 */
    fun label(): String = String.format(
        java.util.Locale.US, "%02d:%02d–%02d:%02d", startHour, startMinute, endHour, endMinute
    )

    /**
     * 实际生效的提前分钟列表（降序、去重、1..上限）。
     *
     * 阶梯列表非空时用列表；为空时按旧单值字段回退，
     * 保证旧版本存量（只有一个提前分钟）行为不变。
     */
    fun effectiveAdvanceMinutes(legacyEnabled: Boolean, legacyMinutes: Int): List<Int> {
        val ladder = normalizeAdvanceMinutes(advanceMinutesList)
        if (ladder.isNotEmpty()) return ladder
        return if (legacyEnabled && legacyMinutes > 0) {
            listOf(legacyMinutes.coerceAtMost(MAX_ADVANCE_MINUTES))
        } else {
            emptyList()
        }
    }

    companion object {
        /** 规范化阶梯分钟：只留 1..上限、去重、降序。 */
        fun normalizeAdvanceMinutes(values: List<Int>): List<Int> =
            values.filter { it in 1..MAX_ADVANCE_MINUTES }.distinct().sortedDescending()
    }
}

/** 一次待触发的提醒。 */
data class Reminder(
    val at: ZonedDateTime,
    val kind: ReminderKind,
    /** 提前提醒时为提前的分钟数，用于拼文案。 */
    val minutes: Int = 0
) {
    /** 用于生成 PendingIntent 的稳定标识（同一天同一时刻同种类唯一）。 */
    fun key(): String = "$kind@${at.toInstant().toEpochMilli()}"
}

data class OffWorkSettings(
    val enabled: Boolean = false,
    val ranges: List<TimeRange> = listOf(TimeRange()),
    val weekdays: Set<Int> = setOf(1, 2, 3, 4, 5),
    val devicePolicy: DevicePolicy = DevicePolicy.ALWAYS,
    val vibrate: Boolean = true,
    /** 上下班提醒（上班前/上班/下班前/下班）的振动模式。 */
    val vibrateMode: VibrateMode = VibrateMode.SHORT,
    /** 休息提醒（休息前/休息开始/休息结束）的振动模式，默认与上下班区分。 */
    val breakVibrateMode: VibrateMode = VibrateMode.DOUBLE,
    /** 播报前是否播放提示音。关闭则直接念正文。 */
    val chimeEnabled: Boolean = false,
    /** 提示音来源，复用定时报时的 ChimeSource。 */
    val chimeSource: ChimeSource = ChimeSource.DEFAULT,
    /** 系统铃声 URI（chimeSource 为 SYSTEM 时有意义）。 */
    val chimeUri: String = "",
    /** 系统铃声名称，仅用于界面显示。 */
    val chimeLabel: String = ""
) {
    /** 界面显示用的提示音描述。 */
    fun chimeDescription(): String = when {
        !chimeEnabled -> "不播放提示音"
        chimeSource == ChimeSource.DEFAULT -> "内置提示音"
        chimeSource == ChimeSource.SYSTEM && chimeUri.isBlank() -> "未选择铃声"
        chimeSource == ChimeSource.SYSTEM -> chimeLabel.ifBlank { "系统铃声" }
        else -> "不播放提示音"
    }
    /** 按上班时刻排序的启用段。 */
    fun activeRanges(): List<TimeRange> =
        ranges.filter { it.enabled }.sortedBy { it.startHour * 60 + it.startMinute }

    /**
     * 该日期是否生效。
     *
     * 「工作日」预设（周一至周五）按法定节假日+调休判定：
     * 放假日不提醒、调休上班日提醒。其余选择（每天/周末/自定义）
     * 只按星期判定，不受法定安排影响。
     */
    fun isEffectiveDay(day: ZonedDateTime): Boolean =
        if (weekdays == setOf(1, 2, 3, 4, 5)) {
            WorkCalendar.isStatutoryWorkday(day.toLocalDate())
        } else {
            weekdays.contains(day.dayOfWeek.value)
        }

    /**
     * 从 now 出发，找到不早于 now 且落在生效日里的第一个「该时刻」。
     * 纯函数，便于单元测试。
     */
    fun nextAllowed(now: ZonedDateTime, target: ZonedDateTime): ZonedDateTime? {
        var candidate = target
        if (candidate.isBefore(now)) candidate = candidate.plusDays(1)
        // 春节等长假可达 9 天，搜索窗口要盖过整个假期
        repeat(16) {
            if (isEffectiveDay(candidate) && !candidate.isBefore(now)) return candidate
            candidate = candidate.plusDays(1)
        }
        return null
    }

    /**
     * 推导未来 [days] 天内的所有提醒（已按时间升序，且过滤掉早于 now 的）。
     *
     * 休息判断：排序后相邻两段的间隙即为休息区间，
     * 前一段的结束 → BREAK_START，后一段的开始 → BREAK_END。
     */
    fun upcomingReminders(now: ZonedDateTime, days: Int = 14): List<Reminder> {
        if (!enabled) return emptyList()
        val active = activeRanges()
        if (active.isEmpty()) return emptyList()

        // 相邻段之间的间隙：前一段 index → 后一段 index
        val hasBreakAfter = BooleanArray(active.size) { index ->
            index + 1 < active.size
        }
        // 只要有任意一段自定义了休息时间，就统一按自定义排，不再推导自然间隙
        val anyCustomBreak = active.any { it.hasCustomBreak }

        val result = ArrayList<Reminder>()
        for (dayOffset in 0..days) {
            val day = now.plusDays(dayOffset.toLong())
            if (!isEffectiveDay(day)) continue

            for ((index, range) in active.withIndex()) {
                val start = range.startOn(day)
                val end = if (range.crossesMidnight) range.endOn(day).plusDays(1) else range.endOn(day)

                // 上班提醒：开关关着时提前与到点都不播
                //（提前档位是上班/下班/休息共用的，不能因为选了档位就绕过开关）
                if (range.remindOnStart) {
                    // 阶梯提前：列表里每一档各提醒一次（如提前 30/15/5 分钟）
                    range.effectiveAdvanceMinutes(range.remindBeforeStart, range.advanceStartMinutes)
                        .forEach { minutes ->
                            add(result, now, start.minusMinutes(minutes.toLong()),
                                ReminderKind.BEFORE_START, minutes)
                        }
                    add(result, now, start, ReminderKind.ON_START)
                }

                // 下班提醒：开关关着时提前与到点都不播
                if (range.remindOnEnd) {
                    range.effectiveAdvanceMinutes(range.remindBeforeEnd, range.advanceEndMinutes)
                        .forEach { minutes ->
                            add(result, now, end.minusMinutes(minutes.toLong()),
                                ReminderKind.BEFORE_END, minutes)
                        }
                    add(result, now, end, ReminderKind.ON_END)
                }

                // 休息：若配置了自定义区间，用自定义时间；否则用相邻时段间隙
                if (range.hasCustomBreak) {
                    val breakStart = minuteOfDay(day, range.breakStartMinuteOfDay)
                    val breakEnd = minuteOfDay(day, range.breakEndMinuteOfDay)
                    if (range.remindBreakStart) {
                        range.effectiveAdvanceMinutes(range.remindBeforeBreak, range.advanceBreakMinutes)
                            .forEach { minutes ->
                                add(result, now, breakStart.minusMinutes(minutes.toLong()),
                                    ReminderKind.BEFORE_BREAK, minutes)
                            }
                        add(result, now, breakStart, ReminderKind.BREAK_START)
                    }
                    if (range.remindBreakEnd) add(result, now, breakEnd, ReminderKind.BREAK_END)
                } else if (!anyCustomBreak) {
                    // 自然间隙：这一段的结束 → 休息开始；下一段的开始 → 休息结束。
                    // 只要任一时刻段自定义了休息时间，就整体改用自定义，避免两套规则叠加出重复提醒。
                    if (hasBreakAfter[index] && range.remindBreakStart) {
                        range.effectiveAdvanceMinutes(range.remindBeforeBreak, range.advanceBreakMinutes)
                            .forEach { minutes ->
                                add(result, now, end.minusMinutes(minutes.toLong()),
                                    ReminderKind.BEFORE_BREAK, minutes)
                            }
                        add(result, now, end, ReminderKind.BREAK_START)
                    }
                    if (index > 0 && range.remindBreakEnd) {
                        add(result, now, start, ReminderKind.BREAK_END)
                    }
                }
            }
        }
        return result.sortedBy { it.at.toInstant() }.distinctBy { it.key() }
    }

    /** 下一次提醒（供界面展示）。 */
    fun nextReminder(now: ZonedDateTime): Reminder? = upcomingReminders(now).firstOrNull()

    /** 把「当天第几分钟」换算成具体时刻。 */
    private fun minuteOfDay(day: ZonedDateTime, minuteOfDay: Int): ZonedDateTime =
        day.withHour(minuteOfDay / 60).withMinute(minuteOfDay % 60).withSecond(0).withNano(0)

    /**
     * 按设备策略决定本次提醒「是否出声」「是否振动」。
     *
     * 纯函数，便于单元测试；服务端与界面都用同一份判定，避免行为不一致。
     *
     * @param headset 当前是否连接耳机/蓝牙
     */
    fun decideOutput(headset: Boolean): Output {
        return when (devicePolicy) {
            DevicePolicy.ALWAYS -> Output(speak = true, vibrate = vibrate)
            DevicePolicy.HEADSET_ONLY -> Output(speak = headset, vibrate = vibrate && headset)
            DevicePolicy.HEADSET_SPEAK_ELSE_VIBRATE -> Output(speak = headset, vibrate = vibrate)
        }
    }

    /** 一次提醒的输出决策。 */
    data class Output(val speak: Boolean, val vibrate: Boolean)

    /**
     * 某类提醒该用哪种振动模式。
     *
     * 休息相关三种（休息前/休息开始/休息结束）用 breakVibrateMode，
     * 其余上下班相关用 vibrateMode，便于不看手机也能分辨类型。
     */
    fun vibrateModeFor(kind: ReminderKind): VibrateMode = when (kind) {
        ReminderKind.BEFORE_BREAK,
        ReminderKind.BREAK_START,
        ReminderKind.BREAK_END -> breakVibrateMode
        else -> vibrateMode
    }

    /** 按 kind 取对应的开关。 */
    private fun add(
        out: MutableList<Reminder>,
        now: ZonedDateTime,
        at: ZonedDateTime,
        kind: ReminderKind,
        minutes: Int = 0
    ) {
        if (at.isBefore(now.minusSeconds(GRACE_SECONDS))) return

        // 关键：提前提醒一旦「迟到」就失去意义。
        // 例如休息 12:00、提前 3 分钟，本该 11:57 响；
        // 若因重排或系统推迟到 11:59 才触发，再念「还有 3 分钟休息」
        // 就与实际只剩 1 分钟相矛盾 —— 用户看到的就是「刚提醒就到休息」。
        // 因此提前类提醒只允许在「原定时刻附近」的极小窗口内补发，
        // 超过就跳过，避免播报内容与事实不符。
        if (kind.isAdvanceKind()) {
            val lateSeconds = java.time.Duration.between(at, now).seconds
            if (lateSeconds > ADVANCE_LATE_TOLERANCE_SECONDS) return
        }
        out.add(Reminder(at, kind, minutes))
    }
}

object OffWorkSettingsStorage {
    private const val PREFS = "off_work_settings"
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 读取设置。
     *
     * 兼容旧版本（只有 hour/minute/advanceMinutes 的单条配置）：
     * 若从未写过 ranges，则把旧的单条下班时间迁移成第一条时段，
     * 保证升级后用户原来的设置不丢。
     */
    fun load(context: Context): OffWorkSettings {
        val p = prefs(context)
        val weekdaysRaw = p.getString("weekdays", "1,2,3,4,5") ?: "1,2,3,4,5"
        val weekdays = weekdaysRaw.split(',').mapNotNull { it.toIntOrNull() }.filter { it in 1..7 }.toSet()
        return OffWorkSettings(
            enabled = p.getBoolean("enabled", false),
            ranges = loadRanges(p),
            weekdays = weekdays.takeIf { it.isNotEmpty() } ?: setOf(1, 2, 3, 4, 5),
            devicePolicy = loadDevicePolicy(p),
            vibrate = p.getBoolean("vibrate", true),
            breakVibrateMode = loadVibrateMode(p, "breakVibrateMode", VibrateMode.DOUBLE),
            chimeEnabled = p.getBoolean("chimeEnabled", false),
            chimeSource = runCatching {
                ChimeSource.valueOf(p.getString("chimeSource", ChimeSource.DEFAULT.name) ?: ChimeSource.DEFAULT.name)
            }.getOrDefault(ChimeSource.DEFAULT),
            chimeUri = p.getString("chimeUri", "") ?: "",
            chimeLabel = p.getString("chimeLabel", "") ?: "",
            vibrateMode = runCatching {
                VibrateMode.valueOf(p.getString("vibrateMode", VibrateMode.SHORT.name) ?: VibrateMode.SHORT.name)
            }.getOrDefault(VibrateMode.SHORT)
        )
    }

    /**
     * 读取播放设备策略。
     *
     * 旧版本只有布尔值 onlyHeadset：true 表示「仅耳机播报」，
     * 这里把它迁移成对应枚举，保证升级后行为不变。
     */
    private fun loadDevicePolicy(p: android.content.SharedPreferences): DevicePolicy {
        val raw = p.getString("devicePolicy", null)
        if (raw != null) {
            runCatching { DevicePolicy.valueOf(raw) }.getOrNull()?.let { return it }
        }
        // 未迁移过：按旧的布尔值还原
        return if (p.getBoolean("onlyHeadset", false)) {
            DevicePolicy.HEADSET_ONLY
        } else {
            DevicePolicy.ALWAYS
        }
    }

    /** 读取振动模式，异常值回退到给定的默认值。 */
    private fun loadVibrateMode(
        p: android.content.SharedPreferences,
        key: String,
        fallback: VibrateMode
    ): VibrateMode {
        val raw = p.getString(key, null) ?: return fallback
        return runCatching { VibrateMode.valueOf(raw) }.getOrDefault(fallback)
    }

    private fun loadRanges(p: android.content.SharedPreferences): List<TimeRange> {
        val raw = p.getString("ranges", null)
        if (raw.isNullOrBlank()) {
            // 旧配置迁移：老版本只有一个下班时刻
            return listOf(
                TimeRange(
                    startHour = 9,
                    startMinute = 0,
                    endHour = p.getInt("hour", 18).coerceIn(0, 23),
                    endMinute = p.getInt("minute", 0).coerceIn(0, 59),
                    advanceEndMinutes = p.getInt("advanceMinutes", 5).coerceAtLeast(0)
                )
            )
        }
        val parsed = raw.split(';').mapNotNull { decodeRange(it) }
        return parsed.takeIf { it.isNotEmpty() } ?: listOf(TimeRange())
    }

    /** 单条时段编码：字段以 ',' 分隔，顺序固定，便于无依赖解析。 */
    private fun encodeRange(r: TimeRange): String = listOf(
        r.startHour, r.startMinute, r.endHour, r.endMinute,
        if (r.enabled) 1 else 0,
        r.advanceStartMinutes, r.advanceEndMinutes,
        if (r.remindBeforeStart) 1 else 0,
        if (r.remindOnStart) 1 else 0,
        if (r.remindBeforeEnd) 1 else 0,
        if (r.remindOnEnd) 1 else 0,
        if (r.remindBreakStart) 1 else 0,
        if (r.remindBreakEnd) 1 else 0,
        if (r.remindWorkStart) 1 else 0,
        if (r.remindWorkEnd) 1 else 0,
        r.breakStartMinuteOfDay,
        r.breakEndMinuteOfDay,
        if (r.remindBeforeBreak) 1 else 0,
        r.advanceBreakMinutes,
        // 阶梯提前分钟列表，以 '.' 分隔（如 30.15.5）；旧版本解码会忽略此字段
        TimeRange.normalizeAdvanceMinutes(r.advanceMinutesList).joinToString(".")
    ).joinToString(",")

    private fun decodeRange(text: String): TimeRange? {
        val parts = text.split(',')
        val v = parts.mapNotNull { it.trim().toIntOrNull() }
        if (v.size < 13) return null
        return TimeRange(
            startHour = v[0].coerceIn(0, 23),
            startMinute = v[1].coerceIn(0, 59),
            endHour = v[2].coerceIn(0, 23),
            endMinute = v[3].coerceIn(0, 59),
            enabled = v[4] == 1,
            advanceStartMinutes = v[5].coerceIn(0, MAX_ADVANCE_MINUTES),
            advanceEndMinutes = v[6].coerceIn(0, MAX_ADVANCE_MINUTES),
            remindBeforeStart = v[7] == 1,
            remindOnStart = v[8] == 1,
            remindBeforeEnd = v[9] == 1,
            remindOnEnd = v[10] == 1,
            remindBreakStart = v[11] == 1,
            remindBreakEnd = v[12] == 1,
            // 新增字段：旧数据只有 13 个值时用默认，保证向后兼容
            remindWorkStart = v.getOrNull(13)?.let { it == 1 } ?: false,
            remindWorkEnd = v.getOrNull(14)?.let { it == 1 } ?: true,
            breakStartMinuteOfDay = v.getOrNull(15) ?: -1,
            breakEndMinuteOfDay = v.getOrNull(16) ?: -1,
            remindBeforeBreak = v.getOrNull(17)?.let { it == 1 } ?: false,
            advanceBreakMinutes = (v.getOrNull(18) ?: 5).coerceIn(0, MAX_ADVANCE_MINUTES),
            // 阶梯列表在第 20 个字段（'.' 分隔）；旧数据没有此字段时为空、回退单值
            advanceMinutesList = TimeRange.normalizeAdvanceMinutes(
                parts.getOrNull(19)?.split('.')?.mapNotNull { it.trim().toIntOrNull() }
                    ?: emptyList()
            )
        )
    }

    /** 仅供单元测试使用：暴露编码/解码，验证向后兼容。 */
    internal fun encodeRangeForTest(r: TimeRange): String = encodeRange(r)

    internal fun decodeRangeForTest(text: String): TimeRange? = decodeRange(text)

    fun save(context: Context, settings: OffWorkSettings) {
        prefs(context).edit()
            .putBoolean("enabled", settings.enabled)
            .putString("ranges", settings.ranges.joinToString(";") { encodeRange(it) })
            .putString("weekdays", settings.weekdays.sorted().joinToString(","))
            .putString("devicePolicy", settings.devicePolicy.name)
            .putBoolean("vibrate", settings.vibrate)
            .putString("vibrateMode", settings.vibrateMode.name)
            .putString("breakVibrateMode", settings.breakVibrateMode.name)
            .putBoolean("chimeEnabled", settings.chimeEnabled)
            .putString("chimeSource", settings.chimeSource.name)
            .putString("chimeUri", settings.chimeUri)
            .putString("chimeLabel", settings.chimeLabel)
            .apply()
    }
}
