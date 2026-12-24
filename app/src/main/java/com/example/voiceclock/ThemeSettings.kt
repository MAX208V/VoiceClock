package com.example.voiceclock

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * 界面主题的共享判定与主题语音。
 *
 * 宝钗·蘅芜主题不只是配色：内置提示音换成红楼梦风格的古筝琶音
 * （见 ChimePlayer），播报语音换成温婉女声——优先选系统 TTS 的
 * 中文女声，并放慢语速、略升音调。切回默认主题则恢复原声。
 */
object ThemeSettings {

    fun isBaochai(context: Context): Boolean =
        context.getSharedPreferences("ui_theme", Context.MODE_PRIVATE)
            .getString("theme", null) == "baochai"

    /**
     * 按当前主题调整 TTS 音色。每次播报前调用，主题切换后立即生效，
     * 不必等服务重启。找不到女声时只调语速/音调，不报错。
     */
    fun applyVoice(context: Context, tts: TextToSpeech?) {
        val engine = tts ?: return
        try {
            if (isBaochai(context)) {
                pickFemaleChineseVoice(engine)?.let { engine.voice = it }
                engine.setPitch(1.12f)
                engine.setSpeechRate(0.92f)
            } else {
                engine.setPitch(1.0f)
                engine.setSpeechRate(1.0f)
            }
        } catch (_: Throwable) {
            // 音色调整失败不影响播报本身
        }
    }

    /** 在系统 TTS 的中文语音里挑女声（按名称特征识别），没有则返回 null。 */
    private fun pickFemaleChineseVoice(engine: TextToSpeech) =
        try {
            engine.voices
                ?.filter { it.locale?.language == Locale.CHINESE.language }
                ?.firstOrNull { voice ->
                    val name = voice.name.lowercase()
                    listOf(
                        "female", "woman", "xiaoyan", "xiaoxiao", "xiaoyi",
                        "xiaobei", "xiaohan", "xiaomo", "tingting", "mei",
                        "yao", "hui", "-f-", "_f_", "f00", "f01"
                    ).any { it in name }
                }
        } catch (_: Throwable) {
            null
        }
}
