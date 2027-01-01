package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.X509Certificate

class PhoneSyncProtocolTest {
    private val pin = "a".repeat(64)

    @Test fun inviteIsStrictShortLivedAndRejectedByPcLinkParser() {
        val now = System.currentTimeMillis()
        val invite = PhoneSyncInvite.create("192.168.1.23", 45678, pin, name = "客厅 电视 (Android)", now = now)
        val uri = invite.uri()
        assertTrue(uri.length in 100..768)
        val parsed = PhoneSyncInvite.parse(uri, now)
        assertEquals(invite, parsed)
        assertTrue(invite.sas.matches(Regex("\\d{6}")))
        assertEquals(invite.sas, parsed.sas)
        assertFalse(invite.isExpired(now))
        assertTrue(invite.isExpired(invite.expiresAt))

        assertThrows(UserProblem::class.java) { Invitation.parse(uri) }
        val pc = "liuguang://site/v1?host=192.168.1.7&pin=${"4".repeat(64)}&code=${"8".repeat(64)}&name=PC"
        assertThrows(UserProblem::class.java) { PhoneSyncInvite.parse(pc, now) }

        for (bad in listOf(
            uri + "&port=1234",
            uri.replace("&port=45678", ""),
            uri.replace("port=45678", "port=0"),
            uri.replace("port=45678", "port=65536"),
            uri.replace("host=192.168.1.23", "host=8.8.8.8"),
            uri.replace("host=192.168.1.23", "host=127.0.0.1&host=192.168.1.2"),
            uri.replace("pin=${pin}", "pin=${"z".repeat(64)}"),
            "$uri#fragment"
        )) assertThrows(UserProblem::class.java) { PhoneSyncInvite.parse(bad, now) }
        assertThrows(UserProblem::class.java) { PhoneSyncInvite.parse(uri, invite.expiresAt) }
        assertThrows(UserProblem::class.java) {
            PhoneSyncInvite.parse(uri.replace("exp=${invite.expiresAt}", "exp=${now + 3_600_000}"), now)
        }
    }

    @Test fun qrPixelsDecodeBackToPhoneInvite() {
        val invite = PhoneSyncInvite.create("10.0.0.8", 38211, pin)
        val matrix = QRCodeWriter().encode(invite.uri(), BarcodeFormat.QR_CODE, 360, 360, mapOf(EncodeHintType.MARGIN to 1))
        val pixels = IntArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) for (x in 0 until matrix.width)
            pixels[y * matrix.width + x] = if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        assertEquals(invite, PhoneSyncInvite.parse(QrReader.decodePixels(matrix.width, matrix.height, pixels)!!))
    }

    @Test fun roleMappingIsExplicitAndLeavesPcSyncDirectionUntouched() {
        assertEquals(PhoneSyncDirection.HOST_TO_GUEST, PhoneSyncDirection.forLocal(PhoneSyncRole.HOST, true, false))
        assertEquals(PhoneSyncDirection.GUEST_TO_HOST, PhoneSyncDirection.forLocal(PhoneSyncRole.GUEST, true, false))
        assertEquals(PhoneSyncDirection.GUEST_TO_HOST, PhoneSyncDirection.forLocal(PhoneSyncRole.HOST, false, true))
        assertEquals(PhoneSyncDirection.HOST_TO_GUEST, PhoneSyncDirection.forLocal(PhoneSyncRole.GUEST, false, true))
        assertEquals(PhoneSyncDirection.BOTH, PhoneSyncDirection.forLocal(PhoneSyncRole.GUEST, true, true))
        assertEquals(PhoneSyncDirection.NONE, PhoneSyncDirection.forLocal(PhoneSyncRole.HOST, false, false))

        assertTrue(PhoneSyncDirection.HOST_TO_GUEST.canSend(PhoneSyncRole.HOST))
        assertFalse(PhoneSyncDirection.HOST_TO_GUEST.canReceive(PhoneSyncRole.HOST))
        assertFalse(PhoneSyncDirection.HOST_TO_GUEST.canSend(PhoneSyncRole.GUEST))
        assertTrue(PhoneSyncDirection.HOST_TO_GUEST.canReceive(PhoneSyncRole.GUEST))
        assertEquals("本机 → 对方手机", PhoneSyncDirection.HOST_TO_GUEST.titleFor(PhoneSyncRole.HOST))
        assertEquals("对方手机 → 本机", PhoneSyncDirection.HOST_TO_GUEST.titleFor(PhoneSyncRole.GUEST))

        val hostOpts = PhoneSyncOptions(HISTORY or FAVORITES, PhoneSyncDirection.HOST_TO_GUEST)
        val guestOpts = PhoneSyncOptions(FAVORITES or PREFERENCES, PhoneSyncDirection.BOTH)
        assertEquals(FAVORITES to PhoneSyncDirection.HOST_TO_GUEST, hostOpts.agree(guestOpts))
        assertEquals(hostOpts.agree(guestOpts), guestOpts.agree(hostOpts))
        assertNull(PhoneSyncOptions(HISTORY, PhoneSyncDirection.HOST_TO_GUEST)
            .agree(PhoneSyncOptions(HISTORY, PhoneSyncDirection.GUEST_TO_HOST)))
        assertNull(PhoneSyncOptions(HISTORY).agree(PhoneSyncOptions(FAVORITES)))

        assertEquals("v2:1:15", SyncOptions(ALL, SyncDirection.PHONE_TO_COMPUTER).encode())
        assertEquals(1, SyncDirection.PHONE_TO_COMPUTER.bits)
        assertEquals(2, SyncDirection.COMPUTER_TO_PHONE.bits)
        assertEquals(3, SyncDirection.BOTH.bits)
    }

    @Test fun phoneCursorLedgerHasIndependentNamespaceAndOldSessionIsolation() {
        val sidA = "1".repeat(32)
        val sidB = "2".repeat(32)
        val values = mutableMapOf(
            "link.peer" to "pc-peer-json",
            "link.enabled" to "true",
            "link.sendCursor" to "pc-cursor",
            "link.importCursor" to "pc-import",
            "link.seen" to "pc-seen"
        )
        val beforePc = values.toMap()
        val ledger = PhoneSyncCursorLedger({ values[it].orEmpty() }, { k, v -> values[k] = v })
        ledger.begin(sidA)
        assertTrue(ledger.advance(sidA, "page-1"))
        assertEquals("page-1", ledger.load(sidA))
        assertTrue(ledger.finish(sidA, JSONObject().put("sid", sidA)))

        ledger.begin(sidB)
        assertEquals("", ledger.load(sidB))
        assertFalse(ledger.advance(sidA, "stale-page"))
        assertFalse(ledger.finish(sidA, JSONObject().put("sid", sidA)))
        assertEquals("", ledger.load(sidA))
        assertEquals("", ledger.load(sidB))
        assertNull(PhoneSyncNamespace.decodeCursor(sidB, PhoneSyncNamespace.encodeCursor(sidA, "page-1")))
        assertEquals(beforePc, values.filterKeys { it.startsWith("link.") })
        assertTrue(values.keys.all { it.startsWith("phonesync.") || it.startsWith("link.") })
    }

    @Test fun bookmarkMergeKeepsNewerHistoryEnforcesLimitAndMapsSites() {
        val localHash = "b".repeat(64)
        val remoteHash = "c".repeat(64)
        val now = System.currentTimeMillis()
        fun row(id: String, at: Long, site: String = remoteHash) = SyncRow(HISTORY, id, at, site, "片$id", "线1", "第1集", 4000, 9000)
        val current = mergeBookmarkBatch(HISTORY, emptyList(), JSONObject(), listOf(row("shared", now - 5000)), now) {
            if (it == remoteHash) PhoneSyncSite(localHash, false) else null
        }
        val merged = mergeBookmarkBatch(
            HISTORY, current.items, current.progress,
            listOf(row("shared", now - 1000), row("fresh", now - 800), row("unknown", now - 100, "d".repeat(64))),
            now
        ) { if (it == remoteHash) PhoneSyncSite(localHash, false) else null }
        assertEquals(2, merged.applied)
        assertEquals(1, merged.deferred)
        val sharedKey = SyncRow(HISTORY, "shared", 1, localHash).filmId
        assertEquals(4000L, merged.progress.getJSONObject(sharedKey).getLong("position"))
        val newerAgain = mergeBookmarkBatch(
            HISTORY, merged.items, merged.progress, listOf(row("shared", now - 2000)), now
        ) { PhoneSyncSite(localHash, false) }
        assertEquals(0, newerAgain.applied)

        val fullItems = (1..300).map { i ->
            Film(localHash, "f$i", "保留$i").bookmark().put("identity", "k$i").put("updated", now - 1000 + i)
        }
        val oldIncoming = SyncRow(HISTORY, "ancient", now - 50_000, localHash, "老片", "线", "1", 100, 1000)
        val capped = mergeBookmarkBatch(HISTORY, fullItems, JSONObject(), listOf(oldIncoming), now) { PhoneSyncSite(localHash, false) }
        assertEquals(300, capped.items.size)
        assertEquals(0, capped.applied)
        assertEquals(1, capped.deferred)
        assertFalse(capped.progress.has(SyncRow(HISTORY, "ancient", 1, localHash).filmId))

        val favOld = SyncRow(FAVORITES, "fav1", now - 1000, remoteHash, "收藏")
        val favMerged = mergeBookmarkBatch(FAVORITES, emptyList(), JSONObject(), listOf(favOld), now) { PhoneSyncSite(localHash, true) }
        val favAgain = mergeBookmarkBatch(FAVORITES, favMerged.items, JSONObject(), listOf(favOld.copy(at = now, title = "改名")), now) { PhoneSyncSite(localHash, true) }
        assertEquals(1, favMerged.items.size)
        assertEquals(0, favAgain.applied)
    }

    @Test fun deferredLibraryAppendsReposBeforeBookmarkMergeWithFreshIndex() = runBlocking {
        val now = System.currentTimeMillis()
        val site = Site("https://new-site.example.com/api", "s1", "新站", 3, "csp_New")
        val repoUrl = "https://example.org/new-site-box.json"
        val repo = Repository(repoUrl, "新仓", JSONObject().put("vod", "[]"), listOf(site), emptyList())
        val incoming = listOf(
            SyncRow(REPOS, repoUrl, now - 2_000, title = "新仓"),
            SyncRow(HISTORY, "work-h", now - 1_500, site.linkHash, "新站影片", "主线", "第1集", 3000, 9000),
            SyncRow(FAVORITES, "work-f", now - 1_500, site.linkHash, "新站收藏")
        )
        val library = PhoneSyncDeferredLibrary(fetchBudgetMs = 3_000L)
        library.record(incoming)
        val preIndex = LinkedSiteIndex(emptyList())
        val preMerge = mergeBookmarkBatch(HISTORY, emptyList(), JSONObject(), incoming, now) {
            preIndex.incoming(it)?.let { s -> PhoneSyncSite(s.hash, s.publicOnly) }
        }
        assertEquals(0, preMerge.applied)
        assertEquals(1, preMerge.deferred)

        var currentSites = emptyList<Site>()
        var currentRepos = emptyList<Repository>()
        var historyItems = emptyList<org.json.JSONObject>()
        var favItems = emptyList<org.json.JSONObject>()
        var progress = JSONObject()
        val events = mutableListOf<String>()
        var fetchCalls = 0

        val result = library.finish(
            existingAddresses = { currentRepos.map { linkAddress(it.origin) }.toSet() },
            fetch = { fetchCalls++; repo },
            append = { loaded, check ->
                check()
                events += "append"
                currentRepos = currentRepos + loaded
                currentSites = currentSites + loaded.flatMap { it.sites }
                loaded.size
            },
            applyBookmarks = { rows ->
                events += "applyBookmarks"
                val freshIndex = LinkedSiteIndex(currentSites)
                val h = mergeBookmarkBatch(HISTORY, historyItems, progress, rows, now) {
                    freshIndex.incoming(it)?.let { s -> PhoneSyncSite(s.hash, s.publicOnly) }
                }
                val f = mergeBookmarkBatch(FAVORITES, favItems, JSONObject(), rows, now) {
                    freshIndex.incoming(it)?.let { s -> PhoneSyncSite(s.hash, s.publicOnly) }
                }
                historyItems = h.items
                favItems = f.items
                progress = h.progress
                PhoneSyncMergeResult(h.applied + f.applied, h.deferred + f.deferred)
            },
            guard = { Unit }
        )
        assertEquals(1, fetchCalls)
        assertEquals(listOf("append", "applyBookmarks"), events)
        assertEquals(3, result.applied)
        assertEquals(0, result.deferred)
        assertEquals(1, historyItems.size)
        assertEquals(1, favItems.size)
        assertNull("Pre-import index must not be what resolved the bookmark", preIndex.incoming(site.linkHash))
    }

    @Test fun deferredLibraryBudgetKeepsCompletedSiblingsCountsUnconfirmedAndPropagatesCancel() = runBlocking {
        val urlA = "https://example.org/a-box.json"
        val urlB = "https://example.org/b-box.json"
        val urlC = "https://example.org/c-box.json"
        fun repo(u: String) = Repository(u, "R", JSONObject().put("vod", "[]"), emptyList(), emptyList())
        val library = PhoneSyncDeferredLibrary(fetchBudgetMs = 350L)
        library.record(listOf(SyncRow(REPOS, urlA, 10, title = "A"), SyncRow(REPOS, urlB, 11, title = "B"), SyncRow(REPOS, urlC, 12, title = "C")))
        val imported = mutableListOf<Repository>()
        val startedAt = System.nanoTime()
        val result = library.finish(
            existingAddresses = { imported.map { linkAddress(it.origin) }.toSet() },
            fetch = { row -> if (row.id == urlA) repo(row.id) else { kotlinx.coroutines.delay(30_000); null } },
            append = { loaded, check -> check(); imported += loaded; loaded.size },
            applyBookmarks = { PhoneSyncMergeResult(0, 0) },
            guard = { Unit }
        )
        val elapsed = (System.nanoTime() - startedAt) / 1_000_000L
        assertEquals(listOf(urlA), imported.map { it.origin })
        assertEquals(1, result.applied)
        assertEquals(2, result.deferred)
        assertTrue("Budget must bound the fetch phase, took ${elapsed}ms", elapsed in 200L..3_000L)

        val cancelLibrary = PhoneSyncDeferredLibrary(fetchBudgetMs = 5_000L)
        cancelLibrary.record(listOf(SyncRow(REPOS, urlA, 10, title = "A")))
        val cancelled = try {
            cancelLibrary.finish(
                existingAddresses = { emptySet() },
                fetch = { throw kotlinx.coroutines.CancellationException("user-cancel") },
                append = { _, _ -> error("must not append after cancel") },
                applyBookmarks = { PhoneSyncMergeResult() },
                guard = { Unit }
            )
            false
        } catch (e: kotlinx.coroutines.CancellationException) { true }
        assertTrue("Cancellation must propagate instead of becoming a deferred report", cancelled)
    }

    @Test fun pinTrustAcceptsOnlyGeneratedCertificatePin() {
        val identity = PhoneSyncTls.generate()
        val cert = identity.cert
        assertEquals(64, identity.pin.length)
        assertNotNull(PinTrust(identity.pin).apply { checkServerTrusted(arrayOf<X509Certificate>(cert), "EC") })
        assertThrows(CertificateException::class.java) {
            PinTrust("f".repeat(64)).checkServerTrusted(arrayOf(cert), "EC")
        }
    }
}
