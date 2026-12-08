package com.example.voiceclock

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * 输出设备与振动的共用工具。
 *
 * 定时报时与上下班提醒此前各自实现了一份「是否接耳机」「怎么振动」，
 * 容易改一处漏一处（曾出现只改一边导致行为不一致）。
 * 统一收敛到这里，两边都调用同一份逻辑。
 */
object OutputHelper {
    private const val TAG = "OutputHelper"

    /**
     * 当前媒体输出是否真的走耳机/蓝牙。
     *
     * 不能只看 GET_DEVICES_OUTPUTS 里是否存在蓝牙设备：
     * 系统只要存在已配对的 A2DP 设备（已关机但仍在列表、车机、手表等），
     * 该接口也会列出，导致误判成「有耳机」。
     */
    fun isHeadsetConnected(context: Context): Boolean {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return try {
            val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

            // 有线耳机：即插即路由，直接采信
            if (devices.any { isWiredType(it.type) }) return true

            // 蓝牙：必须是当前活动路由，而非仅「已配对」
            val a2dpOn = try {
                @Suppress("DEPRECATION")
                manager.isBluetoothA2dpOn
            } catch (_: Throwable) {
                false
            }
            if (a2dpOn) return true

            // 兜底：系统中完全没有内置扬声器（极少数设备）时按耳机处理
            !devices.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        } catch (error: Throwable) {
            Log.w(TAG, "检测耳机失败", error)
            false
        }
    }

    private fun isWiredType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET

    /** 获取振动器（兼容 Android 12+ 的 VibratorManager）。 */
    fun obtainVibrator(context: Context): Vibrator? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * 执行一次振动。
     *
     * 使用 USAGE_ALARM：勿扰模式下通知类振动会被静音，闹钟类则保留。
     * 接蓝牙耳机时系统常自动开启免打扰，这是曾出现「蓝牙下不振动」的原因。
     */
    fun vibrate(context: Context, mode: VibrateMode) {
        val device = obtainVibrator(context)
        if (device == null) {
            Log.w(TAG, "振动失败：vibrator 为空")
            return
        }
        if (!device.hasVibrator()) {
            Log.w(TAG, "振动失败：该设备没有振动马达")
            return
        }
        val amp = 255
        try {
            val effect = when (mode) {
                VibrateMode.SHORT -> VibrationEffect.createOneShot(500, amp)
                VibrateMode.LONG -> VibrationEffect.createOneShot(1500, amp)
                VibrateMode.DOUBLE -> VibrationEffect.createWaveform(longArrayOf(0, 300, 250, 300), -1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                device.vibrate(
                    effect,
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM)
                )
            } else {
                @Suppress("DEPRECATION")
                device.vibrate(effect)
            }
            Log.i(TAG, "已触发振动 mode=$mode")
        } catch (error: Throwable) {
            Log.w(TAG, "振动失败", error)
            try {
                @Suppress("DEPRECATION")
                device.vibrate(400)
            } catch (again: Throwable) {
                Log.w(TAG, "兜底振动也失败", again)
            }
        }
    }
}
