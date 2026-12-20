package com.example.voiceclock

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 校验桌面图标变体的当前项判定。
 *
 * 重点：
 * - 全新安装（全部 DEFAULT）时选中默认的深墨底；
 * - 切换后只有目标别名 ENABLED、其余 DISABLED；
 * - 异常状态（全部禁用）回退默认变体，避免无入口。
 */
class AppIconTest {

    private val default = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
    private val enabled = PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    private val disabled = PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    @Test fun freshInstallSelectsDefault() {
        val states = AppIcon.variants.map { default }
        assertEquals("dark", AppIcon.resolveCurrent(states).key)
    }

    @Test fun switchedVariantIsCurrent() {
        AppIcon.variants.forEachIndexed { index, variant ->
            val states = AppIcon.variants.mapIndexed { i, _ ->
                if (i == index) enabled else disabled
            }
            assertEquals(variant.key, AppIcon.resolveCurrent(states).key)
        }
    }

    @Test fun allDisabledFallsBackToDefault() {
        val states = AppIcon.variants.map { disabled }
        assertEquals("dark", AppIcon.resolveCurrent(states).key)
    }

    @Test fun savedVariantResolvesByKey() {
        AppIcon.variants.forEach { variant ->
            assertEquals(variant.key, AppIcon.resolveSaved(variant.key)?.key)
        }
        assertEquals(null, AppIcon.resolveSaved(null))
        assertEquals(null, AppIcon.resolveSaved("unknown"))
    }

    @Test fun notificationAccentDistinguishesVariants() {
        // 小图标剪影各变体相同，下拉通知靠强调色区分深墨/白底与两种透明底
        val byKey = AppIcon.variants.associateBy { it.key }
        assertTrue(
            byKey.getValue("dark").notificationColor !=
                byKey.getValue("light").notificationColor
        )
        assertTrue(
            byKey.getValue("transparent_ink").notificationColor !=
                byKey.getValue("transparent_light").notificationColor
        )
    }

    @Test fun variantsAreWellFormed() {
        assertEquals(4, AppIcon.variants.size)
        assertEquals(1, AppIcon.variants.count { it.isDefault })
        assertEquals(
            AppIcon.variants.size,
            AppIcon.variants.map { it.alias }.toSet().size
        )
        assertTrue(AppIcon.variants.any { it.key.startsWith("transparent") })
    }
}
