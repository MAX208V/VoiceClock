package com.example.voiceclock

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.*
import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime

/**
 * 今日报时记录页。配色与主界面同一套主题：
 * 宝钗·蘅芜（蜜合底、雪洞白卡、金边、牡丹标题）或默认深墨，
 * 深浅模式均适配，不再是系统默认白底。
 */
class HistoryActivity : Activity() {
    private lateinit var date: TextView
    private lateinit var entries: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private val rollover = object : Runnable {
        override fun run() { refresh(); scheduleRollover() }
    }

    private fun isBaochai(): Boolean = ThemeSettings.isBaochai(this)
    private fun isNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun bgColor(): Int = when {
        isBaochai() && isNight() -> 0xFF141C19.toInt()
        isBaochai() -> 0xFFF5EFE3.toInt()
        isNight() -> 0xFF0F1115.toInt()
        else -> 0xFFF5F6F8.toInt()
    }

    private fun cardColor(): Int = when {
        isBaochai() && isNight() -> 0xFF1E2A25.toInt()
        isBaochai() -> 0xFFFFFDF7.toInt()
        isNight() -> 0xFF1A1E24.toInt()
        else -> 0xFFFFFFFF.toInt()
    }

    private fun primaryTextColor(): Int = when {
        isBaochai() && isNight() -> 0xFFF0E7D6.toInt()
        isBaochai() -> 0xFF2B2620.toInt()
        isNight() -> 0xFFF2F4F7.toInt()
        else -> 0xFF101418.toInt()
    }

    private fun secondaryTextColor(): Int = when {
        isBaochai() && isNight() -> 0xFFA79E8C.toInt()
        isBaochai() -> 0xFF8A7D6B.toInt()
        isNight() -> 0xFF9AA3AF.toInt()
        else -> 0xFF667085.toInt()
    }

    private fun roundedBg(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeColor != null) setStroke(maxOf(1, dp(1)), strokeColor)
        }

    private fun styleButton(button: Button, iconRes: Int) {
        button.isAllCaps = false
        button.textSize = 15f
        button.setTextColor(primaryTextColor())
        button.background = if (isBaochai()) {
            roundedBg(if (isNight()) cardColor() else 0xFFFBF6EA.toInt(), 14, 0xFFC9A24B.toInt())
        } else {
            roundedBg(cardColor(), 14, if (isNight()) 0x26FFFFFF else 0x1A101418)
        }
        button.minHeight = dp(48)
        if (isBaochai()) {
            val icon = getDrawable(iconRes)?.mutate()
            icon?.setBounds(0, 0, dp(22), dp(22))
            button.setCompoundDrawables(icon, null, null, null)
            button.compoundDrawablePadding = dp(7)
        }
        button.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(6), 0, dp(6)) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(bgColor())
        }
        root.addView(Button(this).apply {
            text = "返回报时设置"
            styleButton(this, R.drawable.ic_ruyi)
            setOnClickListener { finish() }
        })
        root.addView(TextView(this).apply {
            text = "今日报时记录"
            textSize = 24f
            setTextColor(primaryTextColor())
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(14), 0, dp(4))
            if (isBaochai()) {
                val peony = getDrawable(R.drawable.ic_peony)?.mutate()
                peony?.setBounds(0, 0, dp(26), dp(26))
                setCompoundDrawables(peony, null, null, null)
                compoundDrawablePadding = dp(8)
            }
        })
        root.addView(TextView(this).apply {
            text = "只保留当天记录。语音完整播放后记录，包含自动报时和试听。"
            textSize = 14f
            setTextColor(secondaryTextColor())
        })
        date = TextView(this).apply {
            textSize = 18f
            setTextColor(primaryTextColor())
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(8))
        }
        root.addView(date)
        root.addView(Button(this).apply {
            text = "刷新记录"
            styleButton(this, R.drawable.ic_fan)
            setOnClickListener { refresh(); scheduleRollover() }
        })
        entries = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(entries)
        setContentView(ScrollView(this).apply {
            setBackgroundColor(bgColor())
            addView(root)
            setOnApplyWindowInsetsListener { view, insets -> view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom); insets }
        })
    }
    override fun onResume() { super.onResume(); refresh(); scheduleRollover() }
    override fun onPause() { handler.removeCallbacks(rollover); super.onPause() }
    private fun scheduleRollover() {
        handler.removeCallbacks(rollover)
        val now = ZonedDateTime.now()
        val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
        handler.postDelayed(rollover, Duration.between(now, midnight).toMillis().coerceAtLeast(1) + 500)
    }
    private fun refresh() {
        date.text = LocalDate.now().toString()
        val rows = SpeechHistory(this).use { it.today() }
        entries.removeAllViews()
        entries.addView(TextView(this).apply {
            text = if (rows.isEmpty()) "今天暂无成功报时记录" else "今天成功报时 ${rows.size} 次"
            textSize = 16f
            setTextColor(secondaryTextColor())
            setPadding(0, dp(10), 0, dp(6))
        })
        rows.forEach { value ->
            entries.addView(TextView(this).apply {
                text = value
                textSize = 15f
                setTextColor(primaryTextColor())
                background = roundedBg(
                    cardColor(), 14,
                    if (isBaochai()) 0x55C9A24B.toInt()
                    else if (isNight()) 0x26FFFFFF else 0x1A101418
                )
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(4), 0, dp(4)) }
            })
        }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
