package com.example.voiceclock

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build

/**
 * 桌面图标变体切换。
 *
 * 实现方式：AndroidManifest 里为每个变体声明一个 activity-alias，
 * 全部指向 MainActivity，各自带不同的 icon/roundIcon；
 * 同一时刻只启用一个别名，桌面上就只出现一个图标。
 * 切换 = 启用目标别名 + 禁用其余别名（DONT_KILL_APP，不杀进程）。
 *
 * 注意：
 * - MainActivity 本体不再带 LAUNCHER 入口，入口只在别名上；
 *   服务/闹钟里显式 Intent(MainActivity) 不受影响。
 * - 从旧版本升级后，桌面旧快捷方式指向的组件已变更，
 *   个别启动器可能需要重新添加图标到桌面。
 * - 透明底变体的实际效果取决于启动器：
 *   部分启动器会给自适应图标自动垫白/黑底，透明不一定透得出壁纸。
 */
object AppIcon {

    /** 一个图标变体。[alias] 必须与 AndroidManifest 中的 activity-alias 名一致。 */
    data class Variant(
        val key: String,
        val label: String,
        val alias: String,
        val iconRes: Int,
        /** 通知小图标（标记剪影，透明底）。 */
        val notificationIconRes: Int,
        /** 通知强调色（Notification.setColor）。 */
        val notificationColor: Int,
        val isDefault: Boolean = false
    )

    val variants: List<Variant> = listOf(
        Variant(
            key = "dark",
            label = "深墨底",
            alias = ".MainActivityDarkIcon",
            iconRes = R.mipmap.ic_launcher,
            notificationIconRes = R.drawable.ic_notification_white,
            notificationColor = 0xFF101418.toInt(),
            isDefault = true
        ),
        Variant(
            key = "light",
            label = "白底",
            alias = ".MainActivityLightIcon",
            iconRes = R.mipmap.ic_launcher_light,
            notificationIconRes = R.drawable.ic_notification_ink,
            // 与深墨底区分：小图标剪影相同，下拉通知靠强调色+大图标辨认变体
            notificationColor = 0xFF3B82F6.toInt()
        ),
        Variant(
            key = "transparent_ink",
            label = "透明底 · 深色标记（适合浅色壁纸）",
            alias = ".MainActivityTransparentInkIcon",
            iconRes = R.mipmap.ic_launcher_transparent_ink,
            notificationIconRes = R.drawable.ic_notification_ink,
            notificationColor = 0xFF101418.toInt()
        ),
        Variant(
            key = "transparent_light",
            label = "透明底 · 白色标记（适合深色壁纸）",
            alias = ".MainActivityTransparentLightIcon",
            iconRes = R.mipmap.ic_launcher_transparent_light,
            notificationIconRes = R.drawable.ic_notification_white,
            notificationColor = 0xFF3B82F6.toInt()
        )
    )

    private const val PREFS = "app_icon"
    private const val KEY = "variant"

    /**
     * 根据各别名的组件启用状态判定当前变体（纯逻辑，便于单测）。
     *
     * [states] 与 [variants] 一一对应，取值为 PackageManager 的
     * COMPONENT_ENABLED_STATE_*。DEFAULT 状态按 Manifest 里的
     * android:enabled 判定：默认变体为启用，其余为禁用。
     * 没有任何变体处于启用状态时回退到默认变体。
     */
    fun resolveCurrent(states: List<Int>): Variant {
        variants.forEachIndexed { index, variant ->
            val state = states.getOrElse(index) { PackageManager.COMPONENT_ENABLED_STATE_DEFAULT }
            val effective = when (state) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
                else -> variant.isDefault
            }
            if (effective) return variant
        }
        return variants.first { it.isDefault }
    }

    /** 由保存的变体 key 解析变体（纯逻辑，便于单测）；未知 key 返回 null。 */
    fun resolveSaved(key: String?): Variant? = variants.firstOrNull { it.key == key }

    /**
     * 用户上次点选保存的变体。
     *
     * 通知图标优先用它：切换后立刻刷新通知时，组件启用状态在个别机型上
     * 可能还没同步到本进程，按组件状态判定会读到旧变体、通知看起来没变。
     */
    fun saved(context: Context): Variant? = try {
        resolveSaved(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        )
    } catch (_: Throwable) {
        null
    }

    /** 当前实际启用的图标变体（以系统组件状态为准，不只看本地记录）。 */
    fun current(context: Context): Variant {
        val pm = context.packageManager
        val states = variants.map { variant ->
            try {
                pm.getComponentEnabledSetting(component(context, variant))
            } catch (_: Throwable) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            }
        }
        return resolveCurrent(states)
    }

    /**
     * 切换到目标变体。先启用目标、再禁用其余，
     * 避免中间出现「桌面上一个入口都没有」的瞬间。
     * 返回是否成功；失败时不改本地记录。
     */
    fun apply(context: Context, target: Variant): Boolean {
        return try {
            val pm = context.packageManager
            pm.setComponentEnabledSetting(
                component(context, target),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
            variants.filter { it.key != target.key }.forEach { variant ->
                pm.setComponentEnabledSetting(
                    component(context, variant),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
            // 同步落盘：通知刷新与进程重启后都要立刻读到新变体
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, target.key).commit()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 把当前图标变体同步到通知上：
     * - 小图标：该变体的标记剪影（状态栏系统只取 alpha 染色，带底色会糊成方块）；
     * - 大图标：所选变体的完整图标（下拉通知里可见，深墨/白/透明底随之切换）；
     * - 强调色：随变体切换。
     * 大图标渲染失败时只保留小图标，不影响通知发出。
     */
    fun applyToNotification(context: Context, builder: Notification.Builder) {
        // 优先用用户点选保存的变体，避免组件状态未同步时通知仍是旧图标
        val variant = saved(context) ?: current(context)
        builder.setSmallIcon(variant.notificationIconRes)
        builder.setColor(variant.notificationColor)
        try {
            val drawable = context.getDrawable(variant.iconRes) ?: return
            val size = 192
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            builder.setLargeIcon(bitmap)
            // 展开态（BigText）默认隐藏大图标，显式设置后展开也能看到变体全图
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setBigLargeIcon(bitmap)
            }
        } catch (_: Throwable) {
            // 大图标只是锦上添花，失败不阻断通知
        }
    }

    private fun component(context: Context, variant: Variant): ComponentName =
        ComponentName(context.packageName, context.packageName + variant.alias)
}
