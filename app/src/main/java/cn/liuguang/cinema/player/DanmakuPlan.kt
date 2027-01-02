package cn.liuguang.cinema.player

import kotlin.math.roundToLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A deterministic media-time layout. Check both entry and exit so that a long,
 * faster line cannot catch a short one. Pinned and reverse lines share the same lanes. */
internal class DanmakuPlan private constructor(
    val rows: List<Line>, val maxDuration: Long, val lineHeight: Float, val limits: Int,
    private val buckets: Array<IntArray>
) {
    /** Precompute a safe travel rectangle including the rotated text bounds. */
    class Placement(motion: TimedText.Motion, width: Float, height: Float, horizontal: Float, vertical: Float) {
        private val radians=Math.toRadians(motion.rotation.toDouble())
        private val cosine=kotlin.math.abs(kotlin.math.cos(radians)).toFloat()
        private val sine=kotlin.math.abs(kotlin.math.sin(radians)).toFloat()
        private val rotatedWidth=width*cosine + height*sine
        private val rotatedHeight=height*cosine + width*sine
        val scale=minOf(1f,horizontal/rotatedWidth,vertical/rotatedHeight)
        private val left=scale*rotatedWidth*.5f
        private val top=scale*rotatedHeight*.5f
        private val roomX=(horizontal-2f*left).coerceAtLeast(0f)
        private val roomY=(vertical-2f*top).coerceAtLeast(0f)
        private val firstX=left+motion.startX*roomX
        private val firstY=top+motion.startY*roomY
        private val dx=(motion.endX-motion.startX)*roomX
        private val dy=(motion.endY-motion.startY)*roomY
        fun centerX(fraction: Float)=firstX+dx*fraction
        fun centerY(fraction: Float)=firstY+dy*fraction
    }
    data class Line(val cue: TimedText.Cue, val width: Float, val row: Int, val duration: Long,
                    val placement: Placement? = null) {
        val end = cue.start+duration
        val pinned = cue.mode == TimedText.Cue.TOP || cue.mode == TimedText.Cue.BOTTOM
        fun x(view: Int, stamp: Long): Float =
            positionX(view,width,cue.mode,(stamp-cue.start).toFloat()/duration)
    }

    fun lastAt(stamp: Long): Int {
        var low=0
        var high=rows.size
        while (low<high) {
            val i=(low+high) ushr 1
            if (rows[i].cue.start<=stamp) low=i+1 else high=i
        }
        return low-1
    }

    /** Bucket candidate indices for the 1s media-time bucket containing [stamp].
     * Returned array is shared and must not be mutated; caller checks exact lifetime. */
    fun activeRows(stamp: Long): IntArray {
        val bucket = (stamp.coerceAtLeast(0L) / BUCKET_MS).toInt()
        return buckets.getOrNull(bucket) ?: EMPTY_INTS
    }

    val bucketCount: Int get() = buckets.size

    /** Unboxed min-heap over media end times; avoids PriorityQueue<Long> boxing/GC. */
    private class LongMinHeap(initialCapacity: Int) {
        private var data = LongArray(initialCapacity.coerceAtLeast(4))
        private var count = 0
        val size: Int get() = count
        fun peek(): Long = data[0]
        fun offer(value: Long) {
            if (count == data.size) data = data.copyOf(data.size * 2)
            var i = count++
            while (i > 0) {
                val parent = (i - 1) ushr 1
                val p = data[parent]
                if (p <= value) break
                data[i] = p
                i = parent
            }
            data[i] = value
        }
        fun poll() {
            if (count == 0) return
            val last = data[--count]
            if (count == 0) return
            var i = 0
            val half = count ushr 1
            while (i < half) {
                var child = (i shl 1) + 1
                var childVal = data[child]
                val right = child + 1
                if (right < count && data[right] < childVal) { child = right; childVal = data[right] }
                if (childVal >= last) break
                data[i] = childVal
                i = child
            }
            data[i] = last
        }
    }

    companion object {
        /** Extra travel beyond both edges so the full text (and stroke) clears before `end`. */
        const val EXIT_PAD = 4f
        private const val BUCKET_MS = 1_000L
        private val EMPTY_INTS = IntArray(0)

        fun positionX(view: Int, lineWidth: Float, mode: Int, fraction: Float): Float = when (mode) {
            TimedText.Cue.TOP, TimedText.Cue.BOTTOM -> (view-lineWidth)*.5f
            TimedText.Cue.REVERSE -> (view+lineWidth+2f*EXIT_PAD)*fraction-lineWidth-EXIT_PAD
            else -> view-(view+lineWidth+EXIT_PAD)*fraction
        }

        private fun buildBuckets(lines: List<Line>): Array<IntArray> {
            if (lines.isEmpty()) return arrayOf(IntArray(0))
            var maxEnd = 0L
            for (line in lines) if (line.end > maxEnd) maxEnd = line.end
            val bucketCount = ((maxEnd - 1L).coerceAtLeast(0L) / BUCKET_MS).toInt().coerceAtLeast(0) + 1
            val counts = IntArray(bucketCount)
            for (line in lines) {
                val startB = (line.cue.start.coerceAtLeast(0L) / BUCKET_MS).toInt().coerceIn(0, bucketCount - 1)
                val endB = ((line.end - 1L).coerceAtLeast(0L) / BUCKET_MS).toInt().coerceIn(startB, bucketCount - 1)
                for (b in startB..endB) counts[b]++
            }
            val out = Array(bucketCount) { IntArray(counts[it]) }
            val cursors = IntArray(bucketCount)
            for (i in lines.indices) {
                val line = lines[i]
                val startB = (line.cue.start.coerceAtLeast(0L) / BUCKET_MS).toInt().coerceIn(0, bucketCount - 1)
                val endB = ((line.end - 1L).coerceAtLeast(0L) / BUCKET_MS).toInt().coerceIn(startB, bucketCount - 1)
                for (b in startB..endB) {
                    out[b][cursors[b]++] = i
                }
            }
            return out
        }

        suspend fun build(input: List<TimedText.Cue>, style: DanmakuStyle, width: Int, height: Int,
                          lineHeight: Float, density: Float, previous: DanmakuPlan? = null,
                          measure: (String)->Float): DanmakuPlan {
            require(width>0 && height>0 && lineHeight>0)
            val count = (height*style.coverage/lineHeight).toInt().coerceIn(1,100)
            val gap = (11+(3-style.density)*8)*density
            val capacity = intArrayOf(25,60,110,180)[style.density]
            val active = LongMinHeap(capacity + 1)
            val specials = LongMinHeap(minOf(6, count) + 1)
            val tails = arrayOfNulls<Line>(count)
            val lines = ArrayList<Line>()
            val widthCache = HashMap<String, Float>(minOf(input.size, 1024))
            val previousLines = previous?.let { plan ->
                java.util.IdentityHashMap<TimedText.Cue,Line>().apply {
                    for (line in plan.rows) putIfAbsent(line.cue,line)
                }
            }
            val retainedByLane = if (previous == null) null else List(count) { ArrayList<Line>() }.also { lists ->
                for (line in previous.rows) if (line.placement==null && line.row in 0 until count) lists[line.row].add(line)
            }
            val retainedCursors = IntArray(count)
            fun laneFits(candW: Float, candDur: Long, candStart: Long, candMode: Int,
                         candFixed: Boolean, last: Line?): Boolean {
                if (last==null || candStart>=last.end) return true
                if (last.pinned || candFixed || last.cue.mode!=candMode) return false
                val lastX = last.x(width,candStart)
                val candidateX = positionX(width,candW,candMode,0f)
                val room = if (candMode==TimedText.Cue.REVERSE) lastX-(candidateX+candW)
                    else candidateX-(lastX+last.width)
                val candidateExitX = positionX(width,candW,candMode,(last.end-candStart).toFloat()/candDur)
                val exit = if (candMode==TimedText.Cue.REVERSE) last.x(width,last.end)-(candidateExitX+candW)
                    else candidateExitX
                return room>=gap && exit>=gap
            }
            var previousStart = -1L
            var longest = 0L
            val context = currentCoroutineContext()
            for ((i,cue) in input.withIndex()) {
                if (i%128==0) context.ensureActive()
                if (cue.start<previousStart || !style.accepts(cue)) continue
                previousStart=cue.start
                while (active.size > 0 && active.peek()<=cue.start) active.poll()
                if (active.size>=capacity) continue
                val cachedWidth = widthCache[cue.text]
                val w = cachedWidth ?: measure(cue.text).also {
                    if (widthCache.size < 8192) widthCache[cue.text] = it
                }
                if (!w.isFinite() || w<=0) continue
                if (cue.mode==TimedText.Cue.SPECIAL) {
                    while (specials.size > 0 && specials.peek()<=cue.start) specials.poll()
                    if (specials.size>=minOf(6,count)) continue
                    val motion=cue.motion ?: continue
                    val duration=(cue.end-cue.start).coerceIn(200L,15000L)
                    val area=height*style.coverage
                    val placement=Placement(motion,w,lineHeight,width.toFloat(),area)
                    val line=Line(cue,w,0,duration,placement)
                    lines.add(line)
                    active.offer(line.end)
                    specials.offer(line.end)
                    longest=maxOf(longest,duration)
                    continue
                }
                val bottom = cue.mode==TimedText.Cue.BOTTOM
                val fixed = bottom || cue.mode==TimedText.Cue.TOP
                val duration = if (fixed) (4000.0/style.speed.coerceIn(.75f,1.5f)).roundToLong()
                    else (8200.0*(width/1280.0).coerceIn(.72,1.35) /
                        (style.speed*(1+w/(width*2.5)).coerceIn(1.0,1.28))).roundToLong()
                val candidate = Line(cue,w,0,duration)
                fun place(lane: Int, dur: Long) {
                    val line=Line(cue,w,lane,dur)
                    tails[lane]=line
                    lines.add(line)
                    longest=maxOf(longest,dur)
                    active.offer(line.end)
                }
                val retained = previousLines?.get(cue)
                if (retained!=null && retained.placement==null && retained.width==w &&
                    retained.row in 0 until count &&
                    laneFits(w,retained.duration,cue.start,cue.mode,fixed,tails[retained.row])) {
                    place(retained.row,retained.duration)
                    continue
                }
                for (k in tails.indices) {
                    val lane = if (bottom) tails.lastIndex-k else k
                    if (!laneFits(w,duration,cue.start,cue.mode,fixed,tails[lane])) continue
                    val lanes = retainedByLane?.get(lane)
                    if (lanes!=null) {
                        while (retainedCursors[lane]<lanes.size && lanes[retainedCursors[lane]].cue.start<=cue.start)
                            retainedCursors[lane]++
                        val next = lanes.getOrNull(retainedCursors[lane])
                        if (next!=null && !laneFits(next.width,next.duration,next.cue.start,next.cue.mode,next.pinned,candidate))
                            continue
                    }
                    place(lane,duration)
                    break
                }
            }
            return DanmakuPlan(lines,longest,lineHeight,count,buildBuckets(lines))
        }
    }
}
