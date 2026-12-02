package mby.selfpush.share

import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectShareTargetsTest {
    private val session = Session("https://example.test", "phone", "Phone", "user")
    private val devices = listOf(AccountDevice("browser", "Browser"))

    @Test
    fun colorChoicesAreDistinctAndUnknownColorsUseEmerald() {
        assertEquals(9, ShareTargetColor.entries.size)
        assertEquals(9, ShareTargetColor.entries.map { it.id }.toSet().size)
        assertEquals(9, ShareTargetColor.entries.map { it.background }.toSet().size)
        assertTrue(ShareTargetColor.entries.all { ShareTargetColor.fromId(it.id) == it })
        assertEquals(ShareTargetColor.EMERALD, ShareTargetColor.fromId(null))
        assertEquals(ShareTargetColor.EMERALD, ShareTargetColor.fromId("unknown"))
    }

    @Test
    fun resolvesAllAndRenamedDevice() {
        assertEquals(SendTarget.AllDevices, resolveTarget(targetId(session, SendTarget.AllDevices), session, devices))
        val shortcut = targetId(session, SendTarget.Device("browser", "Old name"))
        assertEquals(SendTarget.Device("browser", "Browser"), resolveTarget(shortcut, session, devices))
    }

    @Test
    fun rejectsRemovedUnknownAndOtherEnrollmentTargets() {
        val shortcut = targetId(session, SendTarget.Device("browser", "Browser"))
        assertNull(resolveTarget(shortcut, session, emptyList()))
        assertNull(resolveTarget("unknown", session, devices))
        assertNull(resolveTarget(shortcut, session.copy(deviceId = "new-phone"), devices))
        assertNull(resolveTarget(shortcut, session.copy(server = "https://other.test"), devices))
        assertNotEquals(targetId(session, SendTarget.AllDevices), shortcut)
    }
}
