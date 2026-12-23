package com.example.voiceclock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.ZonedDateTime

/**
 * 上下班提醒的纯逻辑测试：
 * - 多个时段的提醒推导
 * - 相邻时段间隙自动生成「休息开始 / 休息结束」
 * - 各类提醒的独立开关
 * - 星期过滤与跨天顺延
 */
class OffWorkSettingsTest {

    private fun date(value: String) = ZonedDateTime.parse(value + "+08:00[Asia/Shanghai]")

    /** 两个时段：上午班 09:00–12:00、下午班 13:30–18:00。 */
    private fun twoShifts() = OffWorkSettings(
        enabled = true,
        ranges = listOf(
            TimeRange(9, 0, 12, 0, advanceStartMinutes = 10, advanceEndMinutes = 5),
            TimeRange(13, 30, 18, 0, advanceStartMinutes = 10, advanceEndMinutes = 5)
        ),
        weekdays = setOf(1, 2, 3, 4, 5)
    )

    private fun kindsOn(settings: OffWorkSettings, now: ZonedDateTime, day: Int) =
        settings.upcomingReminders(now, days = 0)
            .filter { it.at.dayOfMonth == day }
            .map { it.kind }

    // ---------- 基础推导 ----------

    @Test fun morningShiftProducesAllReminders() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 12, 0, advanceStartMinutes = 10, advanceEndMinutes = 5,
                remindWorkStart = true, remindBeforeStart = true, remindOnStart = true)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val now = date("2026-11-27T07:00:00")
        val kinds = settings.upcomingReminders(now, days = 0).map { it.kind }
        assertTrue(kinds.contains(ReminderKind.BEFORE_START))
        assertTrue(kinds.contains(ReminderKind.ON_START))
        assertTrue(kinds.contains(ReminderKind.BEFORE_END))
        assertTrue(kinds.contains(ReminderKind.ON_END))
    }

    @Test fun advanceReminderUsesConfiguredMinutes() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0, advanceStartMinutes = 20,
                remindOnStart = true, remindBeforeStart = true)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val now = date("2026-11-27T07:00:00")
        val before = settings.upcomingReminders(now, days = 0)
            .first { it.kind == ReminderKind.BEFORE_START }
        assertEquals(8, before.at.hour)
        assertEquals(40, before.at.minute)
        assertEquals(20, before.minutes)
    }

    // ---------- 休息：相邻时段间隙 ----------

    @Test fun gapBetweenShiftsBecomesBreak() {
        val settings = twoShifts()
        val now = date("2026-11-27T07:00:00")
        val reminders = settings.upcomingReminders(now, days = 0)

        val breakStart = reminders.first { it.kind == ReminderKind.BREAK_START }
        assertEquals(12, breakStart.at.hour)
        assertEquals(0, breakStart.at.minute)

        val breakEnd = reminders.first { it.kind == ReminderKind.BREAK_END }
        assertEquals(13, breakEnd.at.hour)
        assertEquals(30, breakEnd.at.minute)
    }

    @Test fun lastShiftEndsWithOnEndInsteadOfBreakStart() {
        val settings = twoShifts()
        val now = date("2026-11-27T07:00:00")
        val at18 = settings.upcomingReminders(now, days = 0).filter { it.at.hour == 18 && it.at.minute == 0 }
        assertEquals(1, at18.size)
        assertEquals(ReminderKind.ON_END, at18.first().kind)
    }

    @Test fun singleShiftHasNoBreak() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val kinds = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0).map { it.kind }
        assertFalse(kinds.contains(ReminderKind.BREAK_START))
        assertFalse(kinds.contains(ReminderKind.BREAK_END))
    }

    @Test fun breakRemindersCanBeDisabledIndependently() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(
                TimeRange(9, 0, 12, 0, remindBreakStart = false, remindBreakEnd = false),
                TimeRange(13, 30, 18, 0, remindBreakStart = false, remindBreakEnd = false)
            ),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val kinds = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0).map { it.kind }
        assertFalse(kinds.contains(ReminderKind.BREAK_START))
        assertFalse(kinds.contains(ReminderKind.BREAK_END))
    }

    // ---------- 独立开关 ----------

    @Test fun onStartReminderIsOffByDefault() {
        val range = TimeRange()
        assertFalse("上班到点默认不提醒", range.remindOnStart)
        assertTrue("下班到点默认提醒", range.remindOnEnd)
        assertTrue("休息开始默认提醒", range.remindBreakStart)
    }

    @Test fun disablingAllRemindersYieldsNothing() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(
                TimeRange(9, 0, 18, 0,
                    remindBeforeStart = false, remindOnStart = false,
                    remindBeforeEnd = false, remindOnEnd = false,
                    remindBreakStart = false, remindBreakEnd = false)
            ),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        assertTrue(settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 3).isEmpty())
    }

    @Test fun disabledRangeIsIgnored() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(
                TimeRange(9, 0, 12, 0, enabled = false),
                TimeRange(13, 30, 18, 0)
            ),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val reminders = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0)
        assertTrue("停用的时段不应产生 12:00 提醒",
            reminders.none { it.at.hour == 12 && it.at.minute == 0 })
    }

    @Test fun masterSwitchOffYieldsNothing() {
        val settings = twoShifts().copy(enabled = false)
        assertTrue(settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 3).isEmpty())
    }

    // ---------- 星期 ----------

    @Test fun fridayEveningSkipsWeekend() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        // 2026-11-27 是周五，19:00 已过 → 下一次落在 11-30 周一
        val next = settings.nextReminder(date("2026-11-27T19:00:00"))
        assertEquals(DayOfWeek.MONDAY, next!!.at.dayOfWeek)
        assertEquals(30, next.at.dayOfMonth)
    }

    @Test fun weekendOnlySchedule() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0)),
            weekdays = setOf(6, 7)
        )
        val next = settings.nextReminder(date("2026-11-27T19:00:00"))
        assertEquals(DayOfWeek.SATURDAY, next!!.at.dayOfWeek)
        assertEquals(28, next.at.dayOfMonth)
    }

    @Test fun emptyWeekdaysNeverFires() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0)),
            weekdays = emptySet()
        )
        assertNull(settings.nextReminder(date("2026-11-27T09:00:00")))
    }

    @Test fun pastRemindersAreFilteredOut() {
        val settings = twoShifts()
        // 上午 10:30 之后，09:00/10:50 之类都该被过滤
        val reminders = settings.upcomingReminders(date("2026-11-27T10:30:00"), days = 0)
        assertTrue(reminders.all { !it.at.isBefore(date("2026-11-27T10:30:00")) })
    }

    // ---------- 其它 ----------

    @Test fun remindersAreSortedAndUnique() {
        val settings = twoShifts()
        val reminders = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 2)
        val times = reminders.map { it.at.toInstant() }
        assertEquals("必须按时间升序", times.sorted(), times)
        assertEquals("同一时刻同类型不应重复", reminders.size, reminders.distinctBy { it.key() }.size)
    }

    @Test fun crossesMidnightShift() {
        // 22:00–06:00 夜班，结束时刻在次日
        val range = TimeRange(22, 0, 6, 0)
        assertTrue(range.crossesMidnight)
        val settings = OffWorkSettings(enabled = true, ranges = listOf(range), weekdays = setOf(1, 2, 3, 4, 5))
        val onEnd = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 1)
            .first { it.kind == ReminderKind.ON_END }
        assertEquals(6, onEnd.at.hour)
        assertEquals(28, onEnd.at.dayOfMonth)
    }

    @Test fun labelFormatting() {
        assertEquals("09:00–18:00", TimeRange(9, 0, 18, 0).label())
        assertEquals("13:30–17:45", TimeRange(13, 30, 17, 45).label())
    }

    @Test fun reminderTexts() {
        assertEquals("还有 10 分钟上班", ReminderKind.BEFORE_START.text(10))
        assertEquals("上班时间到了", ReminderKind.ON_START.text(0))
        assertEquals("还有 5 分钟下班", ReminderKind.BEFORE_END.text(5))
        assertEquals("下班时间到了", ReminderKind.ON_END.text(0))
        assertEquals("休息时间到了", ReminderKind.BREAK_START.text(0))
        assertEquals("休息结束，继续上班", ReminderKind.BREAK_END.text(0))
    }

    // ---------- 上班 / 下班提醒总开关 ----------

    @Test fun workStartMasterOffBlocksStartReminders() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0,
                remindBeforeStart = true, remindOnStart = false,
                advanceMinutesList = listOf(5))),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val kinds = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0).map { it.kind }
        assertFalse("上班提醒关着时选了提前档位也不应有上班前提醒", kinds.contains(ReminderKind.BEFORE_START))
        assertFalse("上班提醒关着时不应有上班到点提醒", kinds.contains(ReminderKind.ON_START))
        assertTrue("下班提醒不受影响", kinds.contains(ReminderKind.ON_END))
    }

    @Test fun workEndMasterOffBlocksEndReminders() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0,
                remindBeforeEnd = true, remindOnEnd = false,
                advanceMinutesList = listOf(5))),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val kinds = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0).map { it.kind }
        assertFalse(kinds.contains(ReminderKind.BEFORE_END))
        assertFalse(kinds.contains(ReminderKind.ON_END))
    }

    @Test fun workStartMasterOnWithDetailsOffStillSilent() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0,
                remindWorkStart = true,
                remindBeforeStart = false, remindOnStart = false)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val kinds = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0).map { it.kind }
        assertFalse(kinds.contains(ReminderKind.ON_START))
        assertFalse(kinds.contains(ReminderKind.BEFORE_START))
    }

    // ---------- 自定义休息时间 ----------

    @Test fun customBreakOverridesNaturalGap() {
        // 两段之间自然间隙是 12:00–13:30，但自定义成 12:10–13:00
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(
                TimeRange(9, 0, 12, 0, breakStartMinuteOfDay = 12 * 60 + 10, breakEndMinuteOfDay = 13 * 60),
                TimeRange(13, 30, 18, 0)
            ),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val reminders = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0)
        val breakStart = reminders.first { it.kind == ReminderKind.BREAK_START }
        assertEquals(12, breakStart.at.hour)
        assertEquals(10, breakStart.at.minute)
        val breakEnd = reminders.first { it.kind == ReminderKind.BREAK_END }
        assertEquals(13, breakEnd.at.hour)
        assertEquals(0, breakEnd.at.minute)
        // 自定义生效后不应再出现自然间隙推导出的 13:30 休息结束
        assertEquals("休息相关提醒不应重复", 2,
            reminders.count { it.kind == ReminderKind.BREAK_START || it.kind == ReminderKind.BREAK_END })
    }

    @Test fun hasCustomBreakFlag() {
        assertFalse(TimeRange().hasCustomBreak)
        assertTrue(TimeRange(breakStartMinuteOfDay = 720, breakEndMinuteOfDay = 780).hasCustomBreak)
        // 只填一半不算有效自定义
        assertFalse(TimeRange(breakStartMinuteOfDay = 720, breakEndMinuteOfDay = -1).hasCustomBreak)
    }

    // ---------- 编码向后兼容 ----------

    @Test fun decodeOldFormatUsesDefaults() {
        // 旧版只有 13 个字段：末尾 4 个新字段应回落到默认值
        val old = "9,0,18,0,1,10,5,0,0,1,1,1,1"
        val decoded = OffWorkSettingsStorage.decodeRangeForTest(old)
        assertTrue(decoded != null)
        assertEquals(false, decoded!!.remindWorkStart)
        assertEquals(true, decoded.remindWorkEnd)
        assertFalse(decoded.hasCustomBreak)
    }

    @Test fun encodeDecodeRoundTrip() {
        val origin = TimeRange(8, 30, 17, 45,
            enabled = false, advanceStartMinutes = 15, advanceEndMinutes = 3,
            remindWorkStart = true, remindOnStart = true,
            remindBeforeEnd = false, remindOnEnd = false,
            remindBreakStart = false, remindBreakEnd = true,
            breakStartMinuteOfDay = 11 * 60 + 30, breakEndMinuteOfDay = 12 * 60 + 45)
        val text = OffWorkSettingsStorage.encodeRangeForTest(origin)
        val back = OffWorkSettingsStorage.decodeRangeForTest(text)
        assertEquals(origin, back)
    }

    // ---------- 休息前提醒 / 任意分钟数 ----------

    @Test fun beforeBreakUsesNaturalGapStart() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(
                TimeRange(9, 0, 12, 0, remindBeforeBreak = true, advanceBreakMinutes = 7),
                TimeRange(13, 30, 18, 0)
            ),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val beforeBreak = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0)
            .first { it.kind == ReminderKind.BEFORE_BREAK }
        // 自然间隙休息开始 = 12:00，提前 7 分钟 = 11:53
        assertEquals(11, beforeBreak.at.hour)
        assertEquals(53, beforeBreak.at.minute)
        assertEquals(7, beforeBreak.minutes)
    }

    @Test fun beforeBreakUsesCustomBreakStart() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(
                TimeRange(9, 0, 12, 0,
                    remindBeforeBreak = true, advanceBreakMinutes = 20,
                    breakStartMinuteOfDay = 12 * 60 + 30,
                    breakEndMinuteOfDay = 13 * 60 + 30),
                TimeRange(13, 30, 18, 0)
            ),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val beforeBreak = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0)
            .first { it.kind == ReminderKind.BEFORE_BREAK }
        // 自定义休息开始 12:30，提前 20 分钟 = 12:10
        assertEquals(12, beforeBreak.at.hour)
        assertEquals(10, beforeBreak.at.minute)
    }

    @Test fun beforeBreakWhenLastRangeProducesNothing() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0, remindBeforeBreak = true, advanceBreakMinutes = 5)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val kinds = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0).map { it.kind }
        assertFalse("单段没有休息，不应有休息前提醒", kinds.contains(ReminderKind.BEFORE_BREAK))
    }

    @Test fun arbitraryAdvanceMinutesAreHonoured() {
        // 非整档的分钟数（如 7、13、23）必须原样生效
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0,
                remindOnStart = true, remindBeforeStart = true, advanceStartMinutes = 23,
                remindBeforeEnd = true, advanceEndMinutes = 13)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val reminders = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0)
        val beforeStart = reminders.first { it.kind == ReminderKind.BEFORE_START }
        assertEquals(8, beforeStart.at.hour)
        assertEquals(37, beforeStart.at.minute)
        val beforeEnd = reminders.first { it.kind == ReminderKind.BEFORE_END }
        assertEquals(17, beforeEnd.at.hour)
        assertEquals(47, beforeEnd.at.minute)
    }

    @Test fun ladderAdvanceRemindsAtEachStep() {
        // 阶梯提醒：提前 30/15/5 分钟各一次，含自定义档位
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0,
                remindWorkStart = true, remindOnStart = true,
                remindBeforeStart = true, remindBeforeEnd = true,
                advanceMinutesList = listOf(5, 30, 15, 15))),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val reminders = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0)
        val beforeStart = reminders.filter { it.kind == ReminderKind.BEFORE_START }
        assertEquals(listOf(30, 15, 5), beforeStart.map { it.minutes })
        assertEquals(listOf("08:30", "08:45", "08:55"),
            beforeStart.map { "%02d:%02d".format(it.at.hour, it.at.minute) })
        val beforeEnd = reminders.filter { it.kind == ReminderKind.BEFORE_END }
        assertEquals(listOf(30, 15, 5), beforeEnd.map { it.minutes })
    }

    @Test fun customAdvanceMinutesInLadder() {
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0,
                remindWorkEnd = true, remindBeforeEnd = true,
                advanceMinutesList = listOf(47, 7))),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val beforeEnd = settings.upcomingReminders(date("2026-11-27T07:00:00"), days = 0)
            .filter { it.kind == ReminderKind.BEFORE_END }
        assertEquals(listOf(47, 7), beforeEnd.map { it.minutes })
        assertEquals("17:13", "%02d:%02d".format(beforeEnd[0].at.hour, beforeEnd[0].at.minute))
    }

    @Test fun encodeDecodeKeepsLadderAdvance() {
        val origin = TimeRange(9, 0, 18, 0,
            remindBeforeStart = true, remindBeforeEnd = true, remindBeforeBreak = true,
            advanceStartMinutes = 30, advanceEndMinutes = 30, advanceBreakMinutes = 30,
            advanceMinutesList = listOf(30, 15, 5))
        val back = OffWorkSettingsStorage.decodeRangeForTest(
            OffWorkSettingsStorage.encodeRangeForTest(origin)
        )
        assertEquals(origin, back)
    }

    @Test fun legacySingleAdvanceStillWorksWithoutLadder() {
        val range = TimeRange(9, 0, 18, 0,
            remindBeforeEnd = true, advanceEndMinutes = 13)
        assertEquals(listOf(13), range.effectiveAdvanceMinutes(true, 13))
        assertEquals(emptyList<Int>(), range.effectiveAdvanceMinutes(false, 13))
    }

    @Test fun statutoryWorkdaySkipsHolidayAndIncludesMakeupDay() {
        // 工作日预设按法定安排：2027-01-01 周五元旦放假不提醒，
        // 2027-01-31 周日调休上班要提醒（国办发明电〔2026〕10号）
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        assertTrue(
            settings.upcomingReminders(date("2027-01-01T07:00:00"), days = 0).isEmpty()
        )
        assertTrue(
            settings.upcomingReminders(date("2027-01-31T07:00:00"), days = 0)
                .any { it.kind == ReminderKind.ON_END }
        )
        // 春节假期内不提醒，2月14日调休上班提醒
        assertTrue(
            settings.upcomingReminders(date("2027-02-10T07:00:00"), days = 0).isEmpty()
        )
        assertTrue(
            settings.upcomingReminders(date("2027-02-14T07:00:00"), days = 0)
                .any { it.kind == ReminderKind.ON_END }
        )
    }

    @Test fun customWeekdaysIgnoreStatutoryCalendar() {
        // 自定义星期只按星期判定：选了周五，元旦周五照样提醒
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 18, 0)),
            weekdays = setOf(5)
        )
        assertTrue(
            settings.upcomingReminders(date("2027-01-01T07:00:00"), days = 0)
                .any { it.kind == ReminderKind.ON_END }
        )
    }

    @Test fun firedKeysPruneExpiredAndMalformed() {
        val now = 1_800_000_000_000L
        val recent = OffWorkScheduler.firedKey(ReminderKind.ON_END, now - 60_000)
        val old = OffWorkScheduler.firedKey(
            ReminderKind.ON_END, now - 3L * 24 * 60 * 60 * 1000
        )
        val pruned = OffWorkScheduler.pruneFiredKeys(
            setOf(recent, old, "garbage", "ON_END@notanumber"), now
        )
        assertEquals(setOf(recent), pruned)
    }

    @Test fun beforeBreakText() {
        assertEquals("还有 8 分钟休息", ReminderKind.BEFORE_BREAK.text(8))
    }

    @Test fun encodeDecodeKeepsBeforeBreakFields() {
        val origin = TimeRange(9, 0, 12, 0,
            remindBeforeBreak = true, advanceBreakMinutes = 17,
            breakStartMinuteOfDay = 12 * 60, breakEndMinuteOfDay = 13 * 60)
        val back = OffWorkSettingsStorage.decodeRangeForTest(
            OffWorkSettingsStorage.encodeRangeForTest(origin)
        )
        assertEquals(origin, back)
    }

    @Test fun advanceMinutesAreClampedToUpperBound() {
        // 超出上限的值在解码时应被钳制，避免异常数据导致离谱排程
        val encoded = "9,0,18,0,1,999,999,0,0,1,1,1,1,0,1,-1,-1,0,999"
        val decoded = OffWorkSettingsStorage.decodeRangeForTest(encoded)
        assertEquals(MAX_ADVANCE_MINUTES, decoded!!.advanceStartMinutes)
        assertEquals(MAX_ADVANCE_MINUTES, decoded.advanceEndMinutes)
        assertEquals(MAX_ADVANCE_MINUTES, decoded.advanceBreakMinutes)
    }

    // ---------- 播放设备策略 ----------

    @Test fun alwaysPolicySpeaksWithAndWithoutHeadset() {
        val settings = OffWorkSettings(devicePolicy = DevicePolicy.ALWAYS, vibrate = true)
        assertTrue(settings.decideOutput(true).speak)
        assertTrue(settings.decideOutput(false).speak)
        assertTrue(settings.decideOutput(false).vibrate)
    }

    @Test fun headsetOnlyIsSilentWithoutHeadset() {
        val settings = OffWorkSettings(devicePolicy = DevicePolicy.HEADSET_ONLY, vibrate = true)
        // 有耳机：正常播报 + 振动
        assertTrue(settings.decideOutput(true).speak)
        assertTrue(settings.decideOutput(true).vibrate)
        // 无耳机：既不播也不振
        assertFalse(settings.decideOutput(false).speak)
        assertFalse(settings.decideOutput(false).vibrate)
    }

    @Test fun headsetSpeakElseVibrateOnlyWithoutHeadset() {
        val settings = OffWorkSettings(
            devicePolicy = DevicePolicy.HEADSET_SPEAK_ELSE_VIBRATE, vibrate = true
        )
        // 有耳机：播报 + 振动
        assertTrue(settings.decideOutput(true).speak)
        assertTrue(settings.decideOutput(true).vibrate)
        // 仅扬声器：不播报，但振动
        assertFalse("扬声器下不发声", settings.decideOutput(false).speak)
        assertTrue("扬声器下仍振动", settings.decideOutput(false).vibrate)
    }

    @Test fun vibrateSwitchOffDisablesVibrationEverywhere() {
        val settings = OffWorkSettings(
            devicePolicy = DevicePolicy.HEADSET_SPEAK_ELSE_VIBRATE, vibrate = false
        )
        assertFalse(settings.decideOutput(true).vibrate)
        assertFalse(settings.decideOutput(false).vibrate)
        assertTrue(settings.decideOutput(true).speak)
    }

    @Test fun devicePolicyDefaultsToAlways() {
        assertEquals(DevicePolicy.ALWAYS, OffWorkSettings().devicePolicy)
    }

    @Test fun devicePolicyLabelsAreDistinct() {
        val labels = DevicePolicy.values().map { it.label() }
        assertEquals(DevicePolicy.values().size, labels.distinct().size)
        assertTrue(labels.all { it.isNotBlank() })
    }

    // ---------- 上下班与休息使用不同振动模式 ----------

    @Test fun breakRemindersUseBreakVibrateMode() {
        val settings = OffWorkSettings(
            vibrateMode = VibrateMode.SHORT,
            breakVibrateMode = VibrateMode.LONG
        )
        // 休息相关三种都用休息模式
        assertEquals(VibrateMode.LONG, settings.vibrateModeFor(ReminderKind.BEFORE_BREAK))
        assertEquals(VibrateMode.LONG, settings.vibrateModeFor(ReminderKind.BREAK_START))
        assertEquals(VibrateMode.LONG, settings.vibrateModeFor(ReminderKind.BREAK_END))
    }

    @Test fun workRemindersUseWorkVibrateMode() {
        val settings = OffWorkSettings(
            vibrateMode = VibrateMode.SHORT,
            breakVibrateMode = VibrateMode.LONG
        )
        assertEquals(VibrateMode.SHORT, settings.vibrateModeFor(ReminderKind.BEFORE_START))
        assertEquals(VibrateMode.SHORT, settings.vibrateModeFor(ReminderKind.ON_START))
        assertEquals(VibrateMode.SHORT, settings.vibrateModeFor(ReminderKind.BEFORE_END))
        assertEquals(VibrateMode.SHORT, settings.vibrateModeFor(ReminderKind.ON_END))
    }

    @Test fun breakVibrateModeDefaultsDifferFromWork() {
        val settings = OffWorkSettings()
        // 默认在手机上不掏出来也能分辨：上下班短振，休息两次短振
        assertEquals(VibrateMode.SHORT, settings.vibrateMode)
        assertEquals(VibrateMode.DOUBLE, settings.breakVibrateMode)
        assertTrue(
            "默认两种模式应不同，便于区分",
            settings.vibrateMode != settings.breakVibrateMode
        )
    }

    // ---------- 「仅扬声器只振动」必须真的不出声 ----------

    @Test fun headsetSpeakElseVibrateIsSilentOnSpeaker() {
        // 这是用户实际报告的场景：无耳机时不能播报，只能振动
        val settings = OffWorkSettings(
            devicePolicy = DevicePolicy.HEADSET_SPEAK_ELSE_VIBRATE,
            vibrate = true
        )
        val speakerOnly = settings.decideOutput(headset = false)
        assertFalse("扬声器下绝不能播报", speakerOnly.speak)
        assertTrue("扬声器下应振动", speakerOnly.vibrate)
    }

    @Test fun headsetSpeakElseVibrateSpeaksOnHeadset() {
        val settings = OffWorkSettings(
            devicePolicy = DevicePolicy.HEADSET_SPEAK_ELSE_VIBRATE,
            vibrate = true
        )
        val onHeadset = settings.decideOutput(headset = true)
        assertTrue(onHeadset.speak)
        assertTrue(onHeadset.vibrate)
    }

    @Test fun headsetOnlyIsSilentIncludingVibrationOnSpeaker() {
        val settings = OffWorkSettings(devicePolicy = DevicePolicy.HEADSET_ONLY, vibrate = true)
        val speakerOnly = settings.decideOutput(headset = false)
        assertFalse("仅耳机模式：扬声器下不播报", speakerOnly.speak)
        assertFalse("仅耳机模式：扬声器下也不振动", speakerOnly.vibrate)
    }

    // ---------- 提醒铃声 ----------

    @Test fun chimeIsOffByDefault() {
        val settings = OffWorkSettings()
        assertFalse("默认不播放提示音，避免突然多一声打扰", settings.chimeEnabled)
        assertEquals(ChimeSource.DEFAULT, settings.chimeSource)
    }

    @Test fun chimeDescriptionReflectsState() {
        assertEquals("不播放提示音", OffWorkSettings(chimeEnabled = false).chimeDescription())
        assertEquals(
            "内置提示音",
            OffWorkSettings(chimeEnabled = true, chimeSource = ChimeSource.DEFAULT).chimeDescription()
        )
        assertEquals(
            "未选择铃声",
            OffWorkSettings(chimeEnabled = true, chimeSource = ChimeSource.SYSTEM, chimeUri = "").chimeDescription()
        )
        assertEquals(
            "我的铃声",
            OffWorkSettings(
                chimeEnabled = true, chimeSource = ChimeSource.SYSTEM,
                chimeUri = "content://x", chimeLabel = "我的铃声"
            ).chimeDescription()
        )
    }

    @Test fun systemChimeWithoutLabelFallsBack() {
        val described = OffWorkSettings(
            chimeEnabled = true, chimeSource = ChimeSource.SYSTEM, chimeUri = "content://x", chimeLabel = ""
        ).chimeDescription()
        assertEquals("系统铃声", described)
    }

    // ---------- 铃声开关映射（防止静音死锁） ----------

    @Test fun resolveChimeSourceDisablesToSilent() {
        assertEquals(ChimeSource.SILENT, Extras.resolveChimeSource(false, ChimeSource.DEFAULT))
        assertEquals(ChimeSource.SILENT, Extras.resolveChimeSource(false, ChimeSource.SYSTEM))
    }

    @Test fun resolveChimeSourceRecoversFromSilent() {
        // 关掉再打开时若来源还是 SILENT，必须回到内置提示音，
        // 否则开关打开了却依然静音（曾经的真实缺陷）
        assertEquals(ChimeSource.DEFAULT, Extras.resolveChimeSource(true, ChimeSource.SILENT))
    }

    @Test fun resolveChimeSourceKeepsCurrentWhenEnabled() {
        assertEquals(ChimeSource.DEFAULT, Extras.resolveChimeSource(true, ChimeSource.DEFAULT))
        assertEquals(ChimeSource.SYSTEM, Extras.resolveChimeSource(true, ChimeSource.SYSTEM))
    }

    // ---------- 提醒时刻准确性 / 过期宽限 ----------

    @Test fun beforeEndFiresExactlyAdvanceMinutesEarly() {
        // 12:50 下班、提前 3 分钟 → 必须正好是 12:47
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 12, 50, advanceEndMinutes = 3, remindBeforeEnd = true)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val before = settings.upcomingReminders(date("2026-12-03T12:40:00"), days = 0)
            .first { it.kind == ReminderKind.BEFORE_END }
        assertEquals(12, before.at.hour)
        assertEquals(47, before.at.minute)
        assertEquals(3, before.minutes)
    }

    @Test fun advanceReminderKeptWhenOnlySlightlyLate() {
        // 12:47 的提醒，在 12:47:05 重排（迟到 5 秒）仍应保留：
        // 系统时钟抖动、重排延迟都在容差内，不能因此漏播
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 12, 50, advanceEndMinutes = 3, remindBeforeEnd = true)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val stillThere = settings.upcomingReminders(date("2026-12-03T12:47:05"), days = 0)
            .any { it.kind == ReminderKind.BEFORE_END }
        assertTrue("迟到 5 秒仍在容差内，应保留", stillThere)
    }

    @Test fun advanceReminderDroppedWhenClearlyLate() {
        // 迟到 30 秒已超过容差：此时再念「还有 3 分钟」会与实际不符
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 12, 50, advanceEndMinutes = 3, remindBeforeEnd = true)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val dropped = settings.upcomingReminders(date("2026-12-03T12:47:30"), days = 0)
            .none { it.kind == ReminderKind.BEFORE_END }
        assertTrue("迟到超过容差应跳过，避免错报剩余分钟", dropped)
    }

    @Test fun longExpiredReminderIsDropped() {
        // 12:47 的提醒，到 12:55 早已无效，应被丢弃
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(TimeRange(9, 0, 12, 50, advanceEndMinutes = 3, remindBeforeEnd = true)),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val dropped = settings.upcomingReminders(date("2026-12-03T12:55:00"), days = 0)
            .none { it.kind == ReminderKind.BEFORE_END }
        assertTrue("过期很久的提醒应被丢弃", dropped)
    }

    @Test fun graceWindowIsNinetySeconds() {
        assertEquals(90L, GRACE_SECONDS)
    }

    // ---------- 休息前提醒：迟到必须跳过，不能错报 ----------

    @Test fun beforeBreakOnTimeWithCustomBreak() {
        // 自定义休息 12:00-13:30，提前 3 分钟 → 应正好 11:57
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(
                TimeRange(9, 0, 12, 0,
                    remindBeforeBreak = true, advanceBreakMinutes = 3,
                    breakStartMinuteOfDay = 12 * 60, breakEndMinuteOfDay = 13 * 60 + 30)
            ),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val before = settings.upcomingReminders(date("2026-12-03T11:50:00"), days = 0)
            .first { it.kind == ReminderKind.BEFORE_BREAK }
        assertEquals(11, before.at.hour)
        assertEquals(57, before.at.minute)
        assertEquals(3, before.minutes)
    }

    @Test fun beforeBreakDroppedWhenLate() {
        // 到了 11:58 才重排：11:57 那条已迟到 1 分钟，
        // 再播「还有 3 分钟休息」与事实不符，必须丢弃
        val settings = OffWorkSettings(
            enabled = true,
            ranges = listOf(
                TimeRange(9, 0, 12, 0,
                    remindBeforeBreak = true, advanceBreakMinutes = 3,
                    breakStartMinuteOfDay = 12 * 60, breakEndMinuteOfDay = 13 * 60 + 30)
            ),
            weekdays = setOf(1, 2, 3, 4, 5)
        )
        val kinds = settings.upcomingReminders(date("2026-12-03T11:58:00"), days = 0).map { it.kind }
        assertFalse("迟到的休息前提醒应被跳过", kinds.contains(ReminderKind.BEFORE_BREAK))
        assertTrue("休息开始提醒不受影响", kinds.contains(ReminderKind.BREAK_START))
    }

    @Test fun advanceKindClassification() {
        assertTrue(ReminderKind.BEFORE_BREAK.isAdvanceKind())
        assertTrue(ReminderKind.BEFORE_START.isAdvanceKind())
        assertTrue(ReminderKind.BEFORE_END.isAdvanceKind())
        // 到点类提醒迟到仍要播，不受限制
        assertFalse(ReminderKind.BREAK_START.isAdvanceKind())
        assertFalse(ReminderKind.ON_START.isAdvanceKind())
        assertFalse(ReminderKind.ON_END.isAdvanceKind())
        assertFalse(ReminderKind.BREAK_END.isAdvanceKind())
    }

    @Test fun lateToleranceIsSmall() {
        assertTrue("迟到容差必须很小，否则会错报剩余分钟", ADVANCE_LATE_TOLERANCE_SECONDS <= 30L)
    }

    // ---------- 报时侧（Extras）也要支持设备策略 ----------

    @Test fun clockAlwaysPolicySpeaksAndDoesNotVibrate() {
        val extras = Extras(devicePolicy = DevicePolicy.ALWAYS)
        assertTrue(extras.decideOutput(true).speak)
        assertTrue(extras.decideOutput(false).speak)
        // 总是播报不需要靠振动兜底，避免多余打扰
        assertFalse(extras.decideOutput(false).vibrate)
    }

    @Test fun clockHeadsetOnlyIsSilentOnSpeaker() {
        val extras = Extras(devicePolicy = DevicePolicy.HEADSET_ONLY)
        assertTrue(extras.decideOutput(true).speak)
        assertFalse(extras.decideOutput(false).speak)
        assertFalse(extras.decideOutput(false).vibrate)
    }

    @Test fun clockSpeakerOnlyVibratesInstead() {
        // 本次需求：报时也能「只耳机播报，扬声器只振动」
        val extras = Extras(devicePolicy = DevicePolicy.HEADSET_SPEAK_ELSE_VIBRATE)
        val onHeadset = extras.decideOutput(true)
        assertTrue("耳机时播报", onHeadset.speak)
        assertFalse("耳机时不需要额外振动", onHeadset.vibrate)

        val onSpeaker = extras.decideOutput(false)
        assertFalse("扬声器时不播报", onSpeaker.speak)
        assertTrue("扬声器时改振动", onSpeaker.vibrate)
    }

    @Test fun clockDevicePolicyDefaultsToAlways() {
        assertEquals(DevicePolicy.ALWAYS, Extras().devicePolicy)
    }

    @Test fun vibrateDefaults() {
        val settings = OffWorkSettings()
        assertTrue(settings.vibrate)
        assertEquals(VibrateMode.SHORT, settings.vibrateMode)
        assertEquals(setOf(1, 2, 3, 4, 5), settings.weekdays)
    }
}
