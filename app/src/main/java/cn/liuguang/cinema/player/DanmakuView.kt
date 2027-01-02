package cn.liuguang.cinema.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Choreographer
import android.view.View
import androidx.media3.common.Player
import kotlinx.coroutines.*

/** Both EXO and IJK expose the Media3 clock. Never advance while it is paused.
 * Measurement uses a separate paint on the worker. The main thread draws a bucketed time slice
 * driven by Choreographer VSync and sleeps completely when paused or nothing is active. */
internal class DanmakuView(context: Context, private val report: (String)->Unit): View(context) {
    private val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val choreographer = Choreographer.getInstance()
    private var frameScheduled = false
    private val frameCallback = Choreographer.FrameCallback {
        frameScheduled = false
        invalidate()
        scheduleNextFrame()
    }
    private var player: Player? = null
    private var input = emptyList<TimedText.Cue>()
    private var style = DanmakuStyle()
    private var rules = CommentRules()
    private var plan: DanmakuPlan? = null
    private var building: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val density = resources.displayMetrics.density
    private var lastDrawnStamp = Long.MIN_VALUE
    private val events = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            invalidate()
            scheduleNextFrame()
        }
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (DanmakuSyncPolicy.isSeekDiscontinuity(reason)) resync("seek") else resync("source_switch")
        }
    }

    /** Re-anchor rendering to the player's live clock immediately (resume / PiP exit / focus / seek).
     * Positions are pure functions of media time, so drawing jumps straight to the active set without
     * replaying background-stalled comments. */
    fun resync(reason: String) {
        val playback = player
        if (playback != null) {
            val livePos = playback.currentPosition.coerceAtLeast(0L)
            val stamp = style.stamp(livePos)
            val jumped = DanmakuSyncPolicy.isTimelineJump(lastDrawnStamp, stamp)
            lastDrawnStamp = stamp
            if (cn.liuguang.cinema.BuildConfig.DEBUG) {
                val visibleCount = plan?.let { p ->
                    val bucket = p.activeRows(stamp)
                    var count = 0
                    for (i in bucket.indices) {
                        val line = p.rows[bucket[i]]
                        if (DanmakuSyncPolicy.isLineVisibleAt(line.cue.start, line.end, p.maxDuration, stamp)) count++
                    }
                    count
                } ?: 0
                DanmakuSyncPolicy.debugLog(
                    "reason=$reason posMs=$livePos stampMs=$stamp jumped=$jumped alignedVisible=$visibleCount attached=$isAttachedToWindow")
            }
        }
        invalidate()
        scheduleNextFrame()
    }

    init { importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO }

    private fun sameCues(a: List<TimedText.Cue>, b: List<TimedText.Cue>): Boolean {
        if (a === b) return true
        if (a.size != b.size) return false
        if (a.isEmpty()) return true
        fun sameItem(x: TimedText.Cue, y: TimedText.Cue) = x === y || (
            x.start == y.start && x.end == y.end && x.text == y.text && x.color == y.color && x.mode == y.mode)
        if (!sameItem(a[0], b[0])) return false
        val mid = a.size / 2
        if (!sameItem(a[mid], b[mid])) return false
        return sameItem(a[a.size - 1], b[b.size - 1])
    }

    private fun applyPaints(font: Typeface?, next: DanmakuStyle, px: Float) {
        for (p in listOf(measurePaint, fillPaint, strokePaint)) {
            p.typeface = font
            p.textSize = px
            p.isFakeBoldText = next.bold
            p.textScaleX = 1f
            p.clearShadowLayer()
        }
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeWidth = (px / 18f * next.stroke).coerceAtLeast(1f)
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.color = Color.BLACK
        if (next.shadow) strokePaint.setShadowLayer(1.5f * density, 0f, .6f * density, Color.BLACK)
        fillPaint.style = Paint.Style.FILL
        if (next.shadow && !next.outline) fillPaint.setShadowLayer(1.7f * density, 0f, .65f * density, Color.BLACK)
    }

    fun configure(source: Player, cues: List<TimedText.Cue>, font: Typeface?, next: DanmakuStyle,
                  textScale: Float, filter: CommentRules) {
        val playerChanged = player !== source
        if (playerChanged) {
            player?.removeListener(events)
            player=source
            if (isAttachedToWindow) source.addListener(events)
        }
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, next.size*textScale,resources.displayMetrics)
        val sameInput = sameCues(input, cues)
        val sameRules = rules === filter || rules == filter
        val unchanged = !playerChanged && sameInput && sameRules &&
            style == next && fillPaint.textSize == px && fillPaint.typeface == font
        if (unchanged) {
            scheduleNextFrame()
            return
        }
        val discard = !sameInput || !sameRules
        val measure = discard || style.layoutKey()!=next.layoutKey() || fillPaint.textSize!=px || fillPaint.typeface!=font
        applyPaints(font, next, px)
        measurePaint.textSize = px
        input=cues
        style=next
        rules=filter
        if (measure) arrange()
        invalidate()
        scheduleNextFrame()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        player?.addListener(events)
        arrange()
        invalidate()
        scheduleNextFrame()
    }
    override fun onDetachedFromWindow() {
        stopFrames()
        player?.removeListener(events)
        building?.cancel()
        super.onDetachedFromWindow()
    }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && isAttachedToWindow) {
            invalidate()
            scheduleNextFrame()
        } else stopFrames()
    }
    fun release() {
        stopFrames()
        player?.removeListener(events)
        player=null
        building?.cancel()
        scope.cancel()
        plan=null
    }
    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) {
        arrange()
    }

    private fun stopFrames() {
        choreographer.removeFrameCallback(frameCallback)
        frameScheduled = false
    }

    private fun nextFrameDelayMs(): Long? {
        if (!isAttachedToWindow || !isShown) return null
        val playback = player ?: return null
        if (!playback.isPlaying) return null
        val mapped = plan ?: return null
        if (mapped.rows.isEmpty()) return null
        val now = style.stamp(playback.currentPosition)
        val bucket = mapped.activeRows(now)
        var hasMoving = false
        var nextWake = Long.MAX_VALUE
        for (i in bucket.indices) {
            val line = mapped.rows[bucket[i]]
            if (now < line.cue.start) continue
            if (now >= line.end) continue
            if (line.pinned) {
                if (line.end > now && line.end < nextWake) nextWake = line.end
            } else hasMoving = true
        }
        if (hasMoving) return 0L
        // Also consider the next row to enter after `now` (binary search over sorted starts).
        val firstFuture = futureIndex(mapped.rows, now)
        if (firstFuture < mapped.rows.size) {
            val start = mapped.rows[firstFuture].cue.start
            if (start < nextWake) nextWake = start
        }
        if (nextWake == Long.MAX_VALUE || nextWake <= now) return null
        val speed = playback.playbackParameters.speed.coerceAtLeast(.25f)
        return ((nextWake - now) / speed).toLong().coerceIn(1L, 500L)
    }

    private fun futureIndex(rows: List<DanmakuPlan.Line>, now: Long): Int {
        var low = 0
        var high = rows.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (rows[mid].cue.start <= now) low = mid + 1 else high = mid
        }
        return low
    }

    private fun scheduleNextFrame() {
        choreographer.removeFrameCallback(frameCallback)
        val delayMs = nextFrameDelayMs()
        if (delayMs == null) {
            frameScheduled = false
            return
        }
        frameScheduled = true
        if (delayMs <= 0L) choreographer.postFrameCallback(frameCallback)
        else choreographer.postFrameCallbackDelayed(frameCallback, delayMs)
    }

    private fun arrange() {
        building?.cancel()
        if (!isAttachedToWindow || width<=0 || height<=0) return
        if (input.isEmpty()) {
            plan=null
            stopFrames()
            invalidate()
            return
        }
        val w=width
        val h=height
        val text=Paint(measurePaint)
        val lineHeight=maxOf(text.textSize*1.32f*style.spacing,text.descent()-text.ascent()+density*2)
        val cues=input
        val filter=rules
        val layout=style
        val previousPlan=plan
        building=scope.launch {
            val result=try {
                withContext(Dispatchers.Default) {
                    val visible=filter.apply(cues)
                    ensureActive()
                    DanmakuPlan.build(visible,layout,w,h,lineHeight,density,previousPlan) { text.measureText(it) }
                }
            } catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) {
                ensureActive()
                plan=null
                stopFrames()
                invalidate()
                report(when (ex) {
                    is com.google.re2j.PatternSyntaxException -> "屏蔽正则无效，请在屏蔽页删除后重新添加"
                    is cn.liuguang.cinema.data.UserProblem -> ex.message ?: "请检查屏蔽规则"
                    else -> "暂时无法排版弹幕，视频可继续播放"
                })
                return@launch
            }
            ensureActive()
            plan=result
            invalidate()
            scheduleNextFrame()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val playback=player ?: return
        val mapped=plan ?: return
        if (mapped.rows.isEmpty()) return
        val now=style.stamp(playback.currentPosition)
        if (playback.isPlaying && DanmakuSyncPolicy.isTimelineJump(lastDrawnStamp, now)) {
            DanmakuSyncPolicy.debugLog("reason=seek posMs=${playback.currentPosition} prevStampMs=$lastDrawnStamp stampMs=$now")
        }
        lastDrawnStamp = now
        val w = width
        val useOutline = style.outline
        val baseline=(mapped.lineHeight-fillPaint.descent()-fillPaint.ascent())*.5f
        val alphaBase = style.alpha
        val bucket = mapped.activeRows(now)
        var lastScale = 1f
        for (i in bucket.indices) {
            val line = mapped.rows[bucket[i]]
            if (now < line.cue.start || now >= line.end || now - line.cue.start >= mapped.maxDuration) continue
            val fit=if (line.pinned && line.width>w) w/line.width else 1f
            val placement=line.placement
            val x: Float
            val y: Float
            val alpha: Int
            if (placement!=null) {
                val motion=line.cue.motion
                val elapsed=now-line.cue.start
                alpha=(alphaBase*motion.alpha(elapsed,line.duration)).toInt()
                if (alpha<=0) continue
                val fraction=motion.fraction(elapsed)
                canvas.save()
                canvas.translate(placement.centerX(fraction),placement.centerY(fraction))
                canvas.rotate(motion.rotation)
                canvas.scale(placement.scale,placement.scale)
                x=-line.width*.5f
                y=baseline-mapped.lineHeight*.5f
            } else {
                x=if (fit<1f) 0f else line.x(w,now)
                y=baseline+line.row*mapped.lineHeight
                alpha=alphaBase
            }
            if (fit != lastScale) {
                fillPaint.textScaleX = fit
                if (useOutline) strokePaint.textScaleX = fit
                lastScale = fit
            }
            if (useOutline) {
                strokePaint.color=Color.BLACK
                strokePaint.alpha=alpha*4/5
                canvas.drawText(line.cue.text,x,y,strokePaint)
            }
            fillPaint.color=style.tint(line.cue.color)
            fillPaint.alpha=alpha
            canvas.drawText(line.cue.text,x,y,fillPaint)
            if (placement!=null) canvas.restore()
        }
        if (lastScale != 1f) {
            fillPaint.textScaleX = 1f
            if (useOutline) strokePaint.textScaleX = 1f
        }
    }
}
