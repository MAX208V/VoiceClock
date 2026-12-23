package com.example.voiceclock

import java.time.LocalDate

/**
 * 法定工作日判定（节假日 + 调休）。
 *
 * 数据来源：国务院办公厅关于2027年部分节假日安排的通知
 * （国办发明电〔2026〕10号，2026-11-05）。
 * 表外日期（2027 年以外）按周一至周五判定，次年安排公布后更新此表。
 */
object WorkCalendar {

    /** 2027 年放假区间（含首尾）。 */
    private val holidayRanges2027 = listOf(
        LocalDate.of(2027, 1, 1) to LocalDate.of(2027, 1, 3),   // 元旦
        LocalDate.of(2027, 2, 5) to LocalDate.of(2027, 2, 13),  // 春节
        LocalDate.of(2027, 4, 3) to LocalDate.of(2027, 4, 5),   // 清明节
        LocalDate.of(2027, 5, 1) to LocalDate.of(2027, 5, 5),   // 劳动节
        LocalDate.of(2027, 6, 9) to LocalDate.of(2027, 6, 9),   // 端午节
        LocalDate.of(2027, 9, 15) to LocalDate.of(2027, 9, 15), // 中秋节
        LocalDate.of(2027, 10, 1) to LocalDate.of(2027, 10, 7)  // 国庆节
    )

    /** 2027 年调休上班日（周末补班）。 */
    private val makeupWorkdays2027 = setOf(
        LocalDate.of(2027, 1, 31),
        LocalDate.of(2027, 2, 14),
        LocalDate.of(2027, 5, 8),
        LocalDate.of(2027, 9, 26),
        LocalDate.of(2027, 10, 9)
    )

    private val holidays2027: Set<LocalDate> = holidayRanges2027
        .flatMap { (start, end) ->
            generateSequence(start) { it.plusDays(1) }
                .takeWhile { !it.isAfter(end) }
                .toList()
        }
        .toSet()

    /** 该日期是否为法定工作日：调休上班算，放假不算，其余周一至周五算。 */
    fun isStatutoryWorkday(date: LocalDate): Boolean = when {
        date in makeupWorkdays2027 -> true
        date in holidays2027 -> false
        else -> date.dayOfWeek.value in 1..5
    }
}
