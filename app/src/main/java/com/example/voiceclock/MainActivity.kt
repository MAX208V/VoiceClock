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
import android.util.TypedValue
import android.view.DragEvent
import android.view.Gravity
import android.view.HapticFeedbackConstants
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
    private var frequencySpinner: Spinner? = null
    private var slotContainer: LinearLayout? = null
    private var weatherSwitch: Switch? = null
    private var solarTermSwitch: Switch? = null
    // 上下班提醒
    private var offWorkEnabledSwitch: Switch? = null
    private var offWorkVibrateSwitch: Switch? = null
    /** 两页「音频」区的刷新入口：同一份全局设置，任一页改动两页同步。 */
    private val audioSections = ArrayList<AudioSectionView>()
    /** 音频输出变化监听，用于自动刷新「当前输出设备」显示。 */
    private var deviceCallback: android.media.AudioDeviceCallback? = null
    private var offWorkRangeContainer: LinearLayout? = null
    /** 已展开「提前提醒」的时段下标：卡片重建后保持展开，默认全部折叠。 */
    private val expandedAdvanceRanges = mutableSetOf<Int>()
    private var offWorkDetailContainer: LinearLayout? = null
    private val offWorkDayChecks = ArrayList<CheckBox>()
    // 播报内容
    private var timeSwitch: Switch? = null
    private var broadcastOrderContainer: LinearLayout? = null
    private var toggleButton: Button? = null

    private val dayChecks = ArrayList<CheckBox>()
    private val slots = ArrayList<TimeSlot>()
    /** 频率选项：标签 to (mode, interval)，与 Schedule 的存储格式对应。 */
    private val frequencyOptions = listOf(
        "每 5 分钟" to (0 to 5),
        "每 10 分钟" to (0 to 10),
        "每 15 分钟" to (0 to 15),
        "每 30 分钟" to (0 to 30),
        "每 60 分钟" to (0 to 60),
        "整点" to (1 to 30),
        "半点" to (2 to 30),
        "整点和半点" to (3 to 30)
    )

    private fun frequencyIndexOf(mode: Int, interval: Int): Int {
        val exact = frequencyOptions.indexOfFirst { it.second == (mode to interval) }
        if (exact >= 0) return exact
        val byMode = frequencyOptions.indexOfFirst { it.second.first == mode }
        return if (byMode >= 0) byMode else 3
    }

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
        // 音频是全局一份：旧版本两处存量不一致时，以报时页为准对齐上下班存储
        reconcileSharedAudioSettings()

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

        // 宝钗主题人物横幅：87 版服化风格的宝钗形象（蜜合袄、玫瑰紫褂、金锁、蘅芜苑）
        if (isBaochai()) {
            val banner = ImageView(this)
            banner.setImageResource(R.drawable.baochai_banner)
            banner.scaleType = ImageView.ScaleType.CENTER_CROP
            banner.contentDescription = "薛宝钗 · 蘅芜苑"
            banner.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(18).toFloat())
                }
            }
            banner.clipToOutline = true
            banner.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(168)
            ).apply { setMargins(dp(16), dp(8), dp(16), dp(4)) }
            outer.addView(banner)
        }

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
        addLabel(root, "改动自动保存", 14f)

        // ---------- 播报预览（产品核心：一眼看到会念什么） ----------
        previewView = TextView(this)
        previewView?.let { styleCardText(it) }
        if (isBaochai()) {
            // 预览卡窗棂双框：外金、内玫瑰
            previewView?.background = android.graphics.drawable.LayerDrawable(
                arrayOf(
                    roundedBg(cardColor(), 14, goldColor()),
                    roundedBg(0x00000000, 11, 0x668E5578.toInt())
                )
            ).apply {
                setLayerInset(1, dp(5), dp(5), dp(5), dp(5))
            }
            // 预览卡右上角挂金锁
            val lock = getDrawable(R.drawable.ic_gold_lock)?.mutate()
            lock?.setBounds(0, 0, dp(34), dp(34))
            previewView?.setCompoundDrawables(null, null, lock, null)
            previewView?.compoundDrawablePadding = dp(10)
        }
        previewView?.text = "正在获取天气与节气…"
        root.addView(previewView)
        val previewRow = LinearLayout(this)
        previewRow.orientation = LinearLayout.HORIZONTAL
        val listenButton = Button(this)
        listenButton.text = "试听播报"
        stylePrimaryButton(listenButton)
        listenButton.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { setMargins(0, dp(4), dp(4), dp(4)) }
        listenButton.setOnClickListener { preview(buildPreviewText(), "试听") }
        previewRow.addView(listenButton)
        val historyButton = Button(this)
        historyButton.text = "今日记录"
        styleButton(historyButton)
        historyButton.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { setMargins(dp(4), dp(4), 0, dp(4)) }
        historyButton.setOnClickListener {
            try {
                startActivity(Intent(this, HistoryActivity::class.java))
            } catch (error: Throwable) {
                statusView?.text = "打开记录失败：${error.message}"
            }
        }
        previewRow.addView(historyButton)
        root.addView(previewRow)

        // ---------- 播报内容：只问意图，句子由产品决定 ----------
        addLabel(root, "播报内容", 20f)
        suppressAutoSave = true
        timeSwitch = makeSwitch(root, "时间", extras.timeEnabled)
        weatherSwitch = makeSwitch(root, "天气（自动定位）", extras.weatherEnabled)
        weatherSwitch?.setOnCheckedChangeListener { _, checked ->
            if (checked) requestLocationPermissionIfNeeded()
            onSettingChanged()
            refreshPreview()
        }
        solarTermSwitch = makeSwitch(root, "二十四节气", extras.solarTermEnabled)

        // 播报顺序：四段可任意排，例如先报当前时间、再报日期星期
        addLabel(root, "播报顺序", 15f)
        addLabel(root, "长按拖动调整先后，试听播报会按新顺序念。", 13f)
        broadcastOrderContainer = LinearLayout(this)
        broadcastOrderContainer?.orientation = LinearLayout.VERTICAL
        root.addView(broadcastOrderContainer)
        rebuildBroadcastOrderRows()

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
        buildWeekdayPreset(
            offWorkDetail, offWorkDayChecks,
            OffWorkSettingsStorage.load(this).weekdays,
            statutoryWorkday = true
        ) { days ->
            val cur = OffWorkSettingsStorage.load(this)
            OffWorkSettingsStorage.save(this, cur.copy(weekdays = days))
            onSettingChanged()
        }

        // 振动：一个开关即可，振动模式由产品固定（上下班短振、休息双振）
        offWorkVibrateSwitch = makeSwitch(
            offWorkDetail, "提醒时振动", OffWorkSettingsStorage.load(this).vibrate
        )
        addButton(offWorkDetail, "试听下班提醒") { previewReminder(ReminderKind.ON_END) }

        // 音频：与报时页同一套共享实现，铃声本页单独储存（总开关关闭时也可先配置）
        buildAudioSection(offRoot, ChimeScope.OFFWORK)

        // 首次渲染时段列表
        rebuildOffWorkRanges()

        // ---------- 音频（默认折叠）：与上下班页同一套共享实现，铃声本页单独储存 ----------
        buildAudioSection(root, ChimeScope.CLOCK)
        suppressAutoSave = false

        // ---------- 排程 ----------
        addLabel(root, "排程", 20f)
        suppressAutoSave = true
        addLabel(root, "频率", 15f)
        frequencySpinner = Spinner(this).also { styleSpinner(it) }
        frequencySpinner?.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            frequencyOptions.map { it.first }
        )
        frequencySpinner?.setSelection(frequencyIndexOf(saved.mode, saved.interval))
        root.addView(frequencySpinner)
        var frequencySuppress = true
        frequencySpinner?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (frequencySuppress) { frequencySuppress = false; return }
                if (!suppressAutoSave) onSettingChanged()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        addLabel(root, "生效星期", 15f)
        buildWeekdayPreset(root, dayChecks, saved.days) { onSettingChanged() }

        addLabel(root, "每天时段", 15f)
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
        addButton(root, "锁屏报时权限") { openAlarmPermission() }

        // ---------- 界面主题 ----------
        buildThemeSection(root)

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
        // 打开应用时对齐一次常驻通知图标（旧版切换未生效时更新后自动同步）
        refreshNotificationIcon()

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

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        val scope = when (requestCode) {
            REQUEST_PICK_CHIME_CLOCK -> ChimeScope.CLOCK
            REQUEST_PICK_CHIME_OFFWORK -> ChimeScope.OFFWORK
            else -> return
        }
        if (resultCode != RESULT_OK) return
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
            // 只存本页：另一页铃声保持不变
            saveChimeState(
                scope,
                ChimeSectionState(
                    enabled = true,
                    source = ChimeSource.SYSTEM,
                    uri = uri.toString(),
                    label = label
                )
            )
            statusView?.text = "${scope.label}提示音已设为：$label"
            // 立即试听一次选中的铃声：播不出来会回退内置并在状态里说明原因，
            // 避免「选了却还是默认音」时无从判断
            try {
                val player = chime()
                player.play(ChimeSource.SYSTEM, uri.toString(), 0) {
                    mainHandler.post {
                        player.lastProblem?.let { problem ->
                            statusView?.text = "已保存，但试听回退内置提示音：$problem"
                        }
                    }
                }
            } catch (_: Throwable) {
                // 试听失败不影响保存结果
            }
            // 读取系统铃声需要音频权限，缺失会导致播放回退成内置音
            ensureAudioReadPermission()
        } catch (error: Throwable) {
            statusView?.text = "保存提示音失败：${error.message}"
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
                    // 细粒度由产品决定：完整句子（体感不同才念、降水才念）
                    speakClock = true,
                    speakDate = true,
                    speakWeekday = true,
                    speakPeriod = true,
                    weatherEnabled = weatherSwitch?.isChecked ?: current.weatherEnabled,
                    speakWeatherText = true,
                    speakTemperature = true,
                    speakApparent = true,
                    speakPrecipitation = true,
                    solarTermEnabled = solarTermSwitch?.isChecked ?: current.solarTermEnabled,
                    autoLocate = true,
                    duckOthers = true,
                    chimeMaxSeconds = 0,
                    placeName = ""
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
    // 界面主题：默认（深墨 + 蓝）与宝钗·蘅芜两套，颜色按系统明暗切换。
    // 宝钗配色取自原文意象：蜜合色棉袄、玫瑰紫比肩褂、葱黄绫裙、
    // 蘅芜苑雪洞般素净、青纱帐幔、金锁。艳而不奢，半新不旧。

    enum class UiTheme(val key: String, val label: String) {
        DEFAULT("default", "默认 · 深墨"),
        BAOCHAI("baochai", "宝钗 · 蘅芜")
    }

    private fun uiTheme(): UiTheme {
        val key = getSharedPreferences("ui_theme", MODE_PRIVATE).getString("theme", null)
        return UiTheme.values().firstOrNull { it.key == key } ?: UiTheme.DEFAULT
    }

    private fun isBaochai(): Boolean = uiTheme() == UiTheme.BAOCHAI

    private fun isNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun bgColor(): Int = when {
        isBaochai() && isNight() -> 0xFF141C19.toInt()   // 青纱帐
        isBaochai() -> 0xFFF5EFE3.toInt()                // 蜜合雪
        isNight() -> 0xFF0F1115.toInt()
        else -> 0xFFF5F6F8.toInt()
    }

    private fun cardColor(): Int = when {
        isBaochai() && isNight() -> 0xFF1E2A25.toInt()   // 蘅芜夜
        isBaochai() -> 0xFFFFFDF7.toInt()                // 雪洞白
        isNight() -> 0xFF1A1E24.toInt()
        else -> 0xFFFFFFFF.toInt()
    }

    private fun primaryTextColor(): Int = when {
        isBaochai() && isNight() -> 0xFFF0E7D6.toInt()
        isBaochai() -> 0xFF2B2620.toInt()                // 漆黑油光
        isNight() -> 0xFFF2F4F7.toInt()
        else -> 0xFF101418.toInt()
    }

    private fun secondaryTextColor(): Int = when {
        isBaochai() && isNight() -> 0xFFA79E8C.toInt()
        isBaochai() -> 0xFF8A7D6B.toInt()                // 蘅芜灰
        isNight() -> 0xFF9AA3AF.toInt()
        else -> 0xFF667085.toInt()
    }

    private fun accentColor(): Int = when {
        isBaochai() && isNight() -> 0xFFB87A9B.toInt()   // 玫瑰紫（夜）
        isBaochai() -> 0xFF8E5578.toInt()                // 玫瑰紫
        else -> 0xFF3B82F6.toInt()
    }

    /** 金锁金：宝钗主题的描边与点缀色。 */
    private fun goldColor(): Int = 0xFFC9A24B.toInt()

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
            intArrayOf(
                // 宝钗主题：开关珠子是金锁金
                if (isBaochai()) goldColor() else 0xFFFFFFFF.toInt(),
                if (isNight()) 0xFF9AA3AF.toInt() else 0xFFFFFFFF.toInt()
            )
        )
        view.trackTintList = ColorStateList(
            states,
            intArrayOf(
                accentColor(),
                when {
                    isBaochai() && isNight() -> 0xFF33413A.toInt()
                    isBaochai() -> 0xFFDCCFB4.toInt()    // 蜜合
                    isNight() -> 0xFF3A4149.toInt()
                    else -> 0xFFD0D5DD.toInt()
                }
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

    /** 次级按钮：卡片底 + 细边框 + 圆角；宝钗主题蜜合底、金边、配古典图标。 */
    private fun styleButton(view: Button) {
        view.isAllCaps = false
        view.textSize = 15f
        view.setTextColor(primaryTextColor())
        view.background = if (isBaochai()) {
            roundedBg(if (isNight()) cardColor() else 0xFFFBF6EA.toInt(), 14, goldColor())
        } else {
            roundedBg(cardColor(), 14, themeDividerColor())
        }
        if (isBaochai()) {
            // 文字常在样式之后才设置，等布局时按文字配图标
            view.post { decorateButton(view) }
        }
        view.minHeight = dp(48)
        view.setPadding(dp(16), dp(10), dp(16), dp(10))
        view.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(6), 0, dp(6)) }
    }

    /**
     * 宝钗主题按钮装饰：按功能配古典图标——
     * 今日记录卷轴、试听团扇、铃声编钟、恢复如意、权限门环、
     * 时刻日晷、添加时段海棠，其余牡丹。主按钮已有金锁，不重复。
     */
    private fun decorateButton(view: Button) {
        if (!isBaochai() || view.tag == "primary") return
        val text = view.text?.toString().orEmpty()
        if (text.isBlank()) return
        val res = when {
            "记录" in text -> R.drawable.ic_scroll
            "试听" in text -> R.drawable.ic_fan
            "铃声" in text || "提示音" in text && "恢复" !in text -> R.drawable.ic_bell
            "恢复" in text -> R.drawable.ic_ruyi
            "权限" in text -> R.drawable.ic_door_ring
            "添加时段" in text -> R.drawable.ic_haitang
            "添加" in text -> R.drawable.ic_ruyi
            "开始" in text || "上班" in text -> R.drawable.ic_sunrise
            "结束" in text || "下班" in text -> R.drawable.ic_moon
            "休息" in text -> R.drawable.ic_sundial
            text.any { it.isDigit() } && ":" in text -> R.drawable.ic_sundial
            else -> R.drawable.ic_peony
        }
        val icon = getDrawable(res)?.mutate()
        icon?.setBounds(0, 0, dp(22), dp(22))
        view.setCompoundDrawables(icon, null, null, null)
        view.compoundDrawablePadding = dp(7)
    }

    /** 主按钮：默认蓝色填充；宝钗主题为金锁按钮（金底 + 金锁图标）。 */
    private fun stylePrimaryButton(view: Button) {
        view.tag = "primary"
        styleButton(view)
        if (isBaochai()) {
            view.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFFD9B45B.toInt(), 0xFFB98A2F.toInt())
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setStroke(maxOf(1, dp(1)), 0xFF8A6A24.toInt())
            }
            view.setTextColor(0xFF3A2A10.toInt())
            val lock = getDrawable(R.drawable.ic_gold_lock_dark)?.mutate()
            lock?.setBounds(0, 0, dp(24), dp(24))
            view.setCompoundDrawables(lock, null, null, null)
            view.compoundDrawablePadding = dp(8)
        } else {
            view.background = roundedBg(accentColor(), 14)
            view.setTextColor(0xFFFFFFFF.toInt())
        }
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
                if (isBaochai()) {
                    // 花签点缀：播报牡丹、音频菊花、排程梅花、上下班海棠
                    val flowerRes = when {
                        "音频" in text -> R.drawable.ic_chrysanthemum
                        "排程" in text || "星期" in text -> R.drawable.ic_plum
                        "上下班" in text || "时段" in text -> R.drawable.ic_haitang
                        else -> R.drawable.ic_peony
                    }
                    val peony = getDrawable(flowerRes)?.mutate()
                    peony?.setBounds(0, 0, dp(22), dp(22))
                    view.setCompoundDrawables(peony, null, null, null)
                    view.compoundDrawablePadding = dp(7)
                }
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
            if (isBaochai()) {
                roundedBg(accentColor(), 999, goldColor())
            } else {
                roundedBg(if (isNight()) accentColor() else primaryTextColor(), 999)
            }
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
    /**
     * 播报顺序行：长按拖动排序。
     *
     * 长按一行拾起（拖影跟随手指、原行半透明占位），拖动时其余行
     * 按手指位置实时让位，松手即按新顺序保存。
     */
    private fun rebuildBroadcastOrderRows() {
        val container = broadcastOrderContainer ?: return
        container.removeAllViews()
        val order = BroadcastSegment.normalize(Settings.extras(this).broadcastOrder)

        var dragFinished = false
        fun finishDrag() {
            if (dragFinished) return
            dragFinished = true
            val newOrder = (0 until container.childCount).mapNotNull { index ->
                container.getChildAt(index).tag as? BroadcastSegment
            }
            val normalized = BroadcastSegment.normalize(newOrder)
            val extras = Settings.extras(this)
            if (normalized != BroadcastSegment.normalize(extras.broadcastOrder)) {
                Settings.saveExtras(this, extras.copy(broadcastOrder = normalized))
                onSettingChanged()
                statusView?.text =
                    "播报顺序：" + normalized.joinToString(" → ") { it.label() }
            }
            rebuildBroadcastOrderRows()
        }

        container.setOnDragListener { _, event ->
            val dragged = event.localState as? BroadcastSegment
                ?: return@setOnDragListener false
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_LOCATION -> {
                    // 按手指纵坐标算目标位置，实时把占位行挪过去让位
                    val draggedRow = (0 until container.childCount)
                        .map { container.getChildAt(it) }
                        .firstOrNull { it.tag == dragged }
                    if (draggedRow != null) {
                        val currentIndex = container.indexOfChild(draggedRow)
                        var targetIndex = container.childCount - 1
                        for (index in 0 until container.childCount) {
                            val child = container.getChildAt(index)
                            if (event.y < child.top + child.height / 2f) {
                                targetIndex = index
                                break
                            }
                        }
                        if (targetIndex != currentIndex) {
                            container.removeView(draggedRow)
                            container.addView(draggedRow, targetIndex)
                        }
                    }
                    true
                }
                DragEvent.ACTION_DROP -> {
                    finishDrag()
                    true
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    finishDrag()
                    true
                }
                else -> true
            }
        }

        order.forEachIndexed { index, segment ->
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.tag = segment
            row.contentDescription = "长按拖动调整${segment.label()}的播报顺序"
            row.background = roundedBg(cardColor(), 14, themeDividerColor())
            row.setPadding(dp(14), dp(6), dp(14), dp(6))
            row.minimumHeight = dp(52)
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(3), 0, dp(3)) }

            val label = TextView(this)
            label.text = "${index + 1}. ${segment.label()}"
            label.textSize = 15f
            label.setTextColor(primaryTextColor())
            label.layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
            row.addView(label)

            val handle = TextView(this)
            handle.text = "≡"
            handle.textSize = 20f
            handle.setTextColor(secondaryTextColor())
            handle.setPadding(dp(12), dp(6), dp(2), dp(6))
            row.addView(handle)

            row.setOnLongClickListener {
                val started = row.startDragAndDrop(
                    null, View.DragShadowBuilder(row), segment, 0
                )
                if (started) {
                    row.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    // 原行半透明占位，显示松手后会落到的位置
                    row.alpha = 0.35f
                }
                started
            }
            container.addView(row)
        }
    }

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
        card.background = roundedBg(cardColor(), 16, themeDividerColor())
        card.setPadding(dp(14), dp(10), dp(14), dp(10))
        card.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(4), 0, dp(4)) }

        // 标题行：时段 + 启用开关 + 删除
        val titleRow = LinearLayout(this)
        titleRow.orientation = LinearLayout.HORIZONTAL
        titleRow.gravity = Gravity.CENTER_VERTICAL
        val title = TextView(this)
        title.text = range.label()
        title.textSize = 17f
        title.setTextColor(primaryTextColor())
        title.setTypeface(null, Typeface.BOLD)
        title.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        titleRow.addView(title)
        val enable = Switch(this).also { styleSwitch(it) }
        enable.isChecked = range.enabled
        enable.setOnCheckedChangeListener { _, checked ->
            updateRange(index) { it.copy(enabled = checked) }
        }
        titleRow.addView(enable)
        val delete = Button(this)
        delete.text = "删除"
        delete.setTextColor(secondaryTextColor())
        delete.background = null
        delete.setOnClickListener { deleteOffWorkRange(index) }
        titleRow.addView(delete)
        card.addView(titleRow)

        if (!range.enabled) return card

        // 上班 / 下班时刻
        val timeRow = LinearLayout(this)
        timeRow.orientation = LinearLayout.HORIZONTAL
        fun timeButton(label: String, hour: Int, minute: Int, onPick: (Int, Int) -> Unit): Button {
            val button = Button(this)
            button.text = "$label ${String.format(Locale.US, "%02d:%02d", hour, minute)}"
            styleButton(button)
            button.layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { setMargins(dp(2), dp(4), dp(2), dp(4)) }
            button.setOnClickListener {
                TimePickerDialog(this, { _, h, m -> onPick(h, m) }, hour, minute, true).show()
            }
            return button
        }
        timeRow.addView(timeButton("上班", range.startHour, range.startMinute) { h, m ->
            updateRange(index) { it.copy(startHour = h, startMinute = m) }
        })
        timeRow.addView(timeButton("下班", range.endHour, range.endMinute) { h, m ->
            updateRange(index) { it.copy(endHour = h, endMinute = m) }
        })
        card.addView(timeRow)

        // 提前提醒：默认折叠，只留「5分钟前」快捷档 + 自定义，上班/下班/休息统一
        // 当前生效档位：阶梯列表优先，旧单值存量合并展示
        val selectedAdvance = (
            TimeRange.normalizeAdvanceMinutes(range.advanceMinutesList).takeIf { it.isNotEmpty() }
                ?: listOfNotNull(
                    range.advanceStartMinutes.takeIf { range.remindBeforeStart && it > 0 },
                    range.advanceEndMinutes.takeIf { range.remindBeforeEnd && it > 0 },
                    range.advanceBreakMinutes.takeIf { range.remindBeforeBreak && it > 0 }
                )
            ).let { TimeRange.normalizeAdvanceMinutes(it) }

        fun applyAdvanceList(values: List<Int>) {
            val ladder = TimeRange.normalizeAdvanceMinutes(values)
            updateRange(index) {
                it.copy(
                    advanceMinutesList = ladder,
                    // 同步旧单值字段：旧版本/回退路径至少保留最大一档
                    remindBeforeStart = ladder.isNotEmpty(),
                    remindBeforeEnd = ladder.isNotEmpty(),
                    remindBeforeBreak = ladder.isNotEmpty(),
                    advanceStartMinutes = ladder.firstOrNull() ?: it.advanceStartMinutes,
                    advanceEndMinutes = ladder.firstOrNull() ?: it.advanceEndMinutes,
                    advanceBreakMinutes = ladder.firstOrNull() ?: it.advanceBreakMinutes,
                    // 总开关只跟随各自的提醒开关，选提前档位不能绕过开关
                    remindWorkStart = it.remindOnStart,
                    remindWorkEnd = it.remindOnEnd
                )
            }
        }

        val advanceSummary = if (selectedAdvance.isEmpty()) {
            "未设置"
        } else {
            selectedAdvance.joinToString("、") + "分钟前"
        }
        val advanceDetail = LinearLayout(this)
        advanceDetail.orientation = LinearLayout.VERTICAL
        val advanceExpanded = index in expandedAdvanceRanges
        advanceDetail.visibility = if (advanceExpanded) View.VISIBLE else View.GONE
        val advanceHeader = TextView(this)
        advanceHeader.textSize = 15f
        advanceHeader.setTextColor(primaryTextColor())
        advanceHeader.setTypeface(null, Typeface.BOLD)
        advanceHeader.setPadding(0, dp(10), 0, dp(6))
        advanceHeader.isClickable = true
        advanceHeader.isFocusable = true
        fun refreshAdvanceHeader() {
            val expanded = advanceDetail.visibility == View.VISIBLE
            advanceHeader.text =
                "提前提醒 · $advanceSummary  " + if (expanded) "−" else "+"
        }
        refreshAdvanceHeader()
        advanceHeader.setOnClickListener {
            val expand = advanceDetail.visibility != View.VISIBLE
            advanceDetail.visibility = if (expand) View.VISIBLE else View.GONE
            if (expand) expandedAdvanceRanges.add(index) else expandedAdvanceRanges.remove(index)
            refreshAdvanceHeader()
        }
        card.addView(advanceHeader)
        card.addView(advanceDetail)
        addLabel(
            advanceDetail,
            "点「5分钟前」快速开关，或自定义分钟添加；可多档阶梯，只对已开启的上班/下班/休息提醒生效，不选则不提前。",
            13f
        )

        val chipValues = TimeRange.normalizeAdvanceMinutes(
            listOf(5) + selectedAdvance
        )
        chipValues.chunked(4).forEach { rowValues ->
            val chipRow = LinearLayout(this)
            chipRow.orientation = LinearLayout.HORIZONTAL
            rowValues.forEach { minutes ->
                val selected = minutes in selectedAdvance
                val chip = Button(this)
                chip.text = "${minutes}分钟前"
                chip.isAllCaps = false
                chip.textSize = 14f
                chip.minHeight = dp(42)
                chip.setPadding(dp(4), dp(6), dp(4), dp(6))
                if (selected) {
                    chip.background = roundedBg(accentColor(), 999)
                    chip.setTextColor(0xFFFFFFFF.toInt())
                    chip.setTypeface(null, Typeface.BOLD)
                } else {
                    chip.background = roundedBg(cardColor(), 999, themeDividerColor())
                    chip.setTextColor(primaryTextColor())
                }
                chip.layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { setMargins(dp(2), dp(3), dp(2), dp(3)) }
                chip.setOnClickListener {
                    applyAdvanceList(
                        if (selected) selectedAdvance - minutes else selectedAdvance + minutes
                    )
                }
                chipRow.addView(chip)
            }
            // 不足 4 个时补空位，保持 chip 等宽
            repeat(4 - rowValues.size) {
                val spacer = View(this)
                spacer.layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { setMargins(dp(2), dp(3), dp(2), dp(3)) }
                chipRow.addView(spacer)
            }
            advanceDetail.addView(chipRow)
        }

        // 自定义提前分钟：输入任意 1..180，添加为一档
        val customRow = LinearLayout(this)
        customRow.orientation = LinearLayout.HORIZONTAL
        customRow.gravity = Gravity.CENTER_VERTICAL
        val customInput = EditText(this)
        styleEdit(customInput)
        customInput.hint = "自定义分钟（1-${MAX_ADVANCE_MINUTES}）"
        customInput.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        customInput.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { setMargins(0, dp(6), dp(4), dp(6)) }
        customRow.addView(customInput)
        val customAdd = Button(this)
        styleButton(customAdd)
        customAdd.text = "添加"
        customAdd.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(dp(4), dp(6), 0, dp(6)) }
        customAdd.setOnClickListener {
            val minutes = customInput.text.toString().trim().toIntOrNull()
            if (minutes == null || minutes !in 1..MAX_ADVANCE_MINUTES) {
                statusView?.text = "请输入 1-${MAX_ADVANCE_MINUTES} 之间的分钟数"
            } else {
                applyAdvanceList(selectedAdvance + minutes)
            }
        }
        customRow.addView(customAdd)
        advanceDetail.addView(customRow)

        // 到点提醒：上班 / 下班 / 休息
        val onStart = makeSwitch(card, "上班提醒（提前+到点）", range.remindOnStart)
        onStart.setOnCheckedChangeListener { _, checked ->
            updateRange(index, rebuild = false) {
                it.copy(remindOnStart = checked, remindWorkStart = checked)
            }
        }
        val onEnd = makeSwitch(card, "下班提醒（提前+到点）", range.remindOnEnd)
        onEnd.setOnCheckedChangeListener { _, checked ->
            updateRange(index, rebuild = false) {
                it.copy(remindOnEnd = checked, remindWorkEnd = checked)
            }
        }
        val onBreak = makeSwitch(
            card, "休息提醒（开始与结束）", range.remindBreakStart || range.remindBreakEnd
        )
        onBreak.setOnCheckedChangeListener { _, checked ->
            updateRange(index, rebuild = false) {
                it.copy(remindBreakStart = checked, remindBreakEnd = checked)
            }
        }

        // 自定义休息时间（默认用相邻时段间隙）
        val customBreak = makeSwitch(card, "自定义休息时间", range.hasCustomBreak)
        customBreak.setOnCheckedChangeListener { _, checked ->
            updateRange(index) {
                if (checked) it.copy(breakStartMinuteOfDay = 12 * 60, breakEndMinuteOfDay = 13 * 60 + 30)
                else it.copy(breakStartMinuteOfDay = -1, breakEndMinuteOfDay = -1)
            }
        }
        if (range.hasCustomBreak) {
            val breakRow = LinearLayout(this)
            breakRow.orientation = LinearLayout.HORIZONTAL
            breakRow.addView(timeButton(
                "休息开始",
                range.breakStartMinuteOfDay / 60, range.breakStartMinuteOfDay % 60
            ) { h, m -> updateRange(index) { it.copy(breakStartMinuteOfDay = h * 60 + m) } })
            breakRow.addView(timeButton(
                "休息结束",
                range.breakEndMinuteOfDay / 60, range.breakEndMinuteOfDay % 60
            ) { h, m -> updateRange(index) { it.copy(breakEndMinuteOfDay = h * 60 + m) } })
            card.addView(breakRow)
        }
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
        val switch: Switch,
        val refresh: () -> Unit
    )

    /** 一页「音频」区的刷新入口。 */
    class AudioSectionView(val refresh: () -> Unit)

    /** 铃声归属：语音播报与上下班提醒各自储存，界面实现共用同一套。 */
    enum class ChimeScope(val label: String) {
        CLOCK("语音播报"),
        OFFWORK("上下班提醒")
    }

    /** 读取某一页的提示音状态（两页各自储存，互不影响）。 */
    private fun loadChimeState(scope: ChimeScope): ChimeSectionState = when (scope) {
        ChimeScope.CLOCK -> {
            val cur = Settings.extras(this)
            ChimeSectionState(
                enabled = cur.chimeSource != ChimeSource.SILENT,
                source = cur.chimeSource,
                uri = cur.chimeUri,
                label = cur.chimeLabel
            )
        }
        ChimeScope.OFFWORK -> {
            val off = OffWorkSettingsStorage.load(this)
            ChimeSectionState(
                enabled = off.chimeEnabled && off.chimeSource != ChimeSource.SILENT,
                source = off.chimeSource,
                uri = off.chimeUri,
                label = off.chimeLabel
            )
        }
    }

    /** 保存某一页的提示音：只写该页存储，另一页保持不变。 */
    private fun saveChimeState(scope: ChimeScope, state: ChimeSectionState) {
        val source = Extras.resolveChimeSource(state.enabled, state.source)
        when (scope) {
            ChimeScope.CLOCK -> {
                val cur = Settings.extras(this)
                Settings.saveExtras(
                    this,
                    cur.copy(chimeSource = source, chimeUri = state.uri, chimeLabel = state.label)
                )
            }
            ChimeScope.OFFWORK -> {
                val off = OffWorkSettingsStorage.load(this)
                OffWorkSettingsStorage.save(
                    this,
                    off.copy(
                        chimeEnabled = state.enabled,
                        chimeSource = source,
                        chimeUri = state.uri,
                        chimeLabel = state.label
                    )
                )
            }
        }
        refreshAudioSections()
        notifyServiceReload()
    }

    /** 保存全局播报方式：两处存储一起写，两页界面一起刷新。 */
    private fun saveDevicePolicy(policy: DevicePolicy) {
        val cur = Settings.extras(this)
        Settings.saveExtras(this, cur.copy(devicePolicy = policy))
        val off = OffWorkSettingsStorage.load(this)
        OffWorkSettingsStorage.save(this, off.copy(devicePolicy = policy))
        refreshAudioSections()
        onSettingChanged()
    }

    /**
     * 对齐旧版本遗留的播报方式存量（全局一份，以报时存储为准）。
     * 铃声两页各自储存，不做同步。
     */
    private fun reconcileSharedAudioSettings() {
        try {
            val cur = Settings.extras(this)
            val off = OffWorkSettingsStorage.load(this)
            if (off.devicePolicy != cur.devicePolicy) {
                OffWorkSettingsStorage.save(this, off.copy(devicePolicy = cur.devicePolicy))
            }
        } catch (_: Throwable) {
            // 对齐失败不阻断界面，下次改动播报方式时仍会双写同步
        }
    }

    /** 刷新两页「音频」区（播报方式、当前输出、提示音状态）。 */
    private fun refreshAudioSections() {
        audioSections.forEach { it.refresh() }
    }

    /**
     * 构建一页的「音频」区：播报方式 + 提示音，默认折叠。
     *
     * 报时页与上下班页共用这一套实现；播报方式是全局一份，
     * 提示音（铃声）两页各自储存、互不影响。
     */
    private fun buildAudioSection(parent: LinearLayout, scope: ChimeScope) {
        val detail = LinearLayout(this)
        detail.orientation = LinearLayout.VERTICAL
        addDetailToggle(parent, detail, "音频", section = true)

        addLabel(detail, "播报方式", 15f)
        val deviceStatus = TextView(this)
        deviceStatus.textSize = 12f
        deviceStatus.setTextColor(secondaryTextColor())
        deviceStatus.setPadding(0, dp(2), 0, dp(4))
        detail.addView(deviceStatus)

        val policyValues = DevicePolicy.values()
        val spinner = Spinner(this).also { styleSpinner(it) }
        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, policyValues.map { it.label() }
        )
        spinner.setSelection(
            policyValues.indexOf(Settings.extras(this).devicePolicy).coerceAtLeast(0)
        )
        var suppressSelection = true
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSelection) { suppressSelection = false; return }
                saveDevicePolicy(policyValues[position])
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        detail.addView(spinner)

        val chimeView = buildChimeSection(
            parent = detail,
            load = { loadChimeState(scope) },
            save = { saveChimeState(scope, it) },
            title = "提示音",
            switchText = "播报前播放提示音",
            pickerTitle = "选择提示音",
            requestCode = when (scope) {
                ChimeScope.CLOCK -> REQUEST_PICK_CHIME_CLOCK
                ChimeScope.OFFWORK -> REQUEST_PICK_CHIME_OFFWORK
            }
        )

        fun refresh() {
            val cur = Settings.extras(this)
            deviceStatus.text = describeOutput(cur.devicePolicy)
            val target = policyValues.indexOf(cur.devicePolicy).coerceAtLeast(0)
            if (spinner.selectedItemPosition != target) {
                suppressSelection = true
                spinner.setSelection(target)
            }
            chimeView.refresh()
        }
        deviceStatus.text = describeOutput(Settings.extras(this).devicePolicy)
        audioSections.add(AudioSectionView { refresh() })
    }

    /**
     * 构建一套通用的「铃声」设置区块。
     *
     * 报时页与上下班提醒页共用同一实现；「当前：xxx」一行右侧是
     * 播放按钮，点按即试听，不再单独占一整行按钮。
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

        val toggle = makeSwitch(parent, switchText, load().enabled)

        // 「当前：xxx」+ 右侧播放按钮
        val statusRow = LinearLayout(this)
        statusRow.orientation = LinearLayout.HORIZONTAL
        statusRow.gravity = Gravity.CENTER_VERTICAL
        statusRow.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(2), 0, dp(4)) }

        val status = TextView(this)
        status.textSize = 12f
        status.setTextColor(secondaryTextColor())
        status.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        )
        statusRow.addView(status)

        val play = Button(this)
        play.text = "▶︎"
        play.contentDescription = "试听铃声"
        play.isAllCaps = false
        play.textSize = 14f
        play.setTextColor(0xFFFFFFFF.toInt())
        play.background = roundedBg(accentColor(), 999)
        play.minWidth = dp(44)
        play.minHeight = dp(40)
        play.setPadding(0, 0, 0, 0)
        play.layoutParams = LinearLayout.LayoutParams(dp(44), dp(40)).apply {
            setMargins(dp(8), 0, 0, 0)
        }
        play.setOnClickListener {
            try {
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
            } catch (error: Throwable) {
                statusView?.text = "操作失败：${error.message ?: error.javaClass.simpleName}"
            }
        }
        statusRow.addView(play)
        parent.addView(statusRow)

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

        var suppressToggle = false
        fun refresh() {
            val state = load()
            status.text = "当前：" + describe(state)
            play.visibility = if (state.enabled) View.VISIBLE else View.GONE
            detail.visibility = if (state.enabled) View.VISIBLE else View.GONE
            if (toggle.isChecked != state.enabled) {
                suppressToggle = true
                toggle.isChecked = state.enabled
                suppressToggle = false
            }
        }

        // 选择铃声 / 恢复内置：并排两个半宽按钮
        val buttonRow = LinearLayout(this)
        buttonRow.orientation = LinearLayout.HORIZONTAL
        detail.addView(buttonRow)

        val pick = Button(this)
        styleButton(pick)
        pick.text = "选择铃声"
        pick.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { setMargins(0, dp(6), dp(4), dp(6)) }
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
        buttonRow.addView(pick)

        val restore = Button(this)
        styleButton(restore)
        restore.text = "恢复内置提示音"
        restore.layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { setMargins(dp(4), dp(6), 0, dp(6)) }
        restore.setOnClickListener {
            try {
                val state = load()
                save(state.copy(source = ChimeSource.DEFAULT, uri = "", label = ""))
                refresh()
            } catch (error: Throwable) {
                statusView?.text = "操作失败：${error.message ?: error.javaClass.simpleName}"
            }
        }
        buttonRow.addView(restore)

        toggle.setOnCheckedChangeListener { _, checked ->
            if (suppressToggle) return@setOnCheckedChangeListener
            val state = load()
            save(state.copy(enabled = checked))
            refresh()
        }

        refresh()
        return ChimeSectionView(detail, status, toggle) { refresh() }
    }

    /** 主题分隔线颜色：深色模式下用白透明，浅色模式下用黑透明。 */
    private fun themeDividerColor(): Int {
        if (isBaochai()) {
            return if (isNight()) 0x55C9A24B.toInt() else 0x55C9A24B.toInt()
        }
        return try {
            val typed = obtainStyledAttributes(intArrayOf(R.color.divider))
            val value = typed.getColor(0, 0x22000000)
            typed.recycle()
            value
        } catch (_: Throwable) {
            0x22000000
        }
    }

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

    /** 输出设备变化时刷新两页「音频」区的当前输出显示。 */
    private fun refreshAllDeviceStatus() {
        refreshAudioSections()
    }

    /**
     * 生成「当前输出 + 按策略会发生什么」的说明文字。
     *
     * 报时页与上下班页共用同一套判定，避免两页显示不一致。
     */
    private fun describeOutput(policy: DevicePolicy): String {
        return try {
            val headset = OutputHelper.isHeadsetConnected(this)
            val actual = OutputHelper.currentOutputLabel(this)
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
     * 星期预设：每天 / 工作日 / 周末 / 自定义。
     * 多数人只需要预设，自定义才展开 7 个复选框。
     */
    private fun buildWeekdayPreset(
        parent: LinearLayout,
        checks: ArrayList<CheckBox>,
        initial: Set<Int>,
        statutoryWorkday: Boolean = false,
        onChange: (Set<Int>) -> Unit
    ) {
        val presets = listOf(
            "每天" to setOf(1, 2, 3, 4, 5, 6, 7),
            // 上下班页的工作日按法定节假日+调休判定，标签写明避免误解
            (if (statutoryWorkday) "工作日（法定）" else "工作日") to setOf(1, 2, 3, 4, 5),
            "周末" to setOf(6, 7)
        )
        val custom = LinearLayout(this)
        custom.orientation = LinearLayout.VERTICAL
        var suppress = true
        val spinner = Spinner(this).also { styleSpinner(it) }
        spinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            presets.map { it.first } + "自定义"
        )
        val initialIndex = presets.indexOfFirst { it.second == initial }
            .let { if (it >= 0) it else presets.size }
        spinner.setSelection(initialIndex)
        custom.visibility = if (initialIndex == presets.size) View.VISIBLE else View.GONE
        parent.addView(spinner)
        parent.addView(custom)

        val dayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        var index = 0
        while (index < dayNames.size) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            var column = 0
            while (column < 4 && index < dayNames.size) {
                val day = index + 1
                val check = CheckBox(this).also { styleCheck(it) }
                check.text = dayNames[index]
                check.isChecked = day in initial
                check.setOnCheckedChangeListener { view, checked ->
                    if (suppress) return@setOnCheckedChangeListener
                    val selected = checks.mapIndexedNotNull { i, c ->
                        if (c.isChecked) i + 1 else null
                    }.toSet()
                    if (selected.isEmpty()) {
                        suppress = true
                        (view as CheckBox).isChecked = true
                        suppress = false
                        statusView?.text = "至少要选一天"
                        return@setOnCheckedChangeListener
                    }
                    onChange(selected)
                }
                checks.add(check)
                row.addView(check, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                index++
                column++
            }
            custom.addView(row)
        }

        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                custom.visibility = if (position == presets.size) View.VISIBLE else View.GONE
                if (suppress) return
                if (position < presets.size) {
                    val days = presets[position].second
                    suppress = true
                    checks.forEachIndexed { i, c -> c.isChecked = (i + 1) in days }
                    suppress = false
                    onChange(days)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        suppress = false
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
    /** 让常驻通知按当前图标变体刷新（不重置排程）；报时未开启时无通知可刷。 */
    private fun refreshNotificationIcon() {
        try {
            if (Settings.enabled(this)) {
                startService(
                    Intent(this, ClockService::class.java)
                        .setAction(ClockService.REFRESH_NOTIFICATION)
                )
            }
        } catch (_: Throwable) {
            // 通知下次更新时也会同步，不阻断界面
        }
    }

    /**
     * 界面主题选择：默认深墨 / 宝钗·蘅芜，点选立即切换并重绘界面。
     * 宝钗主题配色：蜜合雪底、雪洞白卡、玫瑰紫强调、金锁金描边，
     * 夜里转青纱帐。取「艳冠群芳，任是无情也动人」的克制艳色。
     */
    private fun buildThemeSection(root: LinearLayout) {
        val detail = LinearLayout(this)
        detail.orientation = LinearLayout.VERTICAL
        addDetailToggle(root, detail, "界面主题 · ${uiTheme().label}", section = true)
        addLabel(
            detail,
            "宝钗·蘅芜：蜜合、玫瑰紫与金锁金，雪洞般素净；内置提示音换红楼梦风格古筝琶音，播报换温婉女声。切换后界面立即重绘。",
            13f
        )
        val radios = ArrayList<RadioButton>()
        UiTheme.values().forEach { theme ->
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.background = roundedBg(cardColor(), 16, themeDividerColor())
            row.setPadding(dp(12), dp(10), dp(12), dp(10))
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(4)) }

            // 色卡预览：底色 + 强调色两块
            val swatchBg = View(this)
            swatchBg.background = roundedBg(
                when (theme) {
                    UiTheme.DEFAULT -> if (isNight()) 0xFF0F1115.toInt() else 0xFFF5F6F8.toInt()
                    UiTheme.BAOCHAI -> if (isNight()) 0xFF141C19.toInt() else 0xFFF5EFE3.toInt()
                }, 8, themeDividerColor()
            )
            swatchBg.layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            row.addView(swatchBg)
            val swatchAccent = View(this)
            swatchAccent.background = roundedBg(
                when (theme) {
                    UiTheme.DEFAULT -> 0xFF3B82F6.toInt()
                    UiTheme.BAOCHAI -> if (isNight()) 0xFFB87A9B.toInt() else 0xFF8E5578.toInt()
                }, 8
            )
            swatchAccent.layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                setMargins(dp(6), 0, 0, 0)
            }
            row.addView(swatchAccent)

            val radio = RadioButton(this)
            radio.buttonTintList = ColorStateList.valueOf(accentColor())
            radio.textSize = 15f
            radio.setTextColor(primaryTextColor())
            radio.text = theme.label
            radio.isChecked = theme == uiTheme()
            radio.setPadding(dp(12), 0, 0, 0)
            radios.add(radio)
            row.addView(radio)

            val select = {
                if (theme != uiTheme()) {
                    getSharedPreferences("ui_theme", MODE_PRIVATE)
                        .edit().putString("theme", theme.key).apply()
                    recreate()
                } else {
                    radios.forEach { it.isChecked = it === radio }
                }
            }
            row.setOnClickListener { select() }
            radio.setOnClickListener { select() }
            detail.addView(row)
        }
    }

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
                        refreshNotificationIcon()
                        statusView?.text =
                            "桌面与通知图标已切换为「${variant.label}」。" +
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
        return BroadcastText.buildBroadcast(now, extras, weatherSentence, termSentence)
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
            if (isBaochai()) {
                styleButton(startButton)
                startButton.tag = "primary"  // 时段按钮不配图标，时间看得清
                startButton.setPadding(dp(8), dp(10), dp(8), dp(10))
                startButton.textSize = 17f
            }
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
            divider.setTextColor(secondaryTextColor())
            divider.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            row.addView(divider)

            val endButton = Button(this)
            endButton.text = Schedule.clock(slot.end)
            if (isBaochai()) {
                styleButton(endButton)
                endButton.tag = "primary"
                endButton.setPadding(dp(8), dp(10), dp(8), dp(10))
                endButton.textSize = 17f
            }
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
            if (isBaochai()) {
                styleButton(deleteButton)
                // styleButton 默认整行宽，行内必须改回包裹，否则挤没时间
                deleteButton.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(dp(6), dp(6), 0, dp(6)) }
                deleteButton.setPadding(dp(12), dp(10), dp(12), dp(10))
            }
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
        val (modeValue, intervalValue) = frequencyOptions
            .getOrElse(frequencySpinner?.selectedItemPosition ?: 3) { frequencyOptions[3] }.second
        return Schedule(selected, ArrayList(slots), modeValue, intervalValue)
    }

    private fun readSchedule(): Schedule? = readScheduleForSave()

    private fun showStatus(message: String) {
        val schedule = readScheduleForSave() ?: Settings.load(this)
        val now = ZonedDateTime.now()
        val next = if (Settings.enabled(this)) ClockAlarms.next(this) else schedule.next(now, now)
        val formatted = next?.format(DateTimeFormatter.ofPattern("M月d日 HH:mm")) ?: "没有可用时间"
        val frequencyLabel = frequencyOptions[frequencyIndexOf(schedule.mode, schedule.interval)].first
        statusView?.text = "$message\n$frequencyLabel\n下一次计划：$formatted"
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
        }
        chime().play(extras) {
            mainHandler.post {
                chime().setProgressCallback(null)
                val now = ZonedDateTime.now()
                previewTracker.clear()
                val id = previewTracker.begin(SpeechRecord(now, text, source))
                ThemeSettings.applyVoice(this@MainActivity, tts)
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
        private const val REQUEST_PICK_CHIME_CLOCK = 21
        private const val REQUEST_PICK_CHIME_OFFWORK = 22
    }
}
