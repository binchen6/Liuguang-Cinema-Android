package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryNativeCredentials
import cn.liuguang.cinema.data.ChoiceRecord
import cn.liuguang.cinema.data.LinkedChoices
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.SiteAccounts
import cn.liuguang.cinema.data.WorkChoices
import cn.liuguang.cinema.testutil.PropertyTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AuthPersistencePropertyTest {
    @Test fun nativeCredentialMergeIsIdempotentAndRespectsSizeBounds() {
        val key = PropertyTest.Gens.oneOf("token_a", "cookie_b", "setting_c")
        val value = PropertyTest.Gens.string("abcXYZ0123_-=;", minLen = 1, maxLen = 64)
        PropertyTest.forAll(key, value, label = "native-creds-merge-idempotent") { k, v ->
            val delta = JSONObject()
                .put("prefs", JSONObject().put("ns", org.json.JSONArray().put(false).put(JSONObject().put(k, v))))
                .toString()
            val once = DirectoryNativeCredentials.merge("{}", delta)
            val twice = DirectoryNativeCredentials.merge(once, delta)
            assertEquals(once, twice)
            assertTrue(once.length <= DirectoryNativeCredentials.MAX_TOTAL)
        }
    }

    @Test fun workChoicesApplyHasDeterministicTieBreakOnEqualTimestamps() {
        val id = LinkedChoices.ORDER + "a".repeat(64)
        val v1 = PropertyTest.Gens.oneOf("""{"r":true}""", """{"r":false}""", LinkedChoices.RESET)
        val v2 = PropertyTest.Gens.oneOf("""{"r":true}""", """{"r":false}""", LinkedChoices.RESET)
        val ts = PropertyTest.Gens.long(1L, 1_000_000L)
        PropertyTest.forAll(v1, v2, ts, label = "work-choices-crdt-commutative") { a, b, t ->
            val r1 = ChoiceRecord(a, t)
            val r2 = ChoiceRecord(b, t)
            val c1 = WorkChoices(ChoiceRecord.ORDERS).apply { apply(id, r1); apply(id, r2) }
            val c2 = WorkChoices(ChoiceRecord.ORDERS).apply { apply(id, r2); apply(id, r1) }
            assertEquals(c1.snapshot()[id]?.value, c2.snapshot()[id]?.value)
        }
    }

    @Test fun siteAccountsCookieValidationRespects8192Cap() {
        val len = PropertyTest.Gens.int(1, 8300)
        PropertyTest.forAll(len, trials = 120, label = "site-accounts-cookie-limit") { n ->
            val cookie = "BDUSS=" + "a".repeat(n)
            val ok = SiteAccounts.valid(LoginSite.BAIDU, cookie)
            assertEquals(cookie.length <= 8192, ok)
        }
    }

    @Test fun biliCookieValidationAndCandidateEnforce4096Ceiling() {
        val len = PropertyTest.Gens.int(1, 8300)
        PropertyTest.forAll(len, trials = 120, label = "bili-cookie-4096-ceiling") { n ->
            val cookie = "SESSDATA=" + "a".repeat(n)
            val ok = SiteAccounts.valid(LoginSite.BILI, cookie)
            assertEquals(cookie.length <= 4096, ok)
            if (cookie.length > 4096) {
                assertNull(SiteAccounts.candidate(LoginSite.BILI, cookie, ""))
            }
        }
    }

    @Test fun mergeDeltasMatchesSequentialMergeAcrossRandomUpdates() {
        val kPair = PropertyTest.Gens.oneOf(
            "token_a" to "token_a",
            "token_a" to "cookie_b",
            "cookie_b" to "setting_d",
            "setting_c" to "setting_d"
        )
        val v1 = PropertyTest.Gens.string("abc012=", minLen = 1, maxLen = 16)
        val clear2 = PropertyTest.Gens.oneOf(true, false)
        PropertyTest.forAll(kPair, v1, clear2, label = "native-creds-merge-deltas") { (a, b), val1, clr2 ->
            val d1 = JSONObject()
                .put("prefs", JSONObject().put("ns", org.json.JSONArray().put(false).put(JSONObject().put(a, val1))))
                .toString()
            val d2 = JSONObject()
                .put("prefs", JSONObject().put("ns", org.json.JSONArray().put(clr2).put(JSONObject().put(b, "second"))))
                .toString()
            val seq = DirectoryNativeCredentials.merge(DirectoryNativeCredentials.merge("{}", d1), d2)
            val combined = DirectoryNativeCredentials.merge("{}", DirectoryNativeCredentials.mergeDeltas(d1, d2))
            assertEquals(JSONObject(seq).toString(), JSONObject(combined).toString())
        }
    }
}
