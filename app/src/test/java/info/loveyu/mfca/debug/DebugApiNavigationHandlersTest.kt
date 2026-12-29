package info.loveyu.mfca.debug

import info.loveyu.mfca.m2m.ui.M2mRuntimeDetailActivity
import info.loveyu.mfca.ui.main.BottomTab
import info.loveyu.mfca.ui.main.MainActivity
import info.loveyu.mfca.ui.notification.NotifyDetailActivity
import info.loveyu.mfca.ui.settings.SettingsActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DebugApiNavigationHandlersTest {

    @Test
    fun findPageSpec_matchesKeyAliasAndClassNames() {
        assertEquals(
            NotifyDetailActivity::class.java,
            DebugApiPageRegistry.findPageSpec("notify-detail")?.activityClass,
        )
        assertEquals(
            MainActivity::class.java,
            DebugApiPageRegistry.findPageSpec("home")?.activityClass,
        )
        assertEquals(
            SettingsActivity::class.java,
            DebugApiPageRegistry.findPageSpec("SettingsActivity")?.activityClass,
        )
        assertEquals(
            SettingsActivity::class.java,
            DebugApiPageRegistry.findPageSpec(SettingsActivity::class.java.name)?.activityClass,
        )
        assertNull(DebugApiPageRegistry.findPageSpec("non-existent-page"))
    }

    @Test
    fun pageSpecs_haveUniqueKeys() {
        val keys = DebugApiPageRegistry.PAGE_SPECS.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        assertNotNull(DebugApiPageRegistry.findPageSpec("tools"))
        assertNotNull(DebugApiPageRegistry.findPageSpec("m2m-runtime"))
    }

    @Test
    fun mainTabAndM2mRuntimeTab_parseSupportedNamesAndRejectInvalid() {
        assertEquals(BottomTab.HOME, MainActivity.parseTab("home"))
        assertEquals(BottomTab.NOTIFY_HISTORY, MainActivity.parseTab("notify"))
        assertEquals(BottomTab.CLIPBOARD_HISTORY, MainActivity.parseTab("clipboard"))
        assertEquals(BottomTab.VPN, MainActivity.parseTab("m2m"))
        assertNull(MainActivity.parseTab("unknown"))

        assertEquals(0, M2mRuntimeDetailActivity.parseTabIndex("proxies"))
        assertEquals(1, M2mRuntimeDetailActivity.parseTabIndex("provider"))
        assertEquals(2, M2mRuntimeDetailActivity.parseTabIndex("connections"))
        assertEquals(3, M2mRuntimeDetailActivity.parseTabIndex("dns"))
        assertEquals(2, M2mRuntimeDetailActivity.parseTabIndex("2"))
        assertNull(M2mRuntimeDetailActivity.parseTabIndex("9"))
    }
}
