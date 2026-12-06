package mby.selfpush.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorTest {
    private val own = "mby.selfpush"
    private val on = MirrorSettings(sendEnabled = true, allowedPackages = setOf("com.example.chat"))

    private fun facts(
        pkg: String = "com.example.chat",
        ongoing: Boolean = false,
        summary: Boolean = false,
        silent: Boolean = false,
        visibility: Int = 1,
        isTest: Boolean = false,
        title: String? = "Alice",
        text: String? = "Hi",
        sensitive: Boolean = false,
    ) = NotificationFacts("0|$pkg|1|t|10", pkg, "Chat", title, text, 5L, ongoing, summary, silent, visibility, isTest, sensitive = sensitive)

    @Test
    fun onlyChosenAppsAreMirroredWhileSwitchedOn() {
        assertTrue(Mirror.accepts(on, facts(), own))
        assertFalse(Mirror.accepts(on.copy(sendEnabled = false), facts(), own))
        assertFalse(Mirror.accepts(on, facts(pkg = "com.example.other"), own))
    }

    @Test
    fun noiseAndSecretsAreSkipped() {
        assertFalse(Mirror.accepts(on, facts(ongoing = true), own))
        assertFalse(Mirror.accepts(on, facts(summary = true), own))
        assertFalse(Mirror.accepts(on, facts(silent = true), own))
        assertTrue(Mirror.accepts(on.copy(skipSilent = false), facts(silent = true), own))
        assertFalse(Mirror.accepts(on, facts(visibility = -1), own))
        assertFalse(Mirror.accepts(on, facts(sensitive = true), own))
        assertFalse(Mirror.accepts(on, facts(title = null, text = " "), own))
    }

    @Test
    fun selfpushMirrorsOnlyItsTestNotification() {
        val withOwn = on.copy(allowedPackages = setOf(own))
        assertFalse(Mirror.accepts(withOwn, facts(pkg = own), own))
        assertTrue(Mirror.accepts(on, facts(pkg = own, isTest = true), own))
    }

    @Test
    fun itemsAreBoundedAndCarryNoKey() {
        val item = Mirror.item(facts(text = "x".repeat(5000)))
        assertEquals(Mirror.MAX_TEXT, item.text!!.length)
        assertFalse(item.id.contains("example"))
        assertEquals(Mirror.id("0|com.example.chat|1|t|10"), item.id)
        assertTrue(Mirror.item(facts(visibility = 0)).private)
    }

    @Test
    fun actionsTravelOnlyWhenAllowedAndLeaveRoomForDismiss() {
        val buttons = (0..3).map { MirrorAction(it, "Button $it".padEnd(60, '!')) }
        val base = facts()
        val withButtons = NotificationFacts(
            base.key, base.packageName, base.appName, base.title, base.text, base.postedAtMillis,
            base.ongoing, base.groupSummary, base.silent, base.visibility, base.isTest, actions = buttons,
        )
        val off = Mirror.item(withButtons, allowActions = false)
        assertTrue(off.actions.isEmpty())
        assertFalse(off.dismiss)
        val on = Mirror.item(withButtons, allowActions = true)
        assertTrue(on.dismiss)
        assertEquals(listOf(0, 1), on.actions.map { it.index })
        assertEquals(Mirror.MAX_ACTION_TITLE, on.actions.first().title.length)
    }

    private fun item(n: Int, text: String = "text") = MirrorItem("id$n", "p", "App", "t$n", text, n.toLong())

    @Test
    fun largeChangesAreSplitAndSnapshotsShrinkToFit() {
        val many = MirrorPending(upserts = (1..40).associate { "id$it" to item(it, "y".repeat(2000)) })
        val batches = Mirror.batches(many, 100)
        assertTrue(batches.size > 1)
        assertEquals(40, batches.sumOf { it.upserts.size })
        assertEquals((100L until 100L + batches.size).toList(), batches.map { it.seq })
        batches.forEach { assertTrue(Mirror.encode(it).size <= Mirror.MAX_BATCH_BYTES) }

        val snapshot = Mirror.batches(many.copy(snapshot = true), 100).single()
        assertTrue(Mirror.encode(snapshot).size <= Mirror.MAX_BATCH_BYTES)
        // The newest notifications are the ones kept.
        assertEquals("t40", snapshot.upserts.first().title)
    }

    @Test
    fun batchesApplyInOrderAndSnapshotsRemoveTheRest() {
        var known = emptyMap<String, KnownItem>()
        fun apply(batch: MirrorBatch): List<MirrorChange> = Mirror.apply(known, batch, 1000).let { (k, c) -> known = k; c }

        assertEquals(listOf(MirrorChange.Show(item(1)), MirrorChange.Show(item(2))), apply(MirrorBatch(seq = 5, upserts = listOf(item(1), item(2)))))
        // Older or repeated batches change nothing.
        assertTrue(apply(MirrorBatch(seq = 4, removes = listOf("id1"))).isEmpty())
        assertTrue(apply(MirrorBatch(seq = 5, upserts = listOf(item(1)))).isEmpty())
        assertEquals(listOf(MirrorChange.Hide("id1")), apply(MirrorBatch(seq = 6, removes = listOf("id1"))))
        // An update that arrives after its removal stays removed.
        assertTrue(apply(MirrorBatch(seq = 5, upserts = listOf(item(1)))).isEmpty())
        assertEquals(
            listOf(MirrorChange.Hide("id2"), MirrorChange.Show(item(3))),
            apply(MirrorBatch(seq = 7, snapshot = true, upserts = listOf(item(3)))),
        )
    }

    @Test
    fun receiversForgetOldItems() {
        val (known, _) = Mirror.apply(emptyMap(), MirrorBatch(seq = 1, upserts = listOf(item(1))), 0)
        val (later, _) = Mirror.apply(known, MirrorBatch(seq = 2), Mirror.REMEMBER_SECONDS + 1)
        assertTrue(later.isEmpty())
    }
}
