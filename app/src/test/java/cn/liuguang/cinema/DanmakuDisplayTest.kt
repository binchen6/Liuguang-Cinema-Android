package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DanmakuDisplayTest {
    private fun cue(time: Long, mode: Int = 1, rgb: Int = -1, text: String = "测试弹幕") =
        TimedText.Cue(time,time+8000,text,rgb,mode)

    @Test fun preservesModesColorsAndSpecialPlainText() {
        val xml="""<i><d p="1,4,25,999,0">底</d><d p="2,5,25,888,0">顶</d><d p="3,6,25,777,0">逆</d>
            <d p="4,7,25,666,0">[1,1,1,1,"文字"]</d><d p="5,8,25,1">drop()</d><d p="6,9,25,1">def text</d></i>"""
        val items=TimedText.comments(xml,"","")
        assertEquals(listOf(4,5,6,5),items.map { it.mode })
        assertEquals("文字",items.last().text)
        assertEquals(listOf(4,5,6,5),TimedText.filtered(items,"","").map { it.mode })
        val json="""{"data":[{"p":"1,4,65280,user","m":"d"},{"p":"2,5,25,16711680,0","text":"b"},
            {"time":3.5,"color":"#012345","type":"reverse","content":"反向"},[5,1,6,0,"行"]]}"""
        val data=TimedText.comments(json,"","")
        assertEquals(listOf(4,5,6,1),data.map { it.mode })
        assertEquals(listOf(65280,16711680,0x12345,6),data.map { it.color and 0xffffff })
        assertEquals(3500L,data[2].start)
    }

    @Test fun modeSevenFollowsClockBoundsAreaDensityAndFilters()= runBlocking {
        val raw="""<i><d p="3,7,25,123">[0,0,"1-0",4,"飞行",30,0,682,438,2000,500]</d>
            <d p="4,7,25,456">[99,50,"0.6-0.9",20,"退回",0,0]</d>
            <d p="4,7,25,456">["NaN",0,"1-0",1,"无效坐标",0,0]</d>
            <d p="5,8,25,12">code()</d><d p="6,9,25,12">def text</d></i>"""
        val cues=TimedText.comments(raw,"","")
        assertEquals(listOf(7,5,5),cues.map { it.mode })
        val cue=cues.first()
        assertEquals(7000L,cue.end)
        assertEquals(0f,cue.motion.fraction(500),0f)
        assertEquals(1f,cue.motion.fraction(4000),0f)
        assertEquals(.5f,cue.motion.alpha(2000,4000),0f)
        assertEquals(2,TimedText.filtered(cues,"飞行","").size)
        assertFalse(DanmakuStyle(special=false).accepts(cue))
        assertFalse(DanmakuStyle(reverse=false).accepts(cue(0,6)))
        val plan=DanmakuPlan.build(List(40) { cue },DanmakuStyle(),720,440,20f,1f) { 300f }
        assertEquals(6,plan.rows.size)
        val line=plan.rows.first()
        assertEquals(4000L,line.duration)
        val frame=line.placement!!
        assertEquals(360f,frame.centerX(.5f),.01f)
        assertEquals(110f,frame.centerY(.5f),.01f)
        assertTrue(frame.centerX(0f)>0f && frame.centerX(1f)<720f)
        assertTrue(frame.centerY(0f)>0f && frame.centerY(1f)<220f)
        assertEquals(5,plan.lastAt(4000L))
    }

    @Test fun continuousPreferencesAndTintDoNotDiscardLayout() {
        val values=mapOf("dm.speed" to "1.04","dm.area" to "37","dm.color" to "4","dm.tint" to "1193046",
            "dm.special" to "false","dm.reverse" to "false","dm.spacing" to "1.33","dm.stroke" to "0.8")
        val style=DanmakuStyle.read { values[it].orEmpty() }
        assertEquals(1.04f,style.speed,0f)
        assertEquals(37,style.area)
        assertEquals(0xff123456.toInt(),style.tint(0))
        assertEquals(1.33f,style.spacing,0f)
        assertFalse(style.special || style.reverse)
        assertEquals(style.layoutKey(),style.copy(opacity=88/255f,custom=0x543210,stroke=2f,shadow=false).layoutKey())
        assertNotEquals(style.layoutKey(),style.copy(spacing=1f).layoutKey())
    }

    @Test fun legacyStyleSurvivesAndUnsafePreferencesFallBack() {
        val style=DanmakuStyle.read { k -> mapOf("danmakuSize" to "21","danmakuAlpha" to "224",
            "dm.speed" to "NaN","dm.advance" to "50000","dm.area" to "-200","dm.color" to "12",
            "dm.density" to "4")[k].orEmpty() }
        assertEquals(DanmakuStyle(size=21f,opacity=224/255f),style)
        assertEquals(128,DanmakuStyle.opacity(50))
        assertEquals(255,DanmakuStyle.opacity(100))
        assertEquals(1000L,style.copy(advanceMs=500).stamp(500))
        assertEquals(0L,style.copy(advanceMs=-500).stamp(500))
        assertFalse(style.copy(color=1,colorful=false).accepts(cue(0,1,0xffff0000.toInt())))
        assertFalse(style.copy(scroll=false).accepts(cue(0,6)))
        assertEquals(0xffffd18a.toInt(),style.copy(color=2).tint(0))
        assertEquals(0xffa7b8ff.toInt(),style.copy(color=3).tint(0))
    }

    @Test fun positionsFollowClockAndDoNotOverlap() = runBlocking {
        val input=listOf(cue(0,5),cue(0,4),cue(0),cue(0,6),cue(800,5))
        val pref=DanmakuStyle(coverage=.50f)
        val plan=DanmakuPlan.build(input,pref,720,200,25f,2f) { 90f }
        assertEquals(4,plan.limits)
        assertEquals(listOf(0,3,1,2),plan.rows.map { it.row })
        assertEquals(-1,plan.lastAt(-1L))
        assertEquals(3,plan.lastAt(0L))
        val (top,bottom,normal,reverse)=plan.rows
        assertEquals(315f,top.x(720,10),.01f)
        assertEquals(bottom.x(720,10),bottom.x(720,3500),.01f)
        assertTrue(normal.x(720,2000)<normal.x(720,0))
        assertTrue(reverse.x(720,2000)>reverse.x(720,0))
        val quick=DanmakuPlan.build(input,pref.copy(speed=1.5f),720,200,25f,2f) {90f}
        assertTrue(quick.rows[2].duration<normal.duration)
        assertTrue(normal.end>top.end)
        val blocked=DanmakuPlan.build(input,pref.copy(scroll=false,bottom=false),720,200,25f,2f) {90f}
        assertTrue(blocked.rows.all { it.cue.mode==5 })
    }

    @Test fun fasterLongCommentCannotCatchUpInOneLane() = runBlocking {
        val items=(0 until 90).map { cue(it*280L,text=if(it%3==0) "很长" else "短") }
        val plan=DanmakuPlan.build(items,DanmakuStyle(coverage=1f),720,35,32f,2f) { if(it=="短") 40f else 672f }
        assertTrue(plan.rows.size in 2..40)
        for ((a,b) in plan.rows.zipWithNext()) {
            val at=b.cue.start
            if (at>=a.end) continue
            assertTrue(b.x(720,at) >= a.x(720,at)+a.width+54f-.01f)
            assertTrue(b.x(720,a.end)>=54f-.01f)
        }
        val sparse=DanmakuPlan.build(items,DanmakuStyle(density=0),720,40,32f,2f) { 50f }
        val dense=DanmakuPlan.build(items,DanmakuStyle(density=3),720,40,32f,2f) { 50f }
        assertTrue(sparse.rows.size<dense.rows.size)
    }

    @Test fun scrollingLinesStayUntilCompletelyPastLeftEdge() = runBlocking {
        val line=DanmakuPlan.build(listOf(cue(1000)),DanmakuStyle(),720,200,32f,2f) { 600f }.rows.single()
        assertEquals(720f,line.x(720,1000),.01f)
        assertTrue(line.x(720,line.end-60)+line.width>0f)
        assertTrue(line.x(720,line.end)+line.width<0f)
        assertTrue(line.x(720,2000)<line.x(720,1500))
    }

    @Test fun collisionUsesFullTravelAndWindowRebuildRetainsSharedLanes() = runBlocking {
        val width=720
        val style=DanmakuStyle(coverage=1f,density=2)
        val measure:(String)->Float = { 50f+it.length*15f }
        val stress=(0 until 200).map { i -> cue(i*170L,text="c$i-"+"宽".repeat(i%7*4)) }
        val plan=DanmakuPlan.build(stress,style,width,360,32f,2f,null,measure)
        fun assertNoOverlap(p: DanmakuPlan) {
            for ((_,lines) in p.rows.groupBy { it.row }) {
                for (i in lines.indices) for (j in i+1 until lines.size) {
                    val a=lines[i]; val b=lines[j]
                    val stop=minOf(a.end,b.end)
                    var t=maxOf(a.cue.start,b.cue.start)
                    while (t<=stop) {
                        val ax=a.x(width,t); val bx=b.x(width,t)
                        assertTrue("overlap in row ${a.row} at $t",bx>=ax+a.width || ax>=bx+b.width)
                        t+=29L
                    }
                }
            }
        }
        assertNoOverlap(plan)

        val seg0=(0 until 25).map { cue(it*120L,text="old$it-${it%5}") }
        val seg1=(0 until 25).map { cue(2000L+it*120L,text="keep$it-${it%4}") }
        val seg2=(0 until 25).map { cue(5000L+it*120L,text="new$it-${it%3}") }
        val first=DanmakuPlan.build(seg0+seg1,style,width,360,32f,2f,null,measure)
        val again=DanmakuPlan.build(seg0+seg1,style,width,360,32f,2f,first,measure)
        assertEquals(first.rows.map { Triple(it.row,it.duration,it.width) },again.rows.map { Triple(it.row,it.duration,it.width) })
        val second=DanmakuPlan.build(seg1+seg2,style,width,360,32f,2f,first,measure)
        val firstByCue=first.rows.associateBy { it.cue }
        val kept=second.rows.filter { line ->
            val old=firstByCue[line.cue]
            old!=null && old.row==line.row && old.duration==line.duration
        }
        val detail=second.rows.mapNotNull { l -> firstByCue[l.cue]?.let { "${it.row}/${it.duration}->${l.row}/${l.duration}" } }.take(6)
        assertTrue("kept=${kept.size} first=${first.rows.size} second=${second.rows.size} detail=$detail",kept.size>=10)
        assertNoOverlap(second)
    }

    @Test fun desktopJsonImportsAndFilteringRemainReversible() = runBlocking {
        val raw="""{"version":1,"rules":["剧透",{"Text":"屏蔽,整句","IsRegex":false},{"text":"^AD[0-9]+","isRegex":true},"剧透"]}"""
        val rules=CommentRules.decode(raw)
        assertEquals(3,rules.entries().size)
        assertEquals(rules,CommentRules.decode(rules.encode()))
        val cues=listOf("不剧透","屏蔽,整句","ad42","加群123456","加群123456 只是举例","保留").mapIndexed { i,s -> cue(i.toLong(),4,text=s) }
        assertEquals(listOf("加群123456 只是举例","保留"),rules.apply(cues).map { it.text })
        assertEquals(cues,CommentRules(basic=false).apply(cues))
        assertThrows(UserProblem::class.java) { CommentRules.decode("""[{"text":"(","regex":true}]""") }
        assertThrows(UserProblem::class.java) { CommentRules.normalize(List(65) { BlockRule("词$it") }) }
        assertThrows(UserProblem::class.java) { CommentRules.normalize(List(33) { BlockRule("词$it",true) }) }
        Unit
    }

    @Test fun tenThousandDenseCuesLayoutQuicklyWithMeasureCacheAndNoOverlap() = runBlocking {
        val items = (0 until 10_000).map { i ->
            val mode = when (i % 20) { 0 -> 4; 1 -> 5; 2 -> 6; else -> 1 }
            cue(i * 12L, mode = mode, text = "评论${i % 48}号-${i % 5}")
        }
        val style = DanmakuStyle(coverage = 1f, density = 2)
        val width = 1280
        val measureCount = java.util.concurrent.atomic.AtomicInteger(0)
        val measure: (String) -> Float = { s ->
            measureCount.incrementAndGet()
            24f + s.length * 11f
        }
        val started = System.nanoTime()
        val plan = withTimeout(10_000L) {
            DanmakuPlan.build(items, style, width, 420, 34f, 2f, null, measure)
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("10k layout took ${elapsedMs}ms", elapsedMs < 3_500L)
        assertTrue(plan.rows.isNotEmpty())
        assertTrue(plan.bucketCount > 0)
        // Only 240 distinct strings exist among 10,000 cues; cache measures each distinct string once.
        assertTrue("measure cache should avoid re-measuring repeated strings, calls=${measureCount.get()}",
            measureCount.get() <= 240)

        // Collision invariant across every placed lane pair with overlapping lifetimes.
        for ((_, laneLines) in plan.rows.groupBy { it.row }) {
            for (i in laneLines.indices) {
                val a = laneLines[i]
                for (j in i + 1 until laneLines.size) {
                    val b = laneLines[j]
                    if (b.cue.start >= a.end) break
                    val stop = minOf(a.end, b.end)
                    var t = maxOf(a.cue.start, b.cue.start)
                    while (t <= stop) {
                        val ax = a.x(width, t)
                        val bx = b.x(width, t)
                        assertTrue("overlap in row ${a.row} at $t", bx >= ax + a.width || ax >= bx + b.width)
                        t += 47L
                    }
                }
            }
        }
    }

    @Test fun timeBucketActiveIndicesMatchFullScanAtBoundariesAndRandomStamps() = runBlocking {
        val items = (0 until 600).map { i ->
            val mode = when (i % 4) { 0 -> 4; 1 -> 5; 2 -> 6; else -> 1 }
            cue(i * 53L + (i % 7) * 3L, mode = mode, text = "bucket-$i")
        }
        val plan = DanmakuPlan.build(items, DanmakuStyle(coverage = .8f, density = 2), 900, 360, 30f, 2f) { 120f }
        assertTrue(plan.rows.size > 100)

        val stamps = sortedSetOf<Long>(0L, -1L, 999L, 1_000L)
        val maxEnd = plan.rows.maxOf { it.end }
        for (line in plan.rows) {
            stamps.add(line.cue.start - 1)
            stamps.add(line.cue.start)
            stamps.add(line.cue.start + 1)
            stamps.add(line.end - 1)
            stamps.add(line.end)
            stamps.add(line.end + 1)
        }
        var t = 0L
        while (t <= maxEnd + 2_000L) { stamps.add(t); t += 37L }

        for (now in stamps) {
            val expected = plan.rows.indices.filter { i ->
                val l = plan.rows[i]
                now >= l.cue.start && now < l.end && now - l.cue.start < plan.maxDuration
            }.toSet()
            val raw = plan.activeRows(now)
            // A bucket never lists the same row index twice (prevents double-draw per frame).
            assertEquals("duplicate bucket indices at $now", raw.size, raw.toSet().size)
            val actual = raw.filter { i ->
                val l = plan.rows[i]
                now >= l.cue.start && now < l.end && now - l.cue.start < plan.maxDuration
            }.toSet()
            assertEquals("bucket mismatch at $now", expected, actual)
        }
        // Same bucket lookup returns shared array without allocation.
        val firstLine = plan.rows.first()
        if (firstLine.cue.start >= 0L) {
            val bucketBase = (firstLine.cue.start / 1_000L) * 1_000L
            assertSame(plan.activeRows(bucketBase), plan.activeRows(bucketBase + 999L))
        }
    }

    @Test fun precompiledCommentRulesMatchLegacySemanticsAcrossInstancesAndCalls() = runBlocking {
        val rules = CommentRules(words = "剧透\nSpoiler\n剧透", patterns = "^AD[0-9]+\\s*\n加群\\s*[0-9]+", basic = true)
        val samples = listOf(
            "不剧透预告", "前方剧透预警", "SPOILER alert", "ads", "AD123 好", "ad99", "加群12345",
            "加群12345 只是举例", "正常弹幕讨论", "正常弹幕 123"
        )
        val cues = List(2_000) { i -> cue((i * 37L), text = samples[i % samples.size]) }

        // Reference legacy filter (compile inline for each check, lower-case default semantics).
        val expressions = listOf("^AD[0-9]+\\s*", "加群\\s*[0-9]+").map { com.google.re2j.Pattern.compile(it, com.google.re2j.Pattern.CASE_INSENSITIVE) }
        val expected = cues.filter { c ->
            val lower = c.text.lowercase(java.util.Locale.ROOT)
            !listOf("剧透", "spoiler").any { lower.contains(it) } && expressions.none { it.matcher(c.text).find() }
        }

        val first = rules.apply(cues)
        assertTrue(rules.apply(listOf(cue(0L, text = "加微信 abcdef"))).isEmpty())
        val second = rules.apply(cues)
        assertEquals(expected, first)
        assertEquals(first, second)
        // Fresh data-class instance with identical strings reuses cached compiled patterns with same result.
        val twin = CommentRules(words = "剧透\nSpoiler\n剧透", patterns = "^AD[0-9]+\\s*\n加群\\s*[0-9]+", basic = true)
        assertEquals(first, twin.apply(cues))
        // Empty custom rules with basic=false short-circuit to the original list unchanged.
        val disabled = CommentRules(basic = false)
        assertSame(cues, disabled.apply(cues))
    }
}
