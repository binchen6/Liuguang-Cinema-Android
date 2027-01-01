package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryFault
import cn.liuguang.cinema.catalog.DirectoryGap
import cn.liuguang.cinema.catalog.DirectoryGapProblem
import cn.liuguang.cinema.catalog.DirectoryReadProblem
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.directoryFaultCode
import cn.liuguang.cinema.link.linkErrorCode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativePlaybackPolicyTest {
    private val site = Site("https://repo.example/r", "spider", "目录", 3, "csp_Sample")
    private val film = Film(site.hash, "id-1", "作品", lines = listOf(
        Line("默认线", listOf(Episode("第1集", "share-or-id-1")))
    ))
    private val playback = Playback(film, 0, 0)

    @Test fun plainFailureMsgIsNotPromotedToAnInteractionSheet() {
        val failure = """{"type":"msg","msg":"二维码弹窗打开失败，请重试"}"""
        val parsed = EpisodeAddress.extract(site, playback, "share-or-id-1", failure)
        assertTrue(parsed.choices.isEmpty())
        assertFalse(parsed.parse || parsed.jx)
        assertNull(parsed.refusal)
        // Genuine sign-in requests and commands still surface the interactive flow.
        assertThrows(SitePlaybackInteractionException::class.java) {
            EpisodeAddress.extract(site, playback, "share-or-id-1",
                """{"type":"msg","msg":"请扫码登录夸克网盘"}""")
        }
        assertThrows(SitePlaybackInteractionException::class.java) {
            EpisodeAddress.extract(site, playback, "share-or-id-1",
                """{"actionId":"open","type":"msg","msg":"打开配置"}""")
        }
    }

    @Test fun bareProtocolRelativeUrlAndExplicitEmptyJsonStayProtocolAccurate() {
        val relative = EpisodeAddress.extract(site, playback, "share-or-id-1", "//cdn.example.org/video.m3u8")
        assertEquals("https://cdn.example.org/video.m3u8", relative.choices.single().url)
        val empty = EpisodeAddress.extract(site, playback, "share-or-id-1", """{"url":"","parse":0,"msg":"资源失效"}""")
        assertTrue(empty.emptyAddress)
    }

    @Test fun windowFaultHasDedicatedSafeWireCodeAndUserMessage() {
        assertEquals("dir-window", directoryFaultCode(DirectoryFault.WINDOW))
        assertEquals("dir-window", linkErrorCode(DirectoryReadProblem(DirectoryFault.WINDOW, "token /sdcard/secret")))
        assertEquals("dir-window", linkErrorCode(DirectoryReadProblem(DirectoryFault.WINDOW)))
        assertTrue(DirectoryReadProblem(DirectoryFault.WINDOW).forUser().contains("窗口"))
        assertFalse(DirectoryReadProblem(DirectoryFault.WINDOW).forUser().contains("未返回内容"))
    }

    @Test fun gapCodesRemainDistinctFromWindowFaults() {
        assertEquals("empty-player", cn.liuguang.cinema.link.linkErrorCode(DirectoryGapProblem(DirectoryGap.EMPTY_PLAYER)))
        assertNotEquals(directoryFaultCode(DirectoryFault.WINDOW),
            cn.liuguang.cinema.link.linkErrorCode(DirectoryGapProblem(DirectoryGap.EMPTY_PLAYER)))
        val msg = JSONObject("""{"url":"https://cdn.example.org/a.m3u8","parse":0}""")
        assertTrue(msg.optString("url").isNotBlank())
    }
}
