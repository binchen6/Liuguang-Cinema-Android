package cn.liuguang.cinema.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.CinemaData
import cn.liuguang.cinema.data.CoverArt
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.Resume
import cn.liuguang.cinema.data.text
import cn.liuguang.cinema.link.LinkService
import cn.liuguang.cinema.player.PlaybackService
import coil3.BitmapImage
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt

data class ContinueSnapshot(
    val title: String,
    val episode: String,
    val position: Long,
    val duration: Long,
    val percent: Int,
    val playing: Boolean,
    val hasHistory: Boolean,
    val statusText: String,
    val posterUrl: String = "",
    val badgeText: String = "",
    val actionLabel: String = ""
)

data class HubSnapshot(
    val connected: Boolean,
    val status: String,
    val shortStatus: String,
    val badgeKind: String = "idle",
    val subtitle: String = ""
)

/** Pure snapshot/progress logic shared by the widget providers and JVM regressions. */
object WidgetSnapshot {
    const val POSTER_MAX_WIDTH = 144
    const val POSTER_MAX_HEIGHT = 192

    fun progressPercent(position: Long, duration: Long): Int {
        if (duration <= 0L) return 0
        return ((position.coerceIn(0L, duration).toDouble() / duration) * 100.0)
            .toInt().coerceIn(0, 100)
    }

    fun formatClock(seconds: Long): String {
        val total = seconds.coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    /** Aspect-fit dimensions bounded by maxWidth x maxHeight (never upscales beyond bounds). */
    fun posterFitSize(width: Int, height: Int, maxWidth: Int = POSTER_MAX_WIDTH, maxHeight: Int = POSTER_MAX_HEIGHT): Pair<Int, Int> {
        if (width <= 0 || height <= 0 || maxWidth <= 0 || maxHeight <= 0) return 0 to 0
        val scale = minOf(maxWidth.toDouble() / width, maxHeight.toDouble() / height, 1.0)
        val w = (width * scale).roundToInt().coerceIn(1, maxWidth)
        val h = (height * scale).roundToInt().coerceIn(1, maxHeight)
        return w to h
    }

    fun emptyContinue(): ContinueSnapshot = ContinueSnapshot(
        title = "", episode = "", position = 0, duration = 0, percent = 0,
        playing = false, hasHistory = false, statusText = "还没有观看记录",
        posterUrl = "", badgeText = "继续观看", actionLabel = "立即续播"
    )

    fun continueState(
        history: JSONArray,
        progress: JSONObject,
        liveTitle: String? = null,
        liveEpisode: String? = null,
        livePosition: Long? = null,
        liveDuration: Long? = null,
        playing: Boolean = false,
        privateMode: Boolean = false
    ): ContinueSnapshot {
        if (privateMode || history.length() == 0) return emptyContinue()
        val row = history.optJSONObject(0) ?: return emptyContinue()
        val title = row.text("vod_name").ifBlank { row.text("name") }.ifBlank { "未命名影片" }
        val identity = row.text("identity")
        val resume = progress.optJSONObject(identity)?.let(Resume::read) ?: Resume()
        val samePlaying = playing && liveTitle != null && liveTitle == title
        val position = if (samePlaying && livePosition != null) livePosition else resume.position
        val duration = if (samePlaying && liveDuration != null) liveDuration else resume.duration
        val episode = when {
            samePlaying && !liveEpisode.isNullOrBlank() -> liveEpisode
            resume.episode.isNotBlank() -> resume.episode
            else -> ""
        }
        val percent = progressPercent(position, duration)
        val seconds = (position.coerceAtLeast(0L)) / 1000L
        val status = when {
            samePlaying -> "正在播放 · $percent%"
            duration > 0L -> "上次看到 ${formatClock(seconds)} · $percent%"
            position > 0L -> "上次看到 ${formatClock(seconds)}"
            else -> "点击继续观看"
        }
        val poster = row.text("vod_pic").ifBlank { row.text("pic") }
        return ContinueSnapshot(title, episode, position.coerceAtLeast(0), duration.coerceAtLeast(0),
            percent, samePlaying, true, status,
            posterUrl = poster, badgeText = if (samePlaying) "正在播放" else "继续观看",
            actionLabel = if (samePlaying) "暂停" else "立即续播")
    }

    fun hubState(linkEnabled: Boolean, status: String, privateMode: Boolean = false, hint: String = ""): HubSnapshot {
        val clean = status.trim().ifBlank { "尚未连接电脑" }
        if (!linkEnabled) return HubSnapshot(false, "站点联动已关闭", "已关闭", badgeKind = "off",
            subtitle = if (privateMode) "隐私模式" else hint.ifBlank { "点按开启或配置站点联动" })
        val connected = clean.startsWith("已连接")
        val summary = if (connected) "已连接" else if (clean.contains("等待扫码")) "等待扫码" else "未连接"
        val kind = when {
            connected -> "connected"
            clean.contains("等待扫码") -> "wait"
            else -> "idle"
        }
        val subtitle = when {
            privateMode -> "站点联动 · $summary"
            !connected -> hint.ifBlank { "点按查看电脑联动" }
            else -> hint.ifBlank { "已联动 · 点按查看连接详情" }
        }
        return HubSnapshot(connected, if (privateMode) "站点联动 · $summary" else clean,
            summary, badgeKind = kind, subtitle = subtitle)
    }
}

object CinemaWidgets {
    private const val ACTION_CONTINUE = "widget_continue"
    private const val ACTION_OPEN = "widget_open"
    private const val TARGET_SEARCH = "search"
    private const val TARGET_HOME = "home"
    private const val TARGET_LIVE = "live"
    private const val TARGET_CHANNELS = "channels"
    private const val TARGET_LINK = "link"
    private const val TARGET_LIBRARY = "library"

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "cinema-widgets").apply { isDaemon = true }
    }

    private data class LivePlaybackMark(
        val title: String?,
        val episode: String?,
        val position: Long?,
        val duration: Long?,
        val playing: Boolean
    )

    private fun captureLivePlayback(): LivePlaybackMark {
        val service = PlaybackService.instance.value
        val item: Playback? = service?.current
        val playing = service?.playing == true && item != null && !item.live
        val main = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        val position = if (main) runCatching { service?.player?.currentPosition?.takeIf { it >= 0L } }.getOrNull() else null
        val duration = if (main) runCatching { service?.player?.duration?.takeIf { it > 0L } }.getOrNull() else null
        return LivePlaybackMark(
            title = if (playing) item?.film?.name else null,
            episode = item?.episode?.name,
            position = position,
            duration = duration,
            playing = playing
        )
    }

    fun updateAll(context: Context) {
        val app = context.applicationContext ?: context
        val live = captureLivePlayback()
        worker.execute {
            runCatching { updateContinueSync(app, live) }
            runCatching { updateHubSync(app) }
        }
    }

    internal fun updateContinueAsync(context: Context, finish: (() -> Unit)? = null) {
        val app = context.applicationContext ?: context
        val live = captureLivePlayback()
        worker.execute {
            try { runCatching { updateContinueSync(app, live) } }
            finally { finish?.invoke() }
        }
    }

    internal fun updateHubAsync(context: Context, finish: (() -> Unit)? = null) {
        val app = context.applicationContext ?: context
        worker.execute {
            try { runCatching { updateHubSync(app) } }
            finally { finish?.invoke() }
        }
    }

    private fun mainIntent(context: Context, action: String, requestCode: Int, target: String = ""): PendingIntent? {
        return runCatching {
            val intent = Intent(context, MainActivity::class.java).apply {
                this.action = action
                if (target.isNotBlank()) putExtra("widget_target", target)
                data = ("liuguang://widget/$action/" + target.ifBlank { "default" } + "/$requestCode").toUri()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            PendingIntent.getActivity(context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }.getOrNull()
    }

    private fun togglePlaybackIntent(context: Context, widgetId: Int): PendingIntent? = runCatching {
        val intent = Intent(context, PlaybackService::class.java).setAction("island_toggle")
        PendingIntent.getService(context, 7300 + widgetId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }.getOrNull()

    fun continueSnapshot(context: Context): ContinueSnapshot = continueSnapshotWith(context, captureLivePlayback())

    private fun continueSnapshotWith(context: Context, live: LivePlaybackMark): ContinueSnapshot {
        if (!cn.liuguang.cinema.platform.LegalAccess.allowed(context)) return WidgetSnapshot.emptyContinue()
        val store = runCatching { CinemaData.localVault(context) }.getOrNull() ?: return WidgetSnapshot.emptyContinue()
        if (store.flag("private")) return WidgetSnapshot.emptyContinue()
        val history = runCatching { store.array("history") }.getOrNull() ?: return WidgetSnapshot.emptyContinue()
        val progress = runCatching { store.json("progress") }.getOrNull() ?: JSONObject()
        return WidgetSnapshot.continueState(
            history, progress,
            liveTitle = live.title,
            liveEpisode = live.episode,
            livePosition = live.position,
            liveDuration = live.duration,
            playing = live.playing,
            privateMode = false
        )
    }

    fun hubSnapshot(context: Context): HubSnapshot {
        if (!cn.liuguang.cinema.platform.LegalAccess.allowed(context)) return WidgetSnapshot.hubState(false,"")
        return runCatching {
            val store = CinemaData.localVault(context)
            val privateMode = store.flag("private")
            val linkEnabled = store.flag("link.enabled")
            val status = LinkService.status.value
            val base = WidgetSnapshot.hubState(linkEnabled, status, privateMode)
            val hint = if (!privateMode && !base.connected) {
                val recent = store.array("history").optJSONObject(0)?.let { it.text("vod_name").ifBlank { it.text("name") } }.orEmpty()
                    .trim().take(24)
                if (recent.isNotBlank()) "最近观看：$recent" else "4 个快捷入口 · 点按查看联动"
            } else "4 个快捷入口 · 即点即达"
            WidgetSnapshot.hubState(linkEnabled, status, privateMode, hint)
        }.getOrElse { WidgetSnapshot.hubState(false,"") }
    }

    /** Runs on the widget worker thread only: reads Coil memory/disk cache, never performs network I/O. */
    private fun loadCachedPoster(context: Context, rawUrl: String): Bitmap? {
        if (rawUrl.isBlank()) return null
        return runCatching {
            val loader = SingletonImageLoader.get(context)
            val parsed = CoverArt.parse(rawUrl)
            val keys = listOf(parsed.key(true), parsed.key(false)).distinct()
            val memoryBitmap = keys.firstNotNullOfOrNull { key ->
                runCatching { (loader.memoryCache?.get(MemoryCache.Key(key))?.image as? BitmapImage)?.bitmap }.getOrNull()
            }
            if (memoryBitmap != null) return@runCatching roundCenterCrop(memoryBitmap)
            val disk = loader.diskCache ?: return@runCatching null
            for (key in keys) {
                val snapshot = runCatching { disk.openSnapshot(key) }.getOrNull() ?: continue
                val decoded = snapshot.use { snap ->
                    runCatching {
                        val file = snap.data.toFile()
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(file.absolutePath, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null
                        else {
                            var sample = 1
                            while (bounds.outWidth / (sample * 2) >= WidgetSnapshot.POSTER_MAX_WIDTH &&
                                bounds.outHeight / (sample * 2) >= WidgetSnapshot.POSTER_MAX_HEIGHT) sample *= 2
                            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                        }
                    }.getOrNull()
                }
                if (decoded != null) {
                    val poster = runCatching { roundCenterCrop(decoded) }.getOrNull()
                    runCatching { decoded.recycle() }
                    if (poster != null) return@runCatching poster
                }
            }
            null
        }.getOrNull()
    }

    private fun roundCenterCrop(source: Bitmap): Bitmap? {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
        val w = WidgetSnapshot.POSTER_MAX_WIDTH
        val h = WidgetSnapshot.POSTER_MAX_HEIGHT
        val scale = max(w.toFloat() / source.width, h.toFloat() / source.height)
        val cropW = (w / scale).roundToInt().coerceIn(1, source.width)
        val cropH = (h / scale).roundToInt().coerceIn(1, source.height)
        val left = ((source.width - cropW) / 2).coerceAtLeast(0)
        val top = ((source.height - cropH) / 2).coerceAtLeast(0)
        val out = createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val radius = (10f / 54f) * w
        val path = Path().apply { addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radius, radius, Path.Direction.CW) }
        canvas.clipPath(path)
        canvas.drawBitmap(source, Rect(left, top, left + cropW, top + cropH), Rect(0, 0, w, h),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        return out
    }

    fun continueViews(context: Context, widgetId: Int, snapshot: ContinueSnapshot, poster: Bitmap? = null): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_continue)
        views.setViewVisibility(R.id.widgetContinueContent, if (snapshot.hasHistory) View.VISIBLE else View.GONE)
        views.setViewVisibility(R.id.widgetContinuePosterFrame, if (snapshot.hasHistory) View.VISIBLE else View.GONE)
        views.setViewVisibility(R.id.widgetEmpty, if (snapshot.hasHistory) View.GONE else View.VISIBLE)
        val openLibrary = mainIntent(context, ACTION_OPEN, 7110 + widgetId, TARGET_LIBRARY)
        val resume = mainIntent(context, ACTION_CONTINUE, 7100 + widgetId)
        views.setOnClickPendingIntent(R.id.widgetContinueRoot, if (snapshot.hasHistory) resume ?: openLibrary else openLibrary ?: resume)
        views.setOnClickPendingIntent(R.id.widgetEmptyLibrary, openLibrary)
        if (snapshot.hasHistory) {
            if (poster != null) views.setImageViewBitmap(R.id.widgetContinuePoster, poster)
            else views.setImageViewResource(R.id.widgetContinuePoster, R.drawable.widget_poster_placeholder)
            views.setTextViewText(R.id.widgetContinueTitle, snapshot.title)
            views.setTextViewText(R.id.widgetContinueEpisode, snapshot.episode.ifBlank { "继续观看" })
            views.setTextViewText(R.id.widgetContinueStatus, snapshot.statusText)
            views.setProgressBar(R.id.widgetContinueProgress, 100, snapshot.percent, false)
            views.setTextViewText(R.id.widgetContinuePercent, "${snapshot.percent}%")
            views.setTextViewText(R.id.widgetContinueBadge, snapshot.badgeText.ifBlank { if (snapshot.playing) "正在播放" else "继续观看" })
            views.setImageViewResource(R.id.widgetContinueLiveDot, if (snapshot.playing) R.drawable.widget_dot_live else R.drawable.widget_dot_idle)
            views.setInt(R.id.widgetContinueBadgeRow, "setBackgroundResource", if (snapshot.playing) R.drawable.widget_badge_live_pill else R.drawable.widget_badge_pill)
            views.setTextColor(R.id.widgetContinueBadge,
                ContextCompat.getColor(context, if (snapshot.playing) R.color.widget_badge_live_text else R.color.widget_accent))
            views.setTextViewText(R.id.widgetContinueAction, snapshot.actionLabel.ifBlank { "立即续播" })
            val actionPi = if (snapshot.playing) togglePlaybackIntent(context, widgetId) else resume
            if (actionPi != null) views.setOnClickPendingIntent(R.id.widgetContinueAction, actionPi)
        } else {
            // RemoteViews.reapply can keep old values in a hidden subtree.
            views.setImageViewResource(R.id.widgetContinuePoster, R.drawable.widget_poster_placeholder)
            views.setTextViewText(R.id.widgetContinueTitle, "")
            views.setTextViewText(R.id.widgetContinueEpisode, "")
            views.setTextViewText(R.id.widgetContinueStatus, "")
            views.setTextViewText(R.id.widgetContinuePercent, "")
            views.setProgressBar(R.id.widgetContinueProgress, 100, 0, false)
        }
        return views
    }

    fun updateContinue(context: Context) = updateContinueAsync(context)

    private fun updateContinueSync(context: Context, live: LivePlaybackMark) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val ids = manager.getAppWidgetIds(ComponentName(context, ContinueWatchingWidgetProvider::class.java))
        if (ids.isEmpty()) return
        val snapshot = continueSnapshotWith(context, live)
        val poster = if (snapshot.hasHistory && snapshot.posterUrl.isNotBlank()) loadCachedPoster(context, snapshot.posterUrl) else null
        for (id in ids) {
            val views = continueViews(context, id, snapshot, poster)
            manager.updateAppWidget(id, views)
        }
    }

    fun hubViews(context: Context, widgetId: Int, snapshot: HubSnapshot, compact: Boolean = false): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_hub)
        views.setTextViewText(R.id.widgetHubStatus, snapshot.status)
        views.setTextViewText(R.id.widgetHubBadge, snapshot.shortStatus)
        val (dotRes, pillRes, textColor) = when (snapshot.badgeKind) {
            "connected" -> Triple(R.drawable.widget_dot_live, R.drawable.widget_badge_live_pill, R.color.widget_badge_live_text)
            "wait" -> Triple(R.drawable.widget_dot_wait, R.drawable.widget_badge_wait_pill, R.color.widget_badge_wait_text)
            else -> Triple(if (snapshot.connected) R.drawable.widget_dot_live else R.drawable.widget_dot_idle,
                R.drawable.widget_pill, R.color.widget_accent)
        }
        views.setImageViewResource(R.id.widgetHubDot, dotRes)
        views.setInt(R.id.widgetHubBadge, "setBackgroundResource", pillRes)
        views.setTextColor(R.id.widgetHubBadge, ContextCompat.getColor(context, textColor))
        val showSubtitle = !compact && snapshot.subtitle.isNotBlank()
        views.setViewVisibility(R.id.widgetHubSubtitle, if (showSubtitle) View.VISIBLE else View.GONE)
        views.setTextViewText(R.id.widgetHubSubtitle, if (showSubtitle) snapshot.subtitle else "")
        mainIntent(context, ACTION_OPEN, 7200 + widgetId, TARGET_LINK)?.let { views.setOnClickPendingIntent(R.id.widgetHubStatusRow, it) }
        mainIntent(context, ACTION_OPEN, 7210 + widgetId, TARGET_SEARCH)?.let { views.setOnClickPendingIntent(R.id.widgetHubSearch, it) }
        mainIntent(context, ACTION_OPEN, 7220 + widgetId, TARGET_HOME)?.let { views.setOnClickPendingIntent(R.id.widgetHubHome, it) }
        mainIntent(context, ACTION_OPEN, 7230 + widgetId, TARGET_LIVE)?.let { views.setOnClickPendingIntent(R.id.widgetHubLive, it) }
        mainIntent(context, ACTION_OPEN, 7240 + widgetId, TARGET_CHANNELS)?.let { views.setOnClickPendingIntent(R.id.widgetHubChannels, it) }
        return views
    }

    fun updateHub(context: Context) = updateHubAsync(context)

    private fun updateHubSync(context: Context) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val ids = manager.getAppWidgetIds(ComponentName(context, CinemaHubWidgetProvider::class.java))
        if (ids.isEmpty()) return
        val snapshot = hubSnapshot(context)
        for (id in ids) {
            val options = runCatching { manager.getAppWidgetOptions(id) }.getOrNull()
            val minHeight = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 120) ?: 120
            val views = hubViews(context, id, snapshot, compact = minHeight < 120)
            manager.updateAppWidget(id, views)
        }
    }
}
