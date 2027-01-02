package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryNativeCredentials
import cn.liuguang.cinema.ui.FollowReloadTracker
import cn.liuguang.cinema.ui.RailGestureTracker
import cn.liuguang.cinema.ui.coverFlightScales
import com.github.catvod.utils.Local
import com.github.catvod.utils.Prefers
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Stage4RegressionTest {
    @Test fun filterCredentialsOnlyKeepsNullDeletionsSoColdRestoreDoesNotResurrectCookies() {
        val localMirrorKey = "local.cookie." + "a".repeat(64) + ".cookie_token"
        val priorVault = JSONObject()
            .put("prefs", JSONObject().put("pan", JSONObject()
                .put("cookie_jar.quark.cn", "puus=stale_cookie_value")
                .put(localMirrorKey, "cookie=stale_local_value")
                .put("theme", "dark")))
            .put("files", JSONObject()
                .put("files/quark_cookie.txt", "qk=stale_file_cookie")
                .put("cache/noise.bin", "keep"))
            .toString()

        val edits = DirectoryNativeCredentials.Edits().apply {
            recordPref("pan", false, "cookie_jar.quark.cn", null)
            recordPref("pan", false, localMirrorKey, null)
            recordPref("pan", false, "theme", null)
            recordPref("pan", false, "last_check", null)
            recordFile("files/quark_cookie.txt", null)
            recordFile("cache/noise.bin", null)
        }
        val filteredRaw = DirectoryNativeCredentials.filterCredentialsOnly(edits.changes()!!)
        assertNotNull(filteredRaw)
        val filtered = JSONObject(filteredRaw!!)
        val prefRow = filtered.getJSONObject("prefs").getJSONArray("pan")
        assertFalse(prefRow.getBoolean(0))
        val prefChanges = prefRow.getJSONObject(1)
        assertTrue(prefChanges.isNull("cookie_jar.quark.cn"))
        assertTrue(prefChanges.isNull(localMirrorKey))
        assertFalse(prefChanges.has("theme"))
        assertFalse(prefChanges.has("last_check"))
        val fileChanges = filtered.getJSONObject("files")
        assertTrue(fileChanges.isNull("files/quark_cookie.txt"))
        assertFalse(fileChanges.has("cache/noise.bin"))

        val merged = JSONObject(DirectoryNativeCredentials.merge(priorVault, filteredRaw))
        val mergedPan = merged.getJSONObject("prefs").optJSONObject("pan")
        assertTrue(mergedPan == null || !mergedPan.has("cookie_jar.quark.cn"))
        assertTrue(mergedPan == null || !mergedPan.has(localMirrorKey))
        assertFalse(merged.getJSONObject("files").has("files/quark_cookie.txt"))
        assertEquals("keep", merged.getJSONObject("files").optString("cache/noise.bin"))
        // Non-deletion noise-only delta still returns null.
        val noiseOnly = JSONObject().put("prefs", JSONObject().put("pan",
            JSONArray().put(false).put(JSONObject().put("last_check", JSONObject.NULL)))).toString()
        assertNull(DirectoryNativeCredentials.filterCredentialsOnly(noiseOnly))
    }

    @Test fun localMirrorsUseFullScopeSiteHashesAndDeletesNeverResurrect() {
        try {
            Local.clearAll()
            val l1 = Local("a b")
            val l2 = Local("ab")
            l1.set("cookie", "__puus=scope_site_one")
            l2.set("cookie", "__puus=scope_site_two")
            Local.clearInMemory()
            assertEquals("__puus=scope_site_one", Local("a b").get("cookie"))
            assertEquals("__puus=scope_site_two", Local("ab").get("cookie"))

            // Instance clear() removes persisted mirror of this site only.
            l1.clear()
            Local.clearInMemory()
            assertNull(Local("a b").get("cookie"))
            assertEquals("__puus=scope_site_two", Local("ab").get("cookie"))

            // 115/123 word-boundary keys: count/cache keys never mirrored or rehydrated.
            val l3 = Local("115123-site")
            l3.set("115_count", "42")
            l3.set("count123", "7")
            l3.set("123_total", "99")
            l3.set("115_cookie", "bc=115_cookie_value")
            Local.clearInMemory()
            assertNull(l3.get("115_count"))
            assertNull(l3.get("count123"))
            assertNull(l3.get("123_total"))
            assertEquals("bc=115_cookie_value", l3.get("115_cookie"))

            // clearAll() wipes in-memory state AND the scope's persisted mirrors.
            l3.delete("115_cookie")
            l2.set("cookie", "__puus=before_clear_all")
            Local.clearAll()
            assertNull(Local("ab").get("cookie"))
            assertNull(Local("115123-site").get("115_cookie"))
        } finally {
            Local.clearAll()
            Prefers.clear()
        }
    }

    @Test fun followConflatedChannelAndLatestForceSeqNeverDropForcedSeek() = runBlocking {
        withTimeout(5_000) {
            val channel = Channel<String>(Channel.CONFLATED)
            val forceSeq = AtomicLong(0L)
            val tracker = FollowReloadTracker()

            // Initial resume forced tick -> collector processes it.
            forceSeq.incrementAndGet()
            channel.trySend("resume")
            val firstSeq = forceSeq.get()
            assertTrue(tracker.onCollect(1_000L, firstSeq) { it -> it / 5_000L })
            // Same slot, same forceSeq routine ticks coalesce to no reload.
            assertFalse(tracker.onCollect(1_200L, forceSeq.get()) { it -> it / 5_000L })

            // Simulate network stall: 200 ticks + a seek arrive; channel never backs up 64+ items,
            // and forceSeq read at collection reflects the seek even if last signal was "tick".
            repeat(200) { channel.trySend("tick") }
            forceSeq.incrementAndGet() // seek to 42_000ms
            channel.trySend("seek")
            repeat(200) { channel.trySend("tick") } // one conflated slot still holds just a signal
            var drained = 0
            while (channel.tryReceive().isSuccess) drained++
            assertTrue("conflated channel must not backlog routine ticks (drained=$drained)", drained <= 1)
            assertTrue(tracker.onCollect(42_000L, forceSeq.get()) { it -> it / 5_000L })

            // A seek within the same 5s slot still forces reload via latest atomic forceSeq.
            forceSeq.incrementAndGet()
            channel.trySend("tick")
            channel.receive()
            assertTrue(tracker.onCollect(42_500L, forceSeq.get()) { it -> it / 5_000L })
            Unit
        }
    }

    @Test fun sliderExternalKeyboardOrTalkBackChangeRecoversAfterTouchCancel() {
        val rail = RailGestureTracker()
        rail.onDown()
        assertTrue(rail.onValueChange())
        assertTrue(rail.onCancel())
        assertTrue(rail.cancelled)
        assertFalse("cancel alone must not commit", rail.shouldCommitOnFinish())

        // Keyboard / D-pad / TalkBack external change when pointer is up (!down).
        assertTrue(rail.onValueChange())
        assertFalse(rail.cancelled)
        assertTrue(rail.shouldCommitOnFinish())

        // Subsequent real touch drag is unaffected.
        rail.onDown()
        assertTrue(rail.onValueChange())
        assertFalse(rail.shouldCommitOnFinish())
        assertTrue(rail.onUp())
        assertTrue(rail.shouldCommitOnFinish())
    }

    @Test fun coverFlightInnerArtworkKeepsUniformScaleAndCoversMorphedClipBox() {
        val targetW = 200f
        val targetH = 300f
        val rects = listOf(80f to 120f, 200f to 300f, 400f to 225f, 640f to 200f, 300f to 520f)
        for ((fromW, fromH) in rects) {
            for ((toW, toH) in rects) {
                for (p in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                    val w = fromW + (toW - fromW) * p
                    val h = fromH + (toH - fromH) * p
                    val s = coverFlightScales(w, h, targetW, targetH)
                    val netX = s.innerX * s.outerX
                    val netY = s.innerY * s.outerY
                    assertEquals(netX, netY, 1e-4f)
                    val drawnW = targetW * netX
                    val drawnH = targetH * netY
                    assertTrue("content width covers clip width", drawnW >= w - 1e-2f)
                    assertTrue("content height covers clip height", drawnH >= h - 1e-2f)
                    assertEquals(targetW / targetH, drawnW / drawnH, 1e-4f)
                }
            }
        }
    }
}
