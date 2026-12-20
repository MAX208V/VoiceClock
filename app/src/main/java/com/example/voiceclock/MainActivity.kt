package com.example.voiceclock

import android.Manifest
import android.app.Activity
import android.app.TimePickerDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 设置界面。
 *
 * 交互约定：
 * - 所有设置项改动即自动保存，没有「保存设置」按钮；
 * - 若报时已开启，改动会通知服务重新排程立即生效；
 * - 提示音可调用系统铃声选择器更换。
 */
class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private var statusView: TextView? = null
    private var previewView: TextView? = null
    private var modeSpinner: Spinner? = null
    private var intervalSpinner: Spinner? = null
    private var slotContainer: LinearLayout? = null
    private var weatherSwitch: Switch? = null
    private var solarTermSwitch: Switch? = null
    // 上下班提醒
    private var offWorkEnabledSwitch: Switch? = null
    private var offWorkDevicePolicySpinner: Spinner? = null
    private var offWorkVibrateSwitch: Switch? = null
    private var offWorkVibrateModeSpinner: Spinner? = null
    private var offWorkBreakVibrateModeSpinner: Spinner? = null
    private var offWorkChimeStatus: TextView? = null
    private var offWorkPreviewSpinner: Spinner? = null
    private var clockDevicePolicySpinner: Spinner? = null
    private var clockDeviceStatusRef: TextView? = null
    private var offWorkDeviceStatusRef: TextView? = null
    /** 音频输出变化监听，用于自动刷新「当前输出设备」显示。 */
    private var deviceCallback: android.media.AudioDeviceCallback? = null
    private var offWorkRangeContainer: LinearLayout? = null
    private var offWorkDetailContainer: LinearLayout? = null
    private val offWorkDayChecks = ArrayList<CheckBox>()
    // 时间总开关 + 细粒度
    private var timeSwitch: Switch? = null
    private var speakClockSwitch: Switch? = null
    private var speakDateSwitch: Switch? = null
    private var speakWeekdaySwitch: Switch? = null
    private var speakPeriodSwitch: Switch? = null
    // 天气细粒度
    private var speakWeatherTextSwitch: Switch? = null
    private var speakTemperatureSwitch: Switch? = null
    private var speakApparentSwitch: Switch? = null
    private var speakPrecipitationSwitch: Switch? = null
    private var autoLocateSwitch: Switch? = null
    private var duckSwitch: Switch? = null
    private var cityInput: EditText? = null
    private var waveformView: WaveformView? = null
    private var chimeLengthHint: TextView? = null
    private var toggleButton: Button? = null

    private val dayChecks = ArrayList<CheckBox>()
    private val slots = ArrayList<TimeSlot>()
    private val intervals = listOf(1, 5, 10, 15, 30, 60)

    private var tts: TextToSpeech? = null
    private var speechReady = false
    private var speechInitialized = false
    private val previewTracker = SpeechTracker()
    private var executor: java.util.concurrent.ExecutorService? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var focusHelper: AudioFocusHelper? = null
    private var chimePlayer: ChimePlayer? = null

    /** 程序化设置控件时抑制自动保存。 */
    private var suppressAutoSave = false

    /** 输入框防抖保存。 */
    private val citySaveRunnable = Runnable { persistAll() }

    @Volatile private var lastWeatherSpeech: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            executor = Executors.newSingleThreadExecutor()
            buildUi()
            // 界面就绪后开始监听耳机/蓝牙插拔，自动刷新输出设备显示
            startDeviceMonitoring()
        } catch (error: Throwable) {
            showFatal("界面初始化失败", error)
        }
    }

    private fun focus(): AudioFocusHelper =
        focusHelper ?: AudioFocusHelper(applicationContext).also { focusHelper = it }

    private fun chime(): ChimePlayer =
        chimePlayer ?: ChimePlayer(applicationContext).also { chimePlayer = it }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun showFatal(title: String, error: Throwable) {
        val detail = buildString {
            append(title).append('\n')
            append(error.javaClass.name).append(": ").append(error.message ?: "").append("\n\n")
            error.cause?.let {
                append("Caused by: ").append(it.javaClass.name).append(": ").append(it.message ?: "").append("\n\n")
            }
            append(error.stackTraceToString().take(1200))
        }
        try {
            val view = TextView(this)
            view.text = detail
            view.textSize = 12f
            view.setPadding(dp(16), dp(48), dp(16), dp(16))
            val scroll = ScrollView(this)
            scroll.addView(view)
            setContentView(scroll)
        } catch (_: Throwable) {
            // 无能为力
        }
    }

    private fun buildUi() {
        SpeechHistory(this).use { it.clearExpired() }
        val saved = Settings.load(this)
        val extras = Settings.extras(this)

        // ---------- 顶部标签页 ----------
        // 「语音报时」与「上下班提醒」分屏显示，各自一个 ScrollView，
        // 避免两类设置混在同一个长列表里难以查找。
        val outer = LinearLayout(this)
        outer.orientation = LinearLayout.VERTICAL
        outer.setBackgroundColor(bgColor())

        // 顶部标签栏：用 TextView + 下划线指示器，贴合 Material 风格，
        // 避免按钮自带边框和按压涟漪破坏统一感。
        val tabRow = LinearLayout(this)
        tabRow.orientation = LinearLayout.HORIZONTAL
        tabRow.background = roundedBg(cardColor(), 999, themeDividerColor())
        tabRow.setPadding(dp(4), dp(4), dp(4), dp(4))
        tabRow.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(dp(16), dp(10), dp(16), dp(4)) }

        val clockTab = buildTab("语音报时")
        tabRow.addView(clockTab.root)
        val offWorkTab = buildTab("上下班提醒")
        tabRow.addView(offWorkTab.root)

        // 标签栏下方一条细分隔线，与分隔线颜色一致
        val tabBar = LinearLayout(this)
        tabBar.orientation = LinearLayout.VERTICAL
        tabBar.addView(tabRow)
        val tabDivider = View(this)
        tabDivider.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, maxOf(1, dp(1))
        )
        tabDivider.setBackgroundColor(0x00000000)
        tabDivider.visibility = View.GONE
        tabBar.addView(tabDivider)
        outer.addView(tabBar)

        val clockRoot = LinearLayout(this)
        clockRoot.orientation = LinearLayout.VERTICAL
        clockRoot.setPadding(dp(16), dp(4), dp(16), dp(32))
        val clockScroll = ScrollView(this)
        clockScroll.isFillViewport = true
        clockScroll.addView(clockRoot)

        val offWorkRoot = LinearLayout(this)
        offWorkRoot.orientation = LinearLayout.VERTICAL
        offWorkRoot.setPadding(dp(16), dp(4), dp(16), dp(32))
        val offWorkScroll = ScrollView(this)
        offWorkScroll.isFillViewport = true
        offWorkScroll.visibility = View.GONE
        offWorkScroll.addView(offWorkRoot)

        outer.addView(clockScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        outer.addView(offWorkScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        fun selectClock() {
            clockScroll.visibility = View.VISIBLE
            offWorkScroll.visibility = View.GONE
            setTabSelected(clockTab, true)
            setTabSelected(offWorkTab, false)
        }

        fun selectOffWork() {
            clockScroll.visibility = View.GONE
            offWorkScroll.visibility = View.VISIBLE
            setTabSelected(clockTab, false)
            setTabSelected(offWorkTab, true)
        }

        clockTab.root.setOnClickListener { selectClock() }
        offWorkTab.root.setOnClickListener { selectOffWork() }

        // 报时页继续使用变量名 root/scroll，减少下方大段代码改动
        val root = clockRoot
        val scroll = clockScroll
        // 上下班页
        val offRoot = offWorkRoot

        addLabel(root, "语音报时", 28f)
        addLabel(root, "时间 · 天气 · 节气，改动自动保存", 14f)

        // ---------- 播报内容 ----------
        addLabel(root, "播报内容", 20f)
        suppressAutoSave = true

        // 时间总开关 + 细粒度（细项默认折叠）
        timeSwitch = makeSwitch(root, "播报时间", extras.timeEnabled)
        val timeDetail = LinearLayout(this)
        timeDetail.orientation = LinearLayout.VERTICAL
        speakClockSwitch = makeSwitch(timeDetail, "时分", extras.speakClock)
        speakDateSwitch = makeSwitch(timeDetail, "日期", extras.speakDate)
        speakWeekdaySwitch = makeSwitch(timeDetail, "星期", extras.speakWeekday)
        speakPeriodSwitch = makeSwitch(timeDetail, "时段词（凌晨/上午…）", extras.speakPeriod)
        addDetailToggle(root, timeDetail)
        // 总开关关闭时，子项置灰，避免误以为还能生效
        timeSwitch?.setOnCheckedChangeListener { _, checked ->
            setTimeDetailEnabled(checked)
            onSettingChanged()
        }
        setTimeDetailEnabled(extras.timeEnabled)

        // 天气总开关 + 细粒度（细项默认折叠）
        weatherSwitch = makeSwitch(root, "播报天气", extras.weatherEnabled)
        val weatherDetail = LinearLayout(this)
        weatherDetail.orientation = LinearLayout.VERTICAL
        speakWeatherTextSwitch = makeSwitch(weatherDetail, "天气现象", extras.speakWeatherText)
        speakTemperatureSwitch = makeSwitch(weatherDetail, "气温", extras.speakTemperature)
        speakApparentSwitch = makeSwitch(weatherDetail, "体感温度", extras.speakApparent)
        speakPrecipitationSwitch = makeSwitch(weatherDetail, "降水量", extras.speakPrecipitation)

        autoLocateSwitch = Switch(this).also { styleSwitch(it) }
        autoLocateSwitch?.text = "自动定位"
        autoLocateSwitch?.isChecked = extras.autoLocate
        autoLocateSwitch?.setOnCheckedChangeListener { _, _ -> onSettingChanged() }
        weatherDetail.addView(autoLocateSwitch)

        cityInput = EditText(this).also { styleEdit(it) }
        cityInput?.hint = "城市名（可留空）"
        cityInput?.setText(extras.placeName)
        cityInput?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (suppressAutoSave) return
                mainHandler.removeCallbacks(citySaveRunnable)
                mainHandler.postDelayed(citySaveRunnable, 600)
            }
        })
        weatherDetail.addView(cityInput)
        addDetailToggle(root, weatherDetail)

        // 天气总开关与子项联动：关闭后子项与定位置灰
        weatherSwitch?.setOnCheckedChangeListener { _, checked ->
            setWeatherDetailEnabled(checked)
            if (checked) requestLocationPermissionIfNeeded()
            onSettingChanged()
        }
        setWeatherDetailEnabled(extras.weatherEnabled)

        solarTermSwitch = makeSwitch(root, "播报二十四节气", extras.solarTermEnabled)

        // ---------- 下班提醒 ----------
        addLabel(offRoot, "上下班提醒", 28f)
        addLabel(offRoot, "独立于定时报时，时段之间的空档自动算休息。", 13f)

        offWorkEnabledSwitch = makeSwitch(offRoot, "启用上下班提醒", OffWorkSettingsStorage.load(this).enabled)
        offWorkEnabledSwitch?.setOnCheckedChangeListener { _, checked ->
            offWorkDetailContainer?.visibility = if (checked) View.VISIBLE else View.GONE
            onSettingChanged()
        }

        // 所有子设置放进一个容器，随总开关整体隐藏/展开
        val offWorkDetail = LinearLayout(this)
        offWorkDetail.orientation = LinearLayout.VERTICAL
        offWorkDetail.visibility = if (offWorkEnabledSwitch?.isChecked == true) View.VISIBLE else View.GONE
        offWorkDetailContainer = offWorkDetail
        offRoot.addView(offWorkDetail)

        // 时段列表的容器，增删时段后整体重建
        offWorkRangeContainer = LinearLayout(this)
        offWorkRangeContainer?.orientation = LinearLayout.VERTICAL
        offWorkDetail.addView(offWorkRangeContainer)

        addButton(offWorkDetail, "＋ 添加时段") { addOffWorkRange() }

        addLabel(offWorkDetail, "生效星期", 15f)
        val offWorkDayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        // 7 个复选框排成一行会被挤出屏幕（周六、周日看不到），
        // 改为每行 4 个自动换行，与报时页星期选择保持一致。
        var offWorkDayIndex = 0
        while (offWorkDayIndex < offWorkDayNames.size) {
            val dayRow = LinearLayout(this)
            dayRow.orientation = LinearLayout.HORIZONTAL
            var column = 0
            while (column < 4 && offWorkDayIndex < offWorkDayNames.size) {
                val day = offWorkDayIndex + 1
                val cb = CheckBox(this).also { styleCheck(it) }
                cb.text = offWorkDayNames[offWorkDayIndex]
                cb.isChecked = OffWorkSettingsStorage.load(this).weekdays.contains(day)
                cb.setOnCheckedChangeListener { view, checked ->
                    val cur = OffWorkSettingsStorage.load(this@MainActivity)
                    val newSet = if (checked) cur.weekdays + day else cur.weekdays - day
                    if (newSet.isEmpty()) {
                        (view as CheckBox).isChecked = true
                        statusView?.text = "至少要选一天，否则提醒不会触发"
                        return@setOnCheckedChangeListener
                    }
                    OffWorkSettingsStorage.save(this@MainActivity, cur.copy(weekdays = newSet))
                    onSettingChanged()
                }
                offWorkDayChecks.add(cb)
                dayRow.addView(cb, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                offWorkDayIndex++
                column++
            }
            offWorkDetail.addView(dayRow)
        }

        // ---- 设备与振动（默认折叠） ----
        val offDeviceDetail = LinearLayout(this)
        offDeviceDetail.orientation = LinearLayout.VERTICAL
        addDetailToggle(offWorkDetail, offDeviceDetail, "设备与振动", section = true)
        // ---- 播报输出设备 ----
        addLabel(offDeviceDetail, "输出设备", 15f)
        val deviceStatus = TextView(this)
        deviceStatus.textSize = 12f
        deviceStatus.setPadding(0, dp(2), 0, dp(6))
        deviceStatus.text = currentOutputDescription()
        offWorkDeviceStatusRef = deviceStatus
        offDeviceDetail.addView(deviceStatus)

        offWorkDevicePolicySpinner = Spinner(this).also { styleSpinner(it) }
        val policyLabels = DevicePolicy.values().map { it.label() }
        val policyValues = DevicePolicy.values()
        offWorkDevicePolicySpinner?.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, policyLabels
        )
        offWorkDevicePolicySpinner?.setSelection(
            policyValues.indexOf(OffWorkSettingsStorage.load(this).devicePolicy).coerceAtLeast(0)
        )
        offWorkDevicePolicySpinner?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val cur = OffWorkSettingsStorage.load(this@MainActivity)
                OffWorkSettingsStorage.save(this@MainActivity, cur.copy(devicePolicy = policyValues[position]))
                deviceStatus.text = currentOutputDescription()
                onSettingChanged()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        offDeviceDetail.addView(offWorkDevicePolicySpinner)

        // 注意：振动开关必须加到上下班页容器，之前误加到 root（报时页），
        // 导致在「上下班提醒」页看不到振动开关。
        offWorkVibrateSwitch = makeSwitch(
            offDeviceDetail, "播报时振动", OffWorkSettingsStorage.load(this).vibrate
        )
        val vibrateLabels = listOf("短振", "长振", "两次短振")
        val vibrateValues = VibrateMode.values()

        // 上下班振动模式
        addLabel(offDeviceDetail, "振动模式", 15f)
        offWorkVibrateModeSpinner = Spinner(this).also { styleSpinner(it) }
        offWorkVibrateModeSpinner?.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, vibrateLabels
        )
        offWorkVibrateModeSpinner?.setSelection(
            vibrateValues.indexOf(OffWorkSettingsStorage.load(this).vibrateMode).coerceAtLeast(0)
        )
        offWorkVibrateModeSpinner?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val cur = OffWorkSettingsStorage.load(this@MainActivity)
                OffWorkSettingsStorage.save(this@MainActivity, cur.copy(vibrateMode = vibrateValues[position]))
                onSettingChanged()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        offDeviceDetail.addView(offWorkVibrateModeSpinner)

        // 休息振动模式
        addLabel(offDeviceDetail, "休息振动", 15f)
        offWorkBreakVibrateModeSpinner = Spinner(this).also { styleSpinner(it) }
        offWorkBreakVibrateModeSpinner?.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, vibrateLabels
        )
        offWorkBreakVibrateModeSpinner?.setSelection(
            vibrateValues.indexOf(OffWorkSettingsStorage.load(this).breakVibrateMode).coerceAtLeast(0)
        )
        offWorkBreakVibrateModeSpinner?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val cur = OffWorkSettingsStorage.load(this@MainActivity)
                OffWorkSettingsStorage.save(
                    this@MainActivity, cur.copy(breakVibrateMode = vibrateValues[position])
                )
                onSettingChanged()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        offDeviceDetail.addView(offWorkBreakVibrateModeSpinner)

        // ---- 铃声与试听（默认折叠） ----
        val offChimeDetail = LinearLayout(this)
        offChimeDetail.orientation = LinearLayout.VERTICAL
        addDetailToggle(offWorkDetail, offChimeDetail, "铃声与试听", section = true)
        // ---- 提醒铃声 ----
        // 与报时页共用同一套铃声组件，两处只是绑定的配置不同
        val offWorkChime = buildChimeSection(
            parent = offChimeDetail,
            load = {
                val cur = OffWorkSettingsStorage.load(this)
                ChimeSectionState(cur.chimeEnabled, cur.chimeSource, cur.chimeUri, cur.chimeLabel)
            },
            save = { state ->
                val cur = OffWorkSettingsStorage.load(this)
                OffWorkSettingsStorage.save(
                    this,
                    cur.copy(
                        chimeEnabled = state.enabled,
                        chimeSource = state.source,
                        chimeUri = state.uri,
                        chimeLabel = state.label
                    )
                )
                onSettingChanged()
            },
            title = "提醒铃声",
            switchText = "播报前播放提示音",
            pickerTitle = "选择上下班提醒铃声",
            requestCode = REQUEST_PICK_OFFWORK_CHIME
        )
        offWorkChimeStatus = offWorkChime.statusView

        // 试听：合并为一个按钮 + 类型选择，避免四个按钮占满一屏
        val previewKinds = listOf(
            ReminderKind.ON_START to "上班到点",
            ReminderKind.ON_END to "下班到点",
            ReminderKind.BREAK_START to "休息开始",
            ReminderKind.BREAK_END to "休息结束"
        )
        val previewSpinner = Spinner(this).also { styleSpinner(it) }
        previewSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            previewKinds.map { it.second }
        )
        offWorkPreviewSpinner = previewSpinner
        offChimeDetail.addView(previewSpinner)
        addButton(offChimeDetail, "试听所选提醒") {
            val index = previewSpinner.selectedItemPosition
            val kind = previewKinds.getOrNull(index)?.first ?: ReminderKind.ON_END
            previewReminder(kind)
        }

        // 首次渲染时段列表
        rebuildOffWorkRanges()

        // ---------- 音频（默认折叠，首屏只留一行） ----------
        val audioDetail = LinearLayout(this)
        audioDetail.orientation = LinearLayout.VERTICAL
        addDetailToggle(root, audioDetail, "音频", section = true)
        // ---------- 音频 ----------

        duckSwitch = Switch(this).also { styleSwitch(it) }
        duckSwitch?.text = "压低其他应用音量"
        duckSwitch?.isChecked = extras.duckOthers
        duckSwitch?.setOnCheckedChangeListener { _, _ -> onSettingChanged() }
        audioDetail.addView(duckSwitch)

        // ---- 播报输出设备（与上下班提醒同一套策略） ----
        addLabel(audioDetail, "输出设备", 15f)
        val clockDeviceStatus = TextView(this)
        clockDeviceStatus.textSize = 12f
        clockDeviceStatus.setPadding(0, dp(2), 0, dp(4))
        audioDetail.addView(clockDeviceStatus)
        clockDeviceStatusRef = clockDeviceStatus

        clockDevicePolicySpinner = Spinner(this).also { styleSpinner(it) }
        val clockPolicyValues = DevicePolicy.values()
        clockDevicePolicySpinner?.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, clockPolicyValues.map { it.label() }
        )
        clockDevicePolicySpinner?.setSelection(
            clockPolicyValues.indexOf(extras.devicePolicy).coerceAtLeast(0)
        )
        clockDevicePolicySpinner?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val cur = Settings.extras(this@MainActivity)
                Settings.saveExtras(this@MainActivity, cur.copy(devicePolicy = clockPolicyValues[position]))
                refreshClockDeviceStatus()
                notifyServiceReload()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        audioDetail.addView(clockDevicePolicySpinner)

        refreshClockDeviceStatus()

        // 铃声：与上下班提醒共用同一套组件
        // 报时侧用 chimeSource 是否为 SILENT 表示「不播提示音」
        val clockChime = buildChimeSection(
            parent = audioDetail,
            load = {
                val cur = Settings.extras(this)
                ChimeSectionState(
                    enabled = cur.chimeSource != ChimeSource.SILENT,
                    source = cur.chimeSource,
                    uri = cur.chimeUri,
                    label = cur.chimeLabel
                )
            },
            save = { state ->
                val cur = Settings.extras(this)
                // 打开开关时若来源仍是 SILENT，回退成内置提示音，
                // 否则会出现「开关打开了却依然静音」的死锁状态。
                val source = Extras.resolveChimeSource(state.enabled, state.source)
                Settings.saveExtras(
                    this,
                    cur.copy(chimeSource = source, chimeUri = state.uri, chimeLabel = state.label)
                )
                refreshWaveform()
                notifyServiceReload()
            },
            title = "提示音",
            switchText = "播报前播放提示音",
            pickerTitle = "选择播报提示音",
            requestCode = REQUEST_PICK_CHIME
        )

        // 提示音波形：点击/拖动选择播放时长
        addLabel(audioDetail, "提示音长度（点按/拖动波形）", 15f)
        chimeLengthHint = TextView(this)
        chimeLengthHint?.textSize = 13f
        chimeLengthHint?.setPadding(0, dp(4), 0, dp(4))
        audioDetail.addView(chimeLengthHint)

        waveformView = WaveformView(this)
        waveformView?.interactive = true
        waveformView?.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(96)
        )
        waveformView?.onCutChanged = { selectedMs, totalMs ->
            onChimeLengthPicked(selectedMs, totalMs)
        }
        audioDetail.addView(waveformView)
        refreshWaveform()

        addButton(audioDetail, "试听提示音") { playChimePreview() }


        // ---------- 预览与试听（默认折叠） ----------
        val previewDetail = LinearLayout(this)
        previewDetail.orientation = LinearLayout.VERTICAL
        addDetailToggle(root, previewDetail, "预览与试听", section = true)
        suppressAutoSave = false

        previewView = TextView(this)
        previewView?.let { styleCardText(it) }
        previewView?.text = "正在获取天气与节气…"
        previewDetail.addView(previewView)

        addButton(previewDetail, "刷新预览") { refreshPreview() }
        addButton(previewDetail, "试听完整播报") { preview(buildPreviewText(), "试听") }
        addButton(previewDetail, "试听当前时间") { preview(BroadcastText.shortTime(ZonedDateTime.now()), "试听") }
        addButton(previewDetail, "今日报时记录") {
            try {
                startActivity(Intent(this, HistoryActivity::class.java))
            } catch (error: Throwable) {
                statusView?.text = "打开记录失败：${error.message}"
            }
        }

        addLabel(previewDetail, "锁屏播报由系统闹钟唤醒。", 14f)
        addButton(previewDetail, "锁屏报时权限") { openAlarmPermission() }
        addButton(previewDetail, "后台电池用量") {
            try {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (error: Throwable) {
                statusView?.text = "打开设置失败：${error.message}"
            }
        }

        // ---------- 排程 ----------
        addLabel(root, "排程", 20f)
        suppressAutoSave = true

        modeSpinner = Spinner(this).also { styleSpinner(it) }
        modeSpinner?.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, Schedule.modes)
        modeSpinner?.setSelection(saved.mode.coerceIn(0, Schedule.modes.size - 1))
        root.addView(modeSpinner)

        intervalSpinner = Spinner(this).also { styleSpinner(it) }
        intervalSpinner?.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            intervals.map { n -> "每 $n 分钟" }
        )
        intervalSpinner?.setSelection(intervals.indexOf(saved.interval).coerceAtLeast(0))
        root.addView(intervalSpinner)

        modeSpinner?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                intervalSpinner?.visibility = if (position == 0) View.VISIBLE else View.GONE
                if (!suppressAutoSave) onSettingChanged()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        intervalSpinner?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!suppressAutoSave) onSettingChanged()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        addLabel(root, "每周哪些天", 15f)
        val dayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        var index = 0
        while (index < dayNames.size) {
            val row = LinearLayout(this)
            var column = 0
            while (column < 4 && index < dayNames.size) {
                val day = index + 1
                val check = CheckBox(this).also { styleCheck(it) }
                check.text = dayNames[index]
                check.isChecked = day in saved.days
                check.setOnCheckedChangeListener { _, _ -> onSettingChanged() }
                dayChecks.add(check)
                row.addView(check, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                index++
                column++
            }
            root.addView(row)
        }

        addLabel(root, "每天的报时时段", 15f)
        addLabel(root, "含开始、不含结束；起止相同为全天，结束早于开始为跨午夜。", 13f)
        slots.addAll(saved.slots)
        slotContainer = LinearLayout(this)
        slotContainer?.orientation = LinearLayout.VERTICAL
        root.addView(slotContainer)
        renderSlots()

        addButton(root, "＋ 添加时段") {
            slots.add(TimeSlot(8 * 60, 22 * 60))
            renderSlots()
            onSettingChanged()
        }
        suppressAutoSave = false

        // ---------- 开关 ----------
        toggleButton = Button(this)
        toggleButton?.let { stylePrimaryButton(it) }
        toggleButton?.setOnClickListener {
            try {
                if (Settings.enabled(this)) {
                    disableBroadcast()
                } else {
                    if (readSchedule() == null) {
                        statusView?.text = "请至少选择一天，并添加一个时段"
                        return@setOnClickListener
                    }
                    enableBroadcast()
                }
            } catch (error: Throwable) {
                statusView?.text = "操作失败：${error.message}"
            }
        }
        root.addView(toggleButton)

        statusView = TextView(this)
        statusView?.let { styleCardText(it) }
        root.addView(statusView)

        // ---------- 应用图标 ----------
        buildIconSection(root)

        // 内容构建完成后选中第一个标签
        selectClock()

        // Android 15（targetSdk 35）默认强制 edge-to-edge，
        // 必须自己把状态栏与导航栏的高度让出来，否则顶栏会被状态栏压住。
        outer.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }
        setContentView(outer)

        updateToggleButton()
        showStatus(if (Settings.enabled(this)) "报时已开启" else "当前未开启")

        try {
            tts = TextToSpeech(this, this)
            tts?.setOnUtteranceProgressListener(createUtteranceListener())
        } catch (error: Throwable) {
            speechReady = false
            statusView?.text = "语音初始化失败：${error.message}（界面仍可正常使用）"
        }

        requestNeededPermissions()
        refreshPreview()
    }

    /** 根据当前提示音设置刷新波形图，并同步截断标记。 */
    private fun refreshWaveform() {
        val view = waveformView ?: return
        try {
            val extras = Settings.extras(this)
            when (extras.chimeSource) {
                ChimeSource.SILENT -> view.reset()
                ChimeSource.DEFAULT -> view.loadResource(R.raw.time_chime)
                ChimeSource.SYSTEM -> {
                    if (extras.chimeUri.isBlank()) view.reset()
                    else view.load(android.net.Uri.parse(extras.chimeUri))
                }
            }
            applyCutRatio(extras, view)
        } catch (_: Throwable) {
            view.reset()
        }
    }

    /**
     * 把已保存的时长还原到波形上。
     * 波形加载是异步的，时长要到解码完成后才有，因此延迟重试。
     */
    private fun applyCutRatio(extras: Extras, view: WaveformView, attempt: Int = 0) {
        val duration = view.audioDurationMs
        if (duration <= 0L) {
            if (attempt < 20) {
                mainHandler.postDelayed({ applyCutRatio(extras, view, attempt + 1) }, 100)
            } else {
                view.setCutRatio(1f)
                updateChimeLengthHint(0L, 0L)
            }
            return
        }
        val maxSeconds = extras.chimeMaxSeconds
        if (maxSeconds <= 0) {
            view.setSelectedPlayMs(duration)
        } else {
            view.setSelectedPlayMs(maxSeconds * 1000L)
        }
        updateChimeLengthHint(view.selectedPlayMs(), duration)
    }

    /** 用户在波形上选定时长后调用。 */
    private fun onChimeLengthPicked(selectedMs: Long, totalMs: Long) {
        if (suppressAutoSave) return
        try {
            val current = Settings.extras(this)
            // 选中整段时记为 0（完整播放），避免总时长略有差异导致行为不一致
            val seconds = if (selectedMs >= totalMs) 0 else (selectedMs / 1000L).toInt().coerceAtLeast(1)
            Settings.saveExtras(this, current.copy(chimeMaxSeconds = seconds))
            updateChimeLengthHint(selectedMs, totalMs)
            notifyServiceReload()
        } catch (error: Throwable) {
            statusView?.text = "保存播放长度失败：${error.message}"
        }
    }

    /** 更新「播放至 x.x 秒 / 共 y.y 秒」提示。 */
    private fun updateChimeLengthHint(selectedMs: Long, totalMs: Long) {
        val hint = chimeLengthHint ?: return
        hint.text = if (totalMs <= 0L) {
            "波形加载中…"
        } else if (selectedMs >= totalMs) {
            String.format(Locale.US, "完整播放（共 %.1f 秒）", totalMs / 1000f)
        } else {
            String.format(
                Locale.US,
                "播放至 %.1f 秒 / 共 %.1f 秒",
                selectedMs / 1000f,
                totalMs / 1000f
            )
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        // 上下班提醒的铃声走单独分支，与定时报时的设置互不影响
        if (requestCode == REQUEST_PICK_OFFWORK_CHIME) {
            if (resultCode != RESULT_OK) return
            handleOffWorkChimePicked(data)
            return
        }

        if (requestCode != REQUEST_PICK_CHIME || resultCode != RESULT_OK) return
        try {
            val uri: Uri? = data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            // 部分 ROM 在选择「默认」时返回 Uri.EMPTY 而不是 null，
            // 若直接保存会得到空 URI，播放时静默回退成内置提示音。
            if (uri == null || uri == Uri.EMPTY || uri.toString().isBlank()) {
                statusView?.text = "未选择有效提示音，保持原设置"
                return
            }
            val label = try {
                RingtoneManager.getRingtone(this, uri)?.getTitle(this) ?: "系统铃声"
            } catch (_: Throwable) {
                "系统铃声"
            }
            val current = Settings.extras(this)
            Settings.saveExtras(
                this,
                current.copy(chimeSource = ChimeSource.SYSTEM, chimeUri = uri.toString(), chimeLabel = label)
            )
            refreshWaveform()
            notifyServiceReload()
            statusView?.text = "提示音已设为：$label"
            // 读取系统铃声需要音频权限，缺失会导致播放回退成内置音
            ensureAudioReadPermission()
        } catch (error: Throwable) {
            statusView?.text = "保存提示音失败：${error.message}"
        }
    }

    /** 处理上下班提醒的铃声选择结果。 */
    private fun handleOffWorkChimePicked(data: Intent?) {
        try {
            val uri: Uri? = data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            val cur = OffWorkSettingsStorage.load(this)
            if (uri == null || uri == Uri.EMPTY || uri.toString().isBlank()) {
                // 用户选了「静音」或无效项：回到内置提示音
                OffWorkSettingsStorage.save(
                    this, cur.copy(chimeSource = ChimeSource.DEFAULT, chimeUri = "", chimeLabel = "")
                )
                statusView?.text = "上下班提醒铃声已设为：内置提示音"
            } else {
                val label = try {
                    RingtoneManager.getRingtone(this, uri)?.getTitle(this) ?: "系统铃声"
                } catch (_: Throwable) {
                    "系统铃声"
                }
                OffWorkSettingsStorage.save(
                    this, cur.copy(chimeSource = ChimeSource.SYSTEM, chimeUri = uri.toString(), chimeLabel = label)
                )
                statusView?.text = "上下班提醒铃声已设为：$label"
            }
            // 只刷新铃声文字，避免重建整份时段列表（会打断正在编辑的输入框）
            offWorkChimeStatus?.text = "当前：" + OffWorkSettingsStorage.load(this).chimeDescription()
            // 铃声变了要重排闹钟，让下次提醒用新铃声
            onSettingChanged()
            // 读取系统铃声需要音频权限，缺失会导致播放回退成内置音
            ensureAudioReadPermission()
        } catch (error: Throwable) {
            statusView?.text = "保存上下班提醒铃声失败：${error.message}"
        }
    }

    /** 只试听提示音。 */
    private fun playChimePreview() {
        try {
            val extras = Settings.extras(this)
            if (extras.chimeSource == ChimeSource.SILENT) {
                statusView?.text = "当前为「不播提示音」，不会发出声音"
                return
            }
            if (extras.chimeSource == ChimeSource.SYSTEM && extras.chimeUri.isBlank()) {
                statusView?.text = "已选「系统铃声」但没有有效铃声，请重新点击上方提示音按钮选择"
                return
            }
            focus().request(extras.duckOthers)
            statusView?.text = "正在试听提示音…"
            // 波形跟随播放进度动画
            chime().setProgressCallback { progress ->
                mainHandler.post { waveformView?.setProgress(progress) }
            }
            chime().play(extras) {
                mainHandler.post {
                    chime().setProgressCallback(null)
                    waveformView?.setProgress(0f)
                    focusHelper?.release()
                    val problem = chime().lastProblem
                    statusView?.text = if (problem.isNullOrBlank()) {
                        "提示音试听完成"
                    } else {
                        "已用内置提示音试听：$problem"
                    }
                }
            }
        } catch (error: Throwable) {
            statusView?.text = "试听提示音失败：${error.message}"
        }
    }

    /** 任意设置项变动：自动保存 + 通知服务重新排程。 */
    private fun onSettingChanged() {
        if (suppressAutoSave) return
        persistAll()
        notifyServiceReload()
        showStatus(if (Settings.enabled(this)) "设置已自动保存" else "设置已自动保存")
    }

    /**
     * 把界面上的全部设置写入本地。
     *
     * 每天/星期/时刻/提前分钟等下班提醒项在各自的控件回调里已经落盘，
     * 这里只同步「总开关」「只耳机」「振动」三个开关，避免用旧值覆盖新选择。
     */
    private fun persistAll() {
        try {
            readScheduleForSave()?.let { Settings.save(this, it) }
            val current = Settings.extras(this)
            Settings.saveExtras(
                this,
                current.copy(
                    timeEnabled = timeSwitch?.isChecked ?: current.timeEnabled,
                    speakClock = speakClockSwitch?.isChecked ?: current.speakClock,
                    speakDate = speakDateSwitch?.isChecked ?: current.speakDate,
                    speakWeekday = speakWeekdaySwitch?.isChecked ?: current.speakWeekday,
                    speakPeriod = speakPeriodSwitch?.isChecked ?: current.speakPeriod,
                    weatherEnabled = weatherSwitch?.isChecked ?: current.weatherEnabled,
                    speakWeatherText = speakWeatherTextSwitch?.isChecked ?: current.speakWeatherText,
                    speakTemperature = speakTemperatureSwitch?.isChecked ?: current.speakTemperature,
                    speakApparent = speakApparentSwitch?.isChecked ?: current.speakApparent,
                    speakPrecipitation = speakPrecipitationSwitch?.isChecked ?: current.speakPrecipitation,
                    solarTermEnabled = solarTermSwitch?.isChecked ?: current.solarTermEnabled,
                    autoLocate = autoLocateSwitch?.isChecked ?: current.autoLocate,
                    duckOthers = duckSwitch?.isChecked ?: current.duckOthers,
                    placeName = cityInput?.text?.toString()?.trim() ?: current.placeName
                )
            )
            // 时段、星期、振动模式在各自控件回调里已落盘，
            // 这里只同步总开关与两个布尔开关，避免用旧值覆盖新选择
            val off = OffWorkSettingsStorage.load(this)
            val updated = off.copy(
                enabled = offWorkEnabledSwitch?.isChecked ?: off.enabled,
                vibrate = offWorkVibrateSwitch?.isChecked ?: off.vibrate
            )
            if (updated != off) OffWorkSettingsStorage.save(this, updated)
            // 交回调度器统一处理：它会比对已登记的闹钟，
            // 内容没变就不再「清空重登」，避免用户在提醒临近时进出设置页把闹钟清掉。
            OffWorkScheduler.schedule(this)
        } catch (error: Throwable) {
            statusView?.text = "自动保存失败：${error.message}"
        }
    }

    /** 已开启时让服务重新计算下一次计划。 */
    private fun notifyServiceReload() {
        try {
            if (Settings.enabled(this)) {
                startService(Intent(this, ClockService::class.java).setAction(ClockService.RELOAD))
            }
        } catch (_: Throwable) {
            // 后台限制可能失败，不影响已保存的设置
        }
        updateToggleButton()
    }

    private fun createUtteranceListener(): UtteranceProgressListener =
        object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) = Unit

            override fun onDone(utteranceId: String) {
                if (TimeSpeech.isAuxiliary(utteranceId)) return
                previewTracker.finish(utteranceId)?.let { record ->
                    try {
                        SpeechHistory(this@MainActivity).use { it.add(record) }
                    } catch (_: Throwable) {
                        // 忽略
                    }
                    focusHelper?.release()
                    mainHandler.post { statusView?.text = "试听播放完成，已保存报时记录" }
                }
            }

            override fun onError(utteranceId: String) {
                if (TimeSpeech.isAuxiliary(utteranceId)) return
                previewTracker.fail(TimeSpeech.speechId(utteranceId))
                focusHelper?.release()
                mainHandler.post { statusView?.text = "试听失败，请检查系统语音设置" }
            }

            override fun onStop(utteranceId: String, interrupted: Boolean) {
                if (TimeSpeech.isAuxiliary(utteranceId)) return
                previewTracker.fail(TimeSpeech.speechId(utteranceId))
                focusHelper?.release()
            }
        }


    // ---------- 现代化 UI 设计令牌 ----------
    // 与应用图标同一套视觉语言：深墨 + 蓝色强调、圆角卡片、大留白。
    // 颜色按系统明暗模式切换，不依赖主题属性猜测。

    private fun isNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun bgColor(): Int = if (isNight()) 0xFF0F1115.toInt() else 0xFFF5F6F8.toInt()
    private fun cardColor(): Int = if (isNight()) 0xFF1A1E24.toInt() else 0xFFFFFFFF.toInt()
    private fun primaryTextColor(): Int = if (isNight()) 0xFFF2F4F7.toInt() else 0xFF101418.toInt()
    private fun secondaryTextColor(): Int = if (isNight()) 0xFF9AA3AF.toInt() else 0xFF667085.toInt()
    private fun accentColor(): Int = 0xFF3B82F6.toInt()

    /** 圆角背景（卡片/按钮/输入框共用）。 */
    private fun roundedBg(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeColor != null) setStroke(maxOf(1, dp(1)), strokeColor)
        }

    private fun styleSwitch(view: Switch) {
        view.textSize = 15f
        view.setTextColor(primaryTextColor())
        view.minHeight = dp(48)
        view.setPadding(0, dp(4), 0, dp(4))
        val states = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_checked)
        )
        view.thumbTintList = ColorStateList(
            states,
            intArrayOf(0xFFFFFFFF.toInt(), if (isNight()) 0xFF9AA3AF.toInt() else 0xFFFFFFFF.toInt())
        )
        view.trackTintList = ColorStateList(
            states,
            intArrayOf(
                accentColor(),
                if (isNight()) 0xFF3A4149.toInt() else 0xFFD0D5DD.toInt()
            )
        )
    }

    private fun styleCheck(view: CheckBox) {
        view.textSize = 15f
        view.setTextColor(primaryTextColor())
        view.buttonTintList = ColorStateList.valueOf(accentColor())
        view.minHeight = dp(44)
    }

    private fun styleEdit(view: EditText) {
        view.textSize = 15f
        view.setTextColor(primaryTextColor())
        view.setHintTextColor(secondaryTextColor())
        view.background = roundedBg(cardColor(), 12, themeDividerColor())
        view.setPadding(dp(14), dp(12), dp(14), dp(12))
        view.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(6), 0, dp(6)) }
    }

    private fun styleSpinner(view: Spinner) {
        view.background = roundedBg(cardColor(), 12, themeDividerColor())
        view.setPadding(dp(8), dp(6), dp(8), dp(6))
        view.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(6), 0, dp(6)) }
    }

    /** 次级按钮：卡片底 + 细边框 + 圆角，不抢主操作的视觉权重。 */
    private fun styleButton(view: Button) {
        view.isAllCaps = false
        view.textSize = 15f
        view.setTextColor(primaryTextColor())
        view.background = roundedBg(cardColor(), 14, themeDividerColor())
        view.minHeight = dp(48)
        view.setPadding(dp(16), dp(10), dp(16), dp(10))
        view.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(6), 0, dp(6)) }
    }

    /** 主按钮：蓝色填充、白字、圆角。 */
    private fun stylePrimaryButton(view: Button) {
        styleButton(view)
        view.background = roundedBg(accentColor(), 14)
        view.setTextColor(0xFFFFFFFF.toInt())
        view.setTypeface(null, Typeface.BOLD)
        view.textSize = 16f
    }

    /** 说明/状态文字卡片。 */
    private fun styleCardText(view: TextView) {
        view.textSize = 14f
        view.setTextColor(secondaryTextColor())
        view.background = roundedBg(cardColor(), 14, themeDividerColor())
        view.setPadding(dp(14), dp(12), dp(14), dp(12))
        view.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(6), 0, dp(6)) }
    }

    private fun addLabel(parent: LinearLayout, text: String, size: Float) {
        val view = TextView(this)
        view.text = text
        view.textSize = size
        when {
            // 页面大标题
            size >= 24f -> {
                view.setTextColor(primaryTextColor())
                view.setTypeface(null, Typeface.BOLD)
                view.setPadding(0, dp(14), 0, dp(2))
            }
            // 区块标题
            size >= 19f -> {
                view.setTextColor(primaryTextColor())
                view.setTypeface(null, Typeface.BOLD)
                view.setPadding(0, dp(26), 0, dp(6))
            }
            // 小节标题
            size >= 15f -> {
                view.setTextColor(primaryTextColor())
                view.setTypeface(null, Typeface.BOLD)
                view.setPadding(0, dp(16), 0, dp(2))
            }
            // 说明文字
            else -> {
                view.setTextColor(secondaryTextColor())
                view.setPadding(0, dp(4), 0, dp(6))
            }
        }
        parent.addView(view)
    }

    private fun addButton(parent: LinearLayout, text: String, action: () -> Unit): Button {
        val button = Button(this)
        styleButton(button)
        button.text = text
        button.setOnClickListener {
            try {
                action()
            } catch (error: Throwable) {
                statusView?.text = "操作失败：${error.message ?: error.javaClass.simpleName}"
            }
        }
        parent.addView(button)
        return button
    }

    /** 时间总开关联动：关闭时把子项置灰。 */
    private fun setTimeDetailEnabled(enabled: Boolean) {        for (view in listOf(
            speakClockSwitch, speakDateSwitch, speakWeekdaySwitch, speakPeriodSwitch
        )) {
            view?.isEnabled = enabled
            view?.alpha = if (enabled) 1f else 0.45f
        }
    }

    /** 天气总开关联动：关闭时把子项与定位置灰。 */
    private fun setWeatherDetailEnabled(enabled: Boolean) {
        for (view in listOf(
            speakWeatherTextSwitch, speakTemperatureSwitch,
            speakApparentSwitch, speakPrecipitationSwitch,
            autoLocateSwitch, cityInput
        )) {
            view?.isEnabled = enabled
            view?.alpha = if (enabled) 1f else 0.45f
        }
    }

    /** 一个标签的视图组：文字 + 下划线指示器。 */
    private class TabView(val root: LinearLayout, val label: TextView, val indicator: View)

    /** 构建单个顶部标签。 */
    private fun buildTab(text: String): TabView {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.isClickable = true
        root.isFocusable = true
        root.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        // 分段控件：选中态为填充药丸，见 setTabSelected
        root.setPadding(dp(4), dp(9), dp(4), dp(9))

        val label = TextView(this)
        label.text = text
        label.textSize = 16f
        label.gravity = android.view.Gravity.CENTER
        root.addView(label)

        val indicator = View(this)
        indicator.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0
        )
        indicator.visibility = View.GONE
        root.addView(indicator)

        return TabView(root, label, indicator)
    }

    /** 切换标签选中态：选中为深墨/蓝色填充药丸 + 白字，未选中为次要文字。 */
    private fun setTabSelected(tab: TabView, selected: Boolean) {
        tab.root.background = if (selected) {
            roundedBg(if (isNight()) accentColor() else primaryTextColor(), 999)
        } else {
            null
        }
        tab.label.setTextColor(if (selected) 0xFFFFFFFF.toInt() else secondaryTextColor())
        tab.label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        tab.label.textSize = 15f
    }

    /** 选中标签的颜色：跟随主题的强调色，深浅色模式下都清晰。 */
    private fun activeTabColor(): Int = resolveThemeColor(
        android.R.attr.colorAccent, 0xFF0078D7.toInt()
    )

    /** 未选中标签的颜色：次要文字色。 */
    private fun inactiveTabColor(): Int = resolveThemeColor(
        android.R.attr.textColorSecondary, 0xFF666666.toInt()
    )

    /** 解析主题属性颜色。 */
    private fun resolveThemeColor(attr: Int, fallback: Int): Int = try {
        val typed = obtainStyledAttributes(intArrayOf(attr))
        val value = typed.getColor(0, fallback)
        typed.recycle()
        value
    } catch (_: Throwable) {
        fallback
    }

    // ---------- 上下班提醒：时段列表 ----------

    /** 时间段有变化后重新渲染整个列表（表单逻辑简单，重建比局部更新更可靠）。 */
    private fun rebuildOffWorkRanges() {
        val container = offWorkRangeContainer ?: return
        container.removeAllViews()
        val settings = OffWorkSettingsStorage.load(this)
        if (settings.ranges.isEmpty()) {
            val hint = TextView(this)
            hint.text = "还没有时段，点下方「＋ 添加时段」"
            hint.textSize = 13f
            container.addView(hint)
            return
        }
        settings.ranges.forEachIndexed { index, range ->
            container.addView(buildRangeRow(index, range))
        }
    }

    /**
     * 单个时段的编辑卡片。
     *
     * 交互：上班/下班/休息三个总开关控制各自细则的显示，
     * 收起时只留一行标题，避免一屏塞满复选框。
     */
    private fun buildRangeRow(index: Int, range: TimeRange): View {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(8), dp(8), dp(8), dp(8))

        val titleRow = LinearLayout(this)
        titleRow.orientation = LinearLayout.HORIZONTAL
        titleRow.gravity = android.view.Gravity.CENTER_VERTICAL

        val enable = CheckBox(this).also { styleCheck(it) }
        enable.text = "第 ${index + 1} 段 ${range.label()}"
        enable.isChecked = range.enabled
        enable.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        enable.setOnCheckedChangeListener { _, checked ->
            updateRange(index) { it.copy(enabled = checked) }
        }
        titleRow.addView(enable)

        val delete = Button(this)
        delete.text = "删除"
        delete.setOnClickListener { deleteOffWorkRange(index) }
        titleRow.addView(delete)
        card.addView(titleRow)

        // ---- 上班 ----
        val workStartMaster = CheckBox(this).also { styleCheck(it) }
        workStartMaster.text = "上班提醒"
        workStartMaster.isChecked = range.remindWorkStart
        card.addView(workStartMaster)

        val startDetail = LinearLayout(this)
        startDetail.orientation = LinearLayout.VERTICAL
        startDetail.visibility = if (range.remindWorkStart) View.VISIBLE else View.GONE

        val startButton = Button(this)
        startButton.text = "上班时刻 ${String.format(Locale.US, "%02d:%02d", range.startHour, range.startMinute)}"
        startButton.setOnClickListener {
            TimePickerDialog(this, { _, h, m ->
                updateRange(index) { it.copy(startHour = h, startMinute = m) }
            }, range.startHour, range.startMinute, true).show()
        }
        val startAdvanceHolder = LinearLayout(this)
        startAdvanceHolder.orientation = LinearLayout.VERTICAL
        startAdvanceHolder.visibility = if (range.remindBeforeStart) View.VISIBLE else View.GONE
        startAdvanceHolder.addView(advanceInput(
            label = "提前",
            value = range.advanceStartMinutes
        ) { minutes -> updateRange(index, rebuild = false) { it.copy(advanceStartMinutes = minutes) } })
        startDetail.addView(reminderCheck("上班前提醒", range.remindBeforeStart) { checked ->
            startAdvanceHolder.visibility = if (checked) View.VISIBLE else View.GONE
            updateRange(index, rebuild = false) { it.copy(remindBeforeStart = checked) }
        })
        startDetail.addView(startAdvanceHolder)
        startDetail.addView(reminderCheck("上班到点提醒", range.remindOnStart) { checked ->
            updateRange(index) { it.copy(remindOnStart = checked) }
        })
        // 时刻按钮随「上班提醒」总开关一起收起/展开
        startDetail.addView(startButton, 0)
        card.addView(startDetail)

        workStartMaster.setOnCheckedChangeListener { _, checked ->
            updateRange(index) { it.copy(remindWorkStart = checked) }
        }

        // ---- 下班 ----
        val workEndMaster = CheckBox(this).also { styleCheck(it) }
        workEndMaster.text = "下班提醒"
        workEndMaster.isChecked = range.remindWorkEnd
        card.addView(workEndMaster)

        val endDetail = LinearLayout(this)
        endDetail.orientation = LinearLayout.VERTICAL
        endDetail.visibility = if (range.remindWorkEnd) View.VISIBLE else View.GONE

        val endButton = Button(this)
        endButton.text = "下班时刻 ${String.format(Locale.US, "%02d:%02d", range.endHour, range.endMinute)}"
        endButton.setOnClickListener {
            TimePickerDialog(this, { _, h, m ->
                updateRange(index) { it.copy(endHour = h, endMinute = m) }
            }, range.endHour, range.endMinute, true).show()
        }
        val endAdvanceHolder = LinearLayout(this)
        endAdvanceHolder.orientation = LinearLayout.VERTICAL
        endAdvanceHolder.visibility = if (range.remindBeforeEnd) View.VISIBLE else View.GONE
        endAdvanceHolder.addView(advanceInput(
            label = "提前",
            value = range.advanceEndMinutes
        ) { minutes -> updateRange(index, rebuild = false) { it.copy(advanceEndMinutes = minutes) } })
        endDetail.addView(reminderCheck("下班前提醒", range.remindBeforeEnd) { checked ->
            endAdvanceHolder.visibility = if (checked) View.VISIBLE else View.GONE
            updateRange(index, rebuild = false) { it.copy(remindBeforeEnd = checked) }
        })
        endDetail.addView(endAdvanceHolder)
        endDetail.addView(reminderCheck("下班到点提醒", range.remindOnEnd) { checked ->
            updateRange(index) { it.copy(remindOnEnd = checked) }
        })
        endDetail.addView(endButton, 0)
        card.addView(endDetail)

        workEndMaster.setOnCheckedChangeListener { _, checked ->
            updateRange(index) { it.copy(remindWorkEnd = checked) }
        }

        // ---- 休息 ----
        val breakMaster = CheckBox(this).also { styleCheck(it) }
        breakMaster.text = "休息提醒"
        // 休息没有单独的「总开关」字段，用「开始或结束任一开启」表示
        breakMaster.isChecked = range.remindBreakStart || range.remindBreakEnd
        card.addView(breakMaster)

        val breakDetail = LinearLayout(this)
        breakDetail.orientation = LinearLayout.VERTICAL
        breakDetail.visibility = if (breakMaster.isChecked) View.VISIBLE else View.GONE

        // 休息前提醒：输入框常驻构建，仅切换可见性。
        // 之前依赖「勾选后整行重建」才添加输入框，一旦重建没发生就看不到输入框，
        // 改为即时显隐，行为更确定。
        val breakAdvanceHolder = LinearLayout(this)
        breakAdvanceHolder.orientation = LinearLayout.VERTICAL
        breakAdvanceHolder.visibility = if (range.remindBeforeBreak) View.VISIBLE else View.GONE
        breakAdvanceHolder.addView(advanceInput(
            label = "提前",
            value = range.advanceBreakMinutes
        ) { minutes -> updateRange(index, rebuild = false) { it.copy(advanceBreakMinutes = minutes) } })

        val beforeBreakCheck = reminderCheck("休息前提醒", range.remindBeforeBreak) { checked ->
            // 先即时显示/隐藏输入框，再落盘，用户立刻能看到反馈
            breakAdvanceHolder.visibility = if (checked) View.VISIBLE else View.GONE
            updateRange(index, rebuild = false) { it.copy(remindBeforeBreak = checked) }
        }
        breakDetail.addView(beforeBreakCheck)
        breakDetail.addView(breakAdvanceHolder)
        breakDetail.addView(reminderCheck("休息开始提醒", range.remindBreakStart) { checked ->
            updateRange(index) { it.copy(remindBreakStart = checked) }
        })
        breakDetail.addView(reminderCheck("休息结束提醒", range.remindBreakEnd) { checked ->
            updateRange(index) { it.copy(remindBreakEnd = checked) }
        })

        // 自定义休息时间
        val customBreak = reminderCheck("自定义休息时间（默认用相邻时段间隙）", range.hasCustomBreak) { checked ->
            updateRange(index) {
                if (checked) it.copy(breakStartMinuteOfDay = 12 * 60, breakEndMinuteOfDay = 13 * 60 + 30)
                else it.copy(breakStartMinuteOfDay = -1, breakEndMinuteOfDay = -1)
            }
        }
        breakDetail.addView(customBreak)

        if (range.hasCustomBreak) {
            val breakRow = LinearLayout(this)
            breakRow.orientation = LinearLayout.HORIZONTAL

            val sLabel = Button(this)
            sLabel.text = "休息开始 " + minuteLabel(range.breakStartMinuteOfDay)
            sLabel.setOnClickListener {
                TimePickerDialog(this, { _, h, m ->
                    updateRange(index) { it.copy(breakStartMinuteOfDay = h * 60 + m) }
                }, range.breakStartMinuteOfDay / 60, range.breakStartMinuteOfDay % 60, true).show()
            }
            breakRow.addView(sLabel)

            val eLabel = Button(this)
            eLabel.text = "休息结束 " + minuteLabel(range.breakEndMinuteOfDay)
            eLabel.setOnClickListener {
                TimePickerDialog(this, { _, h, m ->
                    updateRange(index) { it.copy(breakEndMinuteOfDay = h * 60 + m) }
                }, range.breakEndMinuteOfDay / 60, range.breakEndMinuteOfDay % 60, true).show()
            }
            breakRow.addView(eLabel)
            breakDetail.addView(breakRow)
        }

        card.addView(breakDetail)

        breakMaster.setOnCheckedChangeListener { _, checked ->
            updateRange(index) { it.copy(remindBreakStart = checked, remindBreakEnd = checked) }
        }

        val divider = View(this)
        divider.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        divider.setBackgroundColor(themeDividerColor())
        card.addView(divider)

        return card
    }

    /** 通用铃声区块的状态快照（两处铃声设置共用的数据结构）。 */
    data class ChimeSectionState(
        val enabled: Boolean,
        val source: ChimeSource,
        val uri: String,
        val label: String
    )

    /** 通用铃声区块构建结果，供调用方后续刷新状态文字。 */
    class ChimeSectionView(
        val root: LinearLayout,
        val statusView: TextView,
        val switch: Switch
    )

    /**
     * 构建一套通用的「铃声」设置区块。
     *
     * 报时页与上下班提醒页此前各自实现了一份几乎相同的逻辑，
     * 现在统一到这里，两处只需要提供「怎么读」和「怎么写」。
     */
    private fun buildChimeSection(
        parent: LinearLayout,
        load: () -> ChimeSectionState,
        save: (ChimeSectionState) -> Unit,
        title: String,
        switchText: String,
        pickerTitle: String,
        requestCode: Int
    ): ChimeSectionView {
        addLabel(parent, title, 15f)

        val status = TextView(this)
        status.textSize = 12f
        status.setPadding(0, dp(2), 0, dp(4))
        parent.addView(status)

        val detail = LinearLayout(this)
        detail.orientation = LinearLayout.VERTICAL
        parent.addView(detail)

        fun describe(state: ChimeSectionState): String = when {
            !state.enabled -> "不播放提示音"
            state.source == ChimeSource.DEFAULT -> "内置提示音"
            state.source == ChimeSource.SYSTEM && state.uri.isBlank() -> "未选择铃声"
            state.source == ChimeSource.SYSTEM -> state.label.ifBlank { "系统铃声" }
            else -> "不播放提示音"
        }

        fun refresh() {
            val state = load()
            status.text = "当前：" + describe(state)
            detail.visibility = if (state.enabled) View.VISIBLE else View.GONE
        }

        val pick = Button(this)
        pick.text = "选择铃声"
        pick.setOnClickListener {
            try {
                val state = load()
                val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
                intent.putExtra(
                    RingtoneManager.EXTRA_RINGTONE_TYPE,
                    RingtoneManager.TYPE_NOTIFICATION or RingtoneManager.TYPE_ALARM
                )
                intent.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                intent.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
                intent.putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, pickerTitle)
                if (state.source == ChimeSource.SYSTEM && state.uri.isNotBlank()) {
                    intent.putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Uri.parse(state.uri))
                }
                startActivityForResult(intent, requestCode)
            } catch (error: Throwable) {
                statusView?.text = "无法打开铃声选择器：${error.message}"
            }
        }
        detail.addView(pick)

        // 注意：addButton 内部已经 parent.addView(button)，外层不能再包 addView
        addButton(detail, "试听铃声") {
            val state = load()
            val player = chimePlayer ?: ChimePlayer(applicationContext).also { chimePlayer = it }
            player.play(state.source, state.uri, 0) {
                mainHandler.post {
                    val problem = player.lastProblem
                    statusView?.text = if (problem.isNullOrBlank()) {
                        "铃声试听完成"
                    } else {
                        "已用内置提示音试听：$problem"
                    }
                }
            }
        }

        addButton(detail, "恢复内置提示音") {
            val state = load()
            save(state.copy(source = ChimeSource.DEFAULT, uri = "", label = ""))
            refresh()
        }

        val toggle = makeSwitch(parent, switchText, load().enabled)
        toggle.setOnCheckedChangeListener { _, checked ->
            val state = load()
            save(state.copy(enabled = checked))
            refresh()
        }

        refresh()
        return ChimeSectionView(detail, status, toggle)
    }

    /**
     * 提前分钟数输入框。
     *
     * 用防抖保存：输入过程中不写盘、不重排闹钟，停顿 500ms 后才提交，
     * 避免每敲一个字符就触发一次 schedule()。
     */
    private fun advanceInput(label: String, value: Int, onChange: (Int) -> Unit): View {
        var initializing = false
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL

        val title = TextView(this)
        title.text = "$label"
        row.addView(title)

        val input = EditText(this).also { styleEdit(it) }
        input.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        // 用程序设值会触发 afterTextChanged，先标记为「初始化中」，
        // 避免刚建好就回写一次、干扰用户输入。
        initializing = true
        input.setText(value.toString())
        initializing = false
        input.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(input)

        val unit = TextView(this)
        unit.text = " 分钟（0 表示不提醒）"
        unit.textSize = 12f
        row.addView(unit)

        // 只写存储、不重建界面，否则输入框会在用户打字时被销毁重建，焦点丢失。
        fun commit(raw: String?) {
            val parsed = raw?.trim()?.toIntOrNull() ?: 0
            onChange(parsed.coerceIn(0, MAX_ADVANCE_MINUTES))
        }

        var pending: Runnable? = null
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (initializing) return
                pending?.let { mainHandler.removeCallbacks(it) }
                val task = Runnable { commit(s?.toString()) }
                pending = task
                mainHandler.postDelayed(task, 600)
            }
        })
        // 失焦时立刻落盘，避免用户改完就去点别处导致没保存
        input.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                pending?.let { mainHandler.removeCallbacks(it) }
                commit(input.text?.toString())
            }
        }
        return row
    }

    /** 生成一个带回调的复选框。 */
    private fun reminderCheck(text: String, checked: Boolean, onChange: (Boolean) -> Unit): CheckBox {
        val box = CheckBox(this).also { styleCheck(it) }
        box.text = text
        box.isChecked = checked
        box.setOnCheckedChangeListener { _, value -> onChange(value) }
        return box
    }

    /** 主题分隔线颜色：深色模式下用白透明，浅色模式下用黑透明。 */
    private fun themeDividerColor(): Int = try {
        val typed = obtainStyledAttributes(intArrayOf(R.color.divider))
        val value = typed.getColor(0, 0x22000000)
        typed.recycle()
        value
    } catch (_: Throwable) {
        0x22000000
    }

    /** 上下班提醒页的「当前输出设备」说明，与报时页共用同一套判定。 */
    private fun currentOutputDescription(): String =
        describeOutput(OffWorkSettingsStorage.load(this).devicePolicy)

    /**
     * 开始监听音频输出设备变化。
     *
     * 插入/拔出耳机、蓝牙连上或断开时，系统会回调，
     * 借此让两页的「当前输出设备」自动更新，不用手动点刷新。
     */
    private fun startDeviceMonitoring() {
        try {
            val manager = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return
            val callback = object : android.media.AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>?) {
                    mainHandler.post { refreshAllDeviceStatus() }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>?) {
                    mainHandler.post { refreshAllDeviceStatus() }
                }
            }
            manager.registerAudioDeviceCallback(callback, mainHandler)
            deviceCallback = callback
        } catch (error: Throwable) {
            // 监听失败不影响手动查看（切策略时仍会刷新）
        }
    }

    /** 停止监听，避免 Activity 销毁后仍持有回调造成泄漏。 */
    private fun stopDeviceMonitoring() {
        try {
            val manager = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
            deviceCallback?.let { manager?.unregisterAudioDeviceCallback(it) }
        } catch (_: Throwable) {
            // 忽略
        }
        deviceCallback = null
    }

    /** 同时刷新两页的输出设备显示。 */
    private fun refreshAllDeviceStatus() {
        refreshClockDeviceStatus()
        offWorkDeviceStatusRef?.text = currentOutputDescription()
    }

    /** 刷新报时页的「当前输出设备」显示。 */
    private fun refreshClockDeviceStatus() {
        val view = clockDeviceStatusRef ?: return
        val extras = Settings.extras(this)
        view.text = describeOutput(extras.devicePolicy)
    }

    /**
     * 生成「当前输出 + 按策略会发生什么」的说明文字。
     *
     * 报时页与上下班页共用同一套判定，避免两页显示不一致。
     */
    private fun describeOutput(policy: DevicePolicy): String {
        return try {
            val manager = getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
            val devices = manager.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
            val headset = OutputHelper.isHeadsetConnected(this)
            val actual = when {
                devices.any {
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                } -> "有线耳机"
                headset -> "蓝牙音频（活动路由）"
                else -> "手机扬声器"
            }
            val effect = when (policy) {
                DevicePolicy.ALWAYS -> "会播报"
                DevicePolicy.HEADSET_ONLY -> if (headset) "会播报" else "静默（不播报也不振动）"
                DevicePolicy.HEADSET_SPEAK_ELSE_VIBRATE -> if (headset) "会播报" else "只振动，不播报"
            }
            "当前输出：$actual\n按当前策略：$effect"
        } catch (error: Throwable) {
            "当前输出：无法读取（${error.message}）"
        }
    }

    /** 分钟数（0 点起算）转 HH:mm。 */
    private fun minuteLabel(minuteOfDay: Int): String =
        String.format(Locale.US, "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60)

    /**
     * 更新指定下标的时段。
     *
     * @param rebuild 是否重建列表。输入框改分钟数时传 false，
     *   否则会销毁正在编辑的输入框、导致焦点丢失。
     */
    private fun updateRange(index: Int, rebuild: Boolean = true, transform: (TimeRange) -> TimeRange) {
        val current = OffWorkSettingsStorage.load(this)
        val ranges = current.ranges.toMutableList()
        val existing = ranges.getOrNull(index) ?: return
        ranges[index] = transform(existing)
        OffWorkSettingsStorage.save(this, current.copy(ranges = ranges))
        if (rebuild) rebuildOffWorkRanges()
        onSettingChanged()
    }

    private fun addOffWorkRange() {
        val current = OffWorkSettingsStorage.load(this)
        OffWorkSettingsStorage.save(
            this, current.copy(ranges = current.ranges + TimeRange(startHour = 13, startMinute = 0,
                endHour = 18, endMinute = 0))
        )
        rebuildOffWorkRanges()
        onSettingChanged()
    }

    private fun deleteOffWorkRange(index: Int) {
        val current = OffWorkSettingsStorage.load(this)
        if (current.ranges.size <= 1) {
            statusView?.text = "至少保留一个时段"
            return
        }
        val ranges = current.ranges.toMutableList()
        ranges.removeAt(index)
        OffWorkSettingsStorage.save(this, current.copy(ranges = ranges))
        rebuildOffWorkRanges()
        onSettingChanged()
    }

    /** 试听某类提醒。 */
    private fun previewReminder(kind: ReminderKind) {
        try {
            val minutes = when (kind) {
                ReminderKind.BEFORE_START, ReminderKind.BEFORE_END -> 5
                else -> 0
            }
            val intent = Intent(this, OffWorkService::class.java).apply {
                action = "SPEAK"
                // preview=true：服务端据此跳过「总开关必须开启」的检查
                putExtra("preview", true)
                putExtra("kind", kind.name)
                putExtra("minutes", minutes)
            }
            // Android 8+ 用 startForegroundService；更低版本回退 startService
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            statusView?.text = "正在试听：${kind.text(minutes)}"
        } catch (error: Throwable) {
            statusView?.text = "试听失败：${error.message}"
        }
    }

    /**
     * 折叠开关行：细项默认收起，点按展开/收起。
     * 减少首屏开关数量，常用设置一眼看完，细项按需调整。
     */
    private fun addDetailToggle(
        parent: LinearLayout,
        container: LinearLayout,
        text: String = "细项设置",
        section: Boolean = false
    ): TextView {
        container.visibility = View.GONE
        if (!section) container.setPadding(dp(16), 0, 0, dp(4))
        val toggle = TextView(this)
        toggle.tag = text
        toggle.text = "$text  +"
        if (section) {
            toggle.textSize = 20f
            toggle.setTextColor(primaryTextColor())
            toggle.setTypeface(null, Typeface.BOLD)
            toggle.setPadding(0, dp(26), 0, dp(6))
        } else {
            toggle.textSize = 14f
            toggle.setTextColor(accentColor())
            toggle.setPadding(0, dp(8), 0, dp(8))
        }
        toggle.isClickable = true
        toggle.isFocusable = true
        toggle.setOnClickListener {
            val expand = container.visibility != View.VISIBLE
            container.visibility = if (expand) View.VISIBLE else View.GONE
            val base = toggle.tag as? String ?: text
            toggle.text = if (expand) "$base  −" else "$base  +"
        }
        parent.addView(toggle)
        parent.addView(container)
        return toggle
    }

    /**
     * 应用图标切换区：每个变体一行（预览图 + 单选），点选立即切换桌面图标。
     * 当前选中项以系统组件启用状态为准（AppIcon.current），不只看本地记录。
     */
    private fun buildIconSection(root: LinearLayout) {
        val current = AppIcon.current(this)
        val iconDetail = LinearLayout(this)
        iconDetail.orientation = LinearLayout.VERTICAL
        val iconToggle = addDetailToggle(
            root, iconDetail, "应用图标 · ${current.label}", section = true
        )
        addLabel(
            iconDetail,
            "点选立即更换桌面与通知图标。透明底效果取决于启动器，" +
                "个别启动器会给图标自动垫底色。",
            13f
        )
        val radios = ArrayList<RadioButton>()
        AppIcon.variants.forEach { variant ->
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.background = roundedBg(cardColor(), 16, themeDividerColor())
            row.setPadding(dp(12), dp(10), dp(12), dp(10))
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(4)) }

            val preview = ImageView(this)
            preview.setImageResource(variant.iconRes)
            // 中灰底衬托透明底变体的预览，深/白标记都看得见
            preview.setBackgroundColor(0xFF80868B.toInt())
            preview.layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            row.addView(preview)

            val radio = RadioButton(this)
            radio.buttonTintList = ColorStateList.valueOf(accentColor())
            radio.textSize = 15f
            radio.setTextColor(primaryTextColor())
            radio.text = variant.label
            radio.isChecked = variant.key == current.key
            radio.setPadding(dp(12), 0, 0, 0)
            radios.add(radio)
            row.addView(radio)

            val select = {
                if (AppIcon.current(this).key != variant.key) {
                    if (AppIcon.apply(this, variant)) {
                        radios.forEach { it.isChecked = it === radio }
                        iconToggle.tag = "应用图标 · ${variant.label}"
                        iconToggle.text = "应用图标 · ${variant.label}  −"
                        // 常驻通知图标同步刷新（不重置排程）
                        try {
                            if (Settings.enabled(this)) {
                                startService(
                                    Intent(this, ClockService::class.java)
                                        .setAction(ClockService.REFRESH_NOTIFICATION)
                                )
                            }
                        } catch (_: Throwable) {
                            // 通知下次更新时也会同步，不阻断切换
                        }
                        statusView?.text =
                            "桌面图标已切换为「${variant.label}」。" +
                                "若桌面没立刻变化，稍等片刻或重启启动器；" +
                                "旧快捷方式失效时从应用抽屉重新添加。"
                    } else {
                        radios.forEach { it.isChecked = it === radios[AppIcon.variants.indexOf(AppIcon.current(this))] }
                        statusView?.text = "图标切换失败，请重试"
                    }
                } else {
                    radios.forEach { it.isChecked = it === radio }
                }
            }
            row.setOnClickListener { select() }
            radio.setOnClickListener { select() }
            iconDetail.addView(row)
        }
    }

    /** 创建一个带自动保存的开关，并添加到指定容器。 */
    private fun makeSwitch(parent: LinearLayout, text: String, checked: Boolean): Switch {
        val view = Switch(this).also { styleSwitch(it) }
        styleSwitch(view)
        view.text = text
        view.isChecked = checked
        view.setOnCheckedChangeListener { _, _ -> onSettingChanged() }
        parent.addView(view)
        return view
    }

    private fun requestNeededPermissions() {
        try {
            val wanted = ArrayList<String>()
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                wanted.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            val extras = Settings.extras(this)
            // 只有确实要播天气时才申请定位
            if (extras.hasWeatherContent &&
                checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
            ) {
                wanted.add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
            // 只有选了系统铃声时才需要音频读取权限
            if (extras.chimeSource == ChimeSource.SYSTEM && extras.chimeUri.isNotBlank() &&
                checkSelfPermission(audioReadPermission()) != PackageManager.PERMISSION_GRANTED
            ) {
                wanted.add(audioReadPermission())
            }
            if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 10)
        } catch (_: Throwable) {
            // 忽略
        }
    }

    /** 读取系统铃声所需的音频权限：Android 13 起按媒体类型细分。 */
    private fun audioReadPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private fun ensureAudioReadPermission() {
        try {
            if (checkSelfPermission(audioReadPermission()) == PackageManager.PERMISSION_GRANTED) return
            requestPermissions(arrayOf(audioReadPermission()), 11)
        } catch (_: Throwable) {
            // 忽略
        }
    }

    /** 重新打开天气总开关时补申请定位权限（启动时可能因天气关闭而未申请）。 */
    private fun requestLocationPermissionIfNeeded() {
        try {
            if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                return
            }
            requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), 12)
        } catch (_: Throwable) {
            // 忽略
        }
    }

    private fun enableBroadcast() {
        if (!ClockAlarms.permitted(this)) {
            statusView?.text = "请允许“闹钟和提醒”，返回后再次点击，才能在锁屏时准时报播"
            openAlarmPermission()
            return
        }
        persistAll()
        Settings.setEnabled(this, true)
        try {
            startForegroundService(Intent(this, ClockService::class.java).setAction(ClockService.START))
        } catch (error: Throwable) {
            statusView?.text = "开启失败：${error.message}"
            return
        }
        updateToggleButton()
        showStatus("已开启报时")
    }

    private fun disableBroadcast() {
        Settings.setEnabled(this, false)
        ClockAlarms.cancel(this)
        try {
            stopService(Intent(this, ClockService::class.java))
        } catch (_: Throwable) {
            // 忽略
        }
        updateToggleButton()
        statusView?.text = "已关闭报时，设置已保留"
    }

    private fun updateToggleButton() {
        toggleButton?.text = if (Settings.enabled(this)) "关闭报时" else "开启报时"
    }

    /** 用界面上的天气快照组装试听文本，与正式播报一致的开关规则。 */
    private fun buildPreviewText(): String {
        val now = ZonedDateTime.now()
        val extras = Settings.extras(this)
        val timeSentence = BroadcastText.timeSentence(now, extras)
        // 试听时没有天气对象，用已缓存的文本拼接（缓存本身是完整描述）
        val weatherSentence = if (extras.hasWeatherContent) {
            val cached = Settings.cachedWeather(this)
            if (cached.isNotBlank()) BroadcastText.simpleWeatherSentence(cached)
            else lastWeatherSpeech?.let { BroadcastText.simpleWeatherSentence(it) }
        } else {
            null
        }
        val termSentence = try {
            if (extras.solarTermEnabled) SolarTerms.infoFor(now.toLocalDate(), now.zone).speech else null
        } catch (_: Throwable) {
            null
        }
        return BroadcastText.build(timeSentence, weatherSentence, termSentence)
    }

    private fun refreshPreview() {
        val target = previewView ?: return
        target.text = "正在获取天气与节气…"
        val now = ZonedDateTime.now()
        val extras = Settings.extras(this)
        val runner = executor
        if (runner == null) {
            target.text = "预览不可用"
            return
        }
        runner.execute {
            val termInfo = try {
                if (extras.solarTermEnabled) SolarTerms.infoFor(now.toLocalDate(), now.zone) else null
            } catch (_: Throwable) {
                null
            }

            var weatherLine = ""
            if (extras.hasWeatherContent) {
                weatherLine = try {
                    fetchWeatherLine(extras)
                } catch (error: Throwable) {
                    "天气获取失败：" + (error.message ?: "未知错误")
                }
            }

            val finalWeather = weatherLine
            mainHandler.post {
                try {
                    val isReal = finalWeather.isNotEmpty() &&
                        !finalWeather.contains("获取失败") &&
                        !finalWeather.contains("定位")
                    lastWeatherSpeech = if (isReal) finalWeather else null
                    val termLine = if (termInfo != null) {
                        "今日节气：${termInfo.title}（${termInfo.speech}）"
                    } else {
                        "今日节气：未开启"
                    }
                    val timeText = if (extras.hasTimeContent) {
                        now.format(
                            DateTimeFormatter.ofPattern("M月d日 EEEE HH:mm", Locale.SIMPLIFIED_CHINESE)
                        )
                    } else {
                        "未开启"
                    }
                    val weatherText = if (finalWeather.isEmpty()) "未开启" else finalWeather
                    val coords = Settings.extras(this@MainActivity)
                    val coordsLine = if (coords.hasLocation)
                        "\n坐标：" + String.format(Locale.US, "%.4f, %.4f", coords.latitude, coords.longitude)
                    else ""
                    previewView?.text = "时间：$timeText\n天气：$weatherText\n$termLine$coordsLine"
                } catch (_: Throwable) {
                    previewView?.text = "预览刷新失败"
                }
            }
        }
    }

    private fun fetchWeatherLine(extras: Extras): String {
        val context = this
        var lat = extras.latitude
        var lon = extras.longitude

        if (extras.autoLocate && LocationHelper.hasPermission(context)) {
            val latch = CountDownLatch(1)
            val holder = AtomicReference<LocationHelper.Point?>(null)
            mainHandler.post {
                try {
                    LocationHelper.request(context, 6_000L) { point ->
                        holder.set(point)
                        latch.countDown()
                    }
                } catch (_: Throwable) {
                    latch.countDown()
                }
            }
            try {
                latch.await(7, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            val point = holder.get()
            if (point != null) {
                lat = point.latitude
                lon = point.longitude
                Settings.saveLocation(context, lat, lon)
            }
        }

        if (lat.isNaN() || lon.isNaN()) {
            return Settings.cachedWeather(context).takeIf { it.isNotBlank() }
                ?: "未开启定位或未授权，且无缓存坐标"
        }

        val result = WeatherClient.fetch(lat, lon)
        val weather = result.getOrNull()
        if (weather == null) {
            val cached = Settings.cachedWeather(context)
            return if (cached.isNotBlank()) cached
            else "天气获取失败：" + (result.exceptionOrNull()?.message ?: "未知错误")
        }
        val speech = weather.speech(extras.placeName.takeIf { it.isNotBlank() })
        Settings.saveCachedWeather(context, speech)
        return speech
    }

    private fun renderSlots() {
        val container = slotContainer ?: return
        container.removeAllViews()
        var i = 0
        while (i < slots.size) {
            val index = i
            val slot = slots[i]
            val row = LinearLayout(this)

            val startButton = Button(this)
            startButton.text = Schedule.clock(slot.start)
            startButton.setOnClickListener {
                pickTime(slot.start) { hour, minute ->
                    if (index < slots.size) {
                        slots[index] = slots[index].copy(start = hour * 60 + minute)
                        renderSlots()
                        onSettingChanged()
                    }
                }
            }
            row.addView(startButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val divider = TextView(this)
            divider.text = " 至 "
            row.addView(divider)

            val endButton = Button(this)
            endButton.text = Schedule.clock(slot.end)
            endButton.setOnClickListener {
                pickTime(slot.end) { hour, minute ->
                    if (index < slots.size) {
                        slots[index] = slots[index].copy(end = hour * 60 + minute)
                        renderSlots()
                        onSettingChanged()
                    }
                }
            }
            row.addView(endButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val deleteButton = Button(this)
            deleteButton.text = "删除"
            deleteButton.setOnClickListener {
                if (index < slots.size) {
                    slots.removeAt(index)
                    renderSlots()
                    onSettingChanged()
                }
            }
            row.addView(deleteButton)

            container.addView(row)
            i++
        }
    }

    private fun pickTime(current: Int, onPicked: (Int, Int) -> Unit) {
        try {
            TimePickerDialog(this, { _, hour, minute -> onPicked(hour, minute) }, current / 60, current % 60, true).show()
        } catch (error: Throwable) {
            statusView?.text = "选择时间失败：${error.message}"
        }
    }

    /** 读取当前界面排程；未选天或无时段时返回 null（不覆盖已存值）。 */
    private fun readScheduleForSave(): Schedule? {
        if (dayChecks.isEmpty() || slots.isEmpty()) return null
        val selected = HashSet<Int>()
        var i = 0
        while (i < dayChecks.size) {
            if (dayChecks[i].isChecked) selected.add(i + 1)
            i++
        }
        if (selected.isEmpty()) return null
        val intervalValue = intervals.getOrElse(intervalSpinner?.selectedItemPosition ?: 4) { 30 }
        val modeValue = modeSpinner?.selectedItemPosition ?: 0
        return Schedule(selected, ArrayList(slots), modeValue, intervalValue)
    }

    private fun readSchedule(): Schedule? = readScheduleForSave()

    private fun showStatus(message: String) {
        val schedule = readScheduleForSave() ?: Settings.load(this)
        val now = ZonedDateTime.now()
        val next = if (Settings.enabled(this)) ClockAlarms.next(this) else schedule.next(now, now)
        val formatted = next?.format(DateTimeFormatter.ofPattern("M月d日 HH:mm")) ?: "没有可用时间"
        val modeIndex = schedule.mode.coerceIn(0, Schedule.modes.size - 1)
        statusView?.text = "$message\n${Schedule.modes[modeIndex]}\n下一次计划：$formatted"
    }

    override fun onInit(result: Int) {
        speechInitialized = true
        try {
            if (result == TextToSpeech.SUCCESS) {
                val language = tts?.setLanguage(Locale.SIMPLIFIED_CHINESE)
                speechReady = language != null && language >= TextToSpeech.LANG_AVAILABLE &&
                    tts?.let { TimeSpeech.configure(it, focus()) } == true
            }
        } catch (_: Throwable) {
            speechReady = false
        }
        if (!speechReady) {
            mainHandler.post {
                statusView?.text = "中文语音不可用，请在系统文字转语音设置中安装中文语音（界面仍可用）"
            }
        }
    }

    /** 试听完整播报：先提示音，后正文，与正式播报一致。 */
    private fun preview(text: String, source: String) {
        if (!speechReady) {
            statusView?.text = if (speechInitialized) "中文语音不可用，请检查系统文字转语音设置" else "正在准备中文语音…"
            return
        }
        val extras = Settings.extras(this)
        focus().request(extras.duckOthers)
        statusView?.text = "正在试听…"
        chime().setProgressCallback { progress ->
            mainHandler.post { waveformView?.setProgress(progress) }
        }
        chime().play(extras) {
            mainHandler.post {
                chime().setProgressCallback(null)
                waveformView?.setProgress(0f)
                val now = ZonedDateTime.now()
                previewTracker.clear()
                val id = previewTracker.begin(SpeechRecord(now, text, source))
                val result = try {
                    TimeSpeech.speak(tts, text, id)
                } catch (_: Throwable) {
                    -1
                }
                if (result != TextToSpeech.SUCCESS) {
                    previewTracker.fail(id)
                    focusHelper?.release()
                }
                statusView?.text = if (result == TextToSpeech.SUCCESS) "正在试听：$text" else "试听失败，请检查系统语音设置"
            }
        }
    }

    private fun openAlarmPermission() {
        if (Build.VERSION.SDK_INT >= 31 && !ClockAlarms.permitted(this)) {
            try {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (error: Throwable) {
                statusView?.text = "无法打开权限设置：${error.message}"
            }
        } else {
            statusView?.text = "已具备锁屏播报所需闹钟权限"
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            updateToggleButton()
            // 回到前台时刷新一次，覆盖「在系统设置里改了输出」的情况
            refreshAllDeviceStatus()
            if (Settings.enabled(this) && ClockAlarms.permitted(this)) {
                startForegroundService(Intent(this, ClockService::class.java).setAction(ClockService.RESTORE))
            }
        } catch (_: Throwable) {
            // 忽略
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 10) refreshPreview()
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(citySaveRunnable)
        persistAll()
    }

    override fun onDestroy() {
        stopDeviceMonitoring()
        previewTracker.clear()
        focusHelper?.release()
        chimePlayer?.release()
        chimePlayer = null
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {
            // 忽略
        }
        tts = null
        executor?.shutdownNow()
        executor = null
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_PICK_CHIME = 21
        private const val REQUEST_PICK_OFFWORK_CHIME = 22
    }
}
