package cn.liuguang.cinema.catalog

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.lifecycle.lifecycleScope
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.ui.SiteQr
import cn.liuguang.cinema.ui.SiteQrLauncher
import androidx.lifecycle.Lifecycle
import cn.liuguang.cinema.ui.SpiderActionParser
import kotlinx.coroutines.*

/** For native site dialogs which supply only a QR bitmap, offer an optional action
 * attached to that dialog. The original code, polling and dismissal stay with the site.
 * No screen capture or system overlay. Album handoff requires explicit consent. */
@RequiresApi(29)
internal class DirectoryQrAssist(
    private val owner: DirectoryDialogActivity,
    private val hint: LoginSite?,
    private val entry: DirectoryWindow,
    private val reminders: Boolean
) {
    private var monitor: Job? = null
    private var popup: PopupWindow? = null
    private var launcher: SiteQrLauncher? = null
    private var delivered: String? = null

    private fun detach() {
        launcher?.close()
        launcher = null
        popup?.dismiss()
        popup = null
    }

    fun stop() {
        monitor?.cancel()
        monitor = null
        detach()
    }

    fun watch() {
        if (monitor?.isActive == true) return
        monitor = owner.lifecycleScope.launch {
            var lastBitmap: Bitmap? = null
            var lastImage: ImageView? = null
            var lastDrawable: Drawable? = null
            var lastRendered: Bitmap? = null
            var generation = 0
            var lastRoot: View? = null
            var detachedBehindClient = false
            try {
                while (isActive) {
                    delay(320)
                    // Our purpose dialog and the official client temporarily take focus.
                    // Retain the album copy until this site's own window actually closes.
                    val resumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    if (!resumed) {
                        if (lastRoot?.isAttachedToWindow == false && launcher != null) {
                            detach()
                            entry.clientDialogAttached(false)
                            detachedBehindClient = true
                            lastRoot = null
                            lastBitmap = null
                            lastImage = null
                            lastDrawable = null
                            lastRendered = null
                        } else if (launcher != null && lastBitmap != null &&
                            (lastImage?.isAttachedToWindow != true ||
                                !sameDrawable(lastImage,lastBitmap,lastDrawable) ||
                                lastBitmap.isRecycled ||
                                (lastDrawable is BitmapDrawable && lastBitmap.generationId != generation))) {
                            // Only compare the already displayed drawable's
                            // identity. Never decode a replacement in background.
                            detach()
                            lastBitmap = null
                            lastImage = null
                            lastDrawable = null
                            lastRendered = null
                            detachedBehindClient = true
                            lastRoot = null
                            entry.clientDialogAttached(false)
                            entry.clientDialogAttached(true)
                        }
                        // Do not inspect a background window's content. A second dialog
                        // in this process can take the place of the detached one.
                        if (detachedBehindClient && DirectoryWindow.currentActivity() === owner) {
                            val replacement = WindowInspector.getGlobalWindowViews().any {
                                it !== owner.window.decorView && it.isAttachedToWindow &&
                                    it.context.packageName == owner.packageName
                            }
                            entry.clientDialogAttached(replacement)
                        }
                        continue
                    }
                    detachedBehindClient = false
                    if (lastRoot?.isAttachedToWindow == true &&
                        launcher?.prompting == true) continue
                    val root = if (DirectoryWindow.currentActivity() === owner)
                        WindowInspector.getGlobalWindowViews().lastOrNull {
                            it !== owner.window.decorView && it.isShown && it.hasWindowFocus() &&
                                it.context.packageName == owner.packageName
                        } else null
                    if (root !== lastRoot) {
                        lastRoot = root
                        lastBitmap = null
                        lastImage = null
                        lastDrawable = null
                        lastRendered = null
                        detach()
                    }
                    if (root == null) continue
                    val nodes = views(root)
                    val candidates = nodes.filterIsInstance<ImageView>().filter {
                        it.isShown && it.width in 80..2048 && it.height in 80..2048 &&
                            it.width.toFloat() / it.height in .75f..1.33f
                    }.sortedByDescending { it.width.toLong() * it.height }
                    if (candidates.isEmpty()) { detach(); lastBitmap = null; lastDrawable = null; continue }
                    val provider = hint ?: nodes.filterIsInstance<TextView>().asSequence()
                        .mapNotNull { SpiderActionParser.detectLoginSite(it.text?.take(100)?.toString().orEmpty()) }
                        .distinct().toList().singleOrNull()
                    var matched: Triple<ImageView, Bitmap, Pair<Drawable?, Int>>? = null
                    var foundQr: SiteQr? = null
                    for (image in candidates) {
                        val drawable = image.drawable ?: continue
                        val bitmap: Bitmap?
                        var version = generation
                        if (drawable is BitmapDrawable) {
                            bitmap = drawable.bitmap
                            version = bitmap?.generationId ?: 0
                        } else if (drawable === lastDrawable && lastRendered != null &&
                            lastRendered!!.width == image.width && lastRendered!!.height == image.height) {
                            bitmap = lastRendered
                        } else {
                            bitmap = render(image, drawable)
                            if (bitmap != null) {
                                lastDrawable = drawable
                                lastRendered = bitmap
                                version = ++generation
                            }
                        }
                        if (bitmap == null || bitmap.isRecycled || bitmap.width !in 80..2048 ||
                            bitmap.height !in 80..2048 || bitmap.width.toFloat()/bitmap.height !in .75f..1.33f) continue
                        if (lastBitmap === bitmap && lastDrawable === drawable && generation == version && lastImage === image) {
                            matched = Triple(image, bitmap, drawable to version)
                            break
                        }
                        val qr = withContext(Dispatchers.Default) {
                            val readable = if (bitmap.config == Bitmap.Config.HARDWARE)
                                runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() else bitmap
                            readable?.let { SiteQr.read(it, provider) }
                        }
                        if (qr != null) {
                            matched = Triple(image, bitmap, drawable to version)
                            foundQr = qr
                            break
                        }
                    }
                    if (matched == null) { detach(); lastBitmap = null; lastDrawable = null; continue }
                    val (image, bitmap, meta) = matched
                    val (drawable, version) = meta
                    if (foundQr == null) continue // unchanged already-attached QR
                    detach()
                    lastBitmap = bitmap
                    lastImage = image
                    lastDrawable = drawable
                    generation = version
                    if (valid(root,image,bitmap,version,drawable)) offer(root,image,bitmap,version,drawable,foundQr)
                    else lastBitmap = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Vendor window inspectors and custom drawables must not crash the host window.
            } finally { detach() }
        }
    }

    private fun views(root: View): List<View> {
        val result = ArrayList<View>()
        result += root
        var i = 0
        while (i < result.size && result.size < 256) {
            val group = result[i++] as? ViewGroup ?: continue
            repeat(minOf(group.childCount,256-result.size)) { result.add(group.getChildAt(it)) }
        }
        return result
    }

    private fun sameDrawable(image: ImageView?, bitmap: Bitmap?, drawable: Drawable?): Boolean =
        when (drawable) {
            is BitmapDrawable -> drawable.bitmap === bitmap
            null -> false
            else -> image?.drawable === drawable
        }

    private fun render(image: ImageView, drawable: Drawable): Bitmap? = runCatching {
        val width = image.width
        val height = image.height
        if (width !in 80..2048 || height !in 80..2048) return@runCatching null
        val bitmap = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        val previous = Rect(drawable.bounds)
        drawable.setBounds(0,0,width,height)
        drawable.draw(canvas)
        drawable.setBounds(previous)
        bitmap
    }.getOrNull()

    private fun valid(root: View, image: ImageView, bitmap: Bitmap, version: Int, drawable: Drawable?): Boolean =
        !owner.isDestroyed && !owner.isFinishing && DirectoryWindow.currentActivity() === owner &&
            root.hasWindowFocus() && image.isAttachedToWindow && image.isShown &&
            sameDrawable(image,bitmap,drawable) &&
            !bitmap.isRecycled && (drawable !is BitmapDrawable || bitmap.generationId == version)

    private fun offer(root: View, image: ImageView, bitmap: Bitmap, version: Int, drawable: Drawable?, qr: SiteQr) {
        if (!qr.readable) return
        entry.qrObserved()
        val density = owner.resources.displayMetrics.density
        fun dp(size: Int) = (size * density).toInt()
        val screenRect = Rect().also { owner.window.decorView.getWindowVisibleDisplayFrame(it) }
        val imgLoc = IntArray(2).also { image.getLocationOnScreen(it) }
        val rootLoc = IntArray(2).also { root.getLocationOnScreen(it) }
        val screen = QrBounds(screenRect.left, screenRect.top, screenRect.right, screenRect.bottom)
        val qrRect = QrBounds(imgLoc[0], imgLoc[1], imgLoc[0] + image.width, imgLoc[1] + image.height)
        val rootRect = QrBounds(rootLoc[0], rootLoc[1], rootLoc[0] + root.width, rootLoc[1] + root.height)
        val sender = SiteQrLauncher(owner, qr, valid = {
            root.isAttachedToWindow && image.isAttachedToWindow && image.isShown &&
                DirectoryWindow.currentActivity() === owner &&
                sameDrawable(image, bitmap, drawable) &&
                !bitmap.isRecycled && (drawable !is BitmapDrawable || bitmap.generationId == version)
        }, reminders = { reminders }, beforeLaunch = entry::beforeClient,
            delivered = { delivered = qr.fingerprint }, aborted = entry::leaveClient)
        val popupH = dp(48)
        val gapPx = dp(20)
        val edgePx = dp(12)
        val maxPopupW = (screen.width - edgePx * 2).coerceAtLeast(dp(120))
        val action = Button(owner, null, android.R.attr.borderlessButtonStyle).apply {
            id = cn.liuguang.cinema.R.id.site_qr_client
            text = if (delivered != null && delivered != qr.fingerprint) "再次扫码 · ${qr.button}" else qr.button
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(dp(22), 0, dp(22), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xff245cc4.toInt())
            }
            setOnClickListener { if (valid(root, image, bitmap, version, drawable)) sender.open() }
        }
        action.measure(
            View.MeasureSpec.makeMeasureSpec(maxPopupW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(popupH, View.MeasureSpec.EXACTLY)
        )
        val popupW = action.measuredWidth.coerceIn(dp(112), maxPopupW)
        val placement = computeQrAssistPlacement(
            screen = screen,
            rootRect = rootRect,
            qrRect = qrRect,
            popupWidth = popupW,
            popupHeight = popupH,
            gapPx = gapPx,
            edgePx = edgePx
        )
        if (placement == null) {
            sender.close()
            return
        }
        // Use absolute screen coordinates (isAttachedInDecor=false + isClippedToScreen=true) so the
        // popup is NEVER clamped inside a compact centered dialog window over the QR code.
        fun createWindow(): PopupWindow = PopupWindow(action, popupW, popupH, false).apply {
            elevation = dp(5).toFloat()
            isAttachedInDecor = false
            isClippingEnabled = true
            setIsClippedToScreen(true)
        }
        val quietMargin = dp(8)
        fun showGuarded(anchor: View, allowDecorFallback: Boolean) {
            val window = createWindow()
            if (runCatching { window.showAtLocation(anchor, Gravity.TOP or Gravity.START, placement.first, placement.second) }.isFailure) {
                if (allowDecorFallback && anchor !== owner.window.decorView) {
                    showGuarded(owner.window.decorView, allowDecorFallback = false)
                } else {
                    sender.close()
                }
                return
            }
            launcher = sender
            popup = window
            // Post-layout real-screen non-overlap guard: if any vendor/TV WindowManager still forces
            // the popup to intersect the QR quiet zone, re-anchor onto the full-screen Activity decor
            // view once; if still overlapping, dismiss immediately so the QR remains 100% scannable.
            action.post {
                if (popup !== window || !window.isShowing || !action.isAttachedToWindow || !image.isAttachedToWindow) return@post
                val pLoc = IntArray(2).also { action.getLocationOnScreen(it) }
                val qLoc = IntArray(2).also { image.getLocationOnScreen(it) }
                val actualPopup = QrBounds(pLoc[0], pLoc[1], pLoc[0] + action.width.coerceAtLeast(popupW), pLoc[1] + action.height.coerceAtLeast(popupH))
                val paddedQr = QrBounds(qLoc[0] - quietMargin, qLoc[1] - quietMargin, qLoc[0] + image.width + quietMargin, qLoc[1] + image.height + quietMargin)
                if (boundsOverlap(actualPopup, paddedQr)) {
                    runCatching { window.dismiss() }
                    if (popup === window) popup = null
                    if (allowDecorFallback && anchor !== owner.window.decorView) {
                        showGuarded(owner.window.decorView, allowDecorFallback = false)
                    } else {
                        detach()
                    }
                }
            }
        }
        showGuarded(root, allowDecorFallback = true)
    }
}

internal data class QrBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

internal fun boundsOverlap(a: QrBounds, b: QrBounds): Boolean =
    a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top

/** Compute absolute screen (x, y) coordinates for the QR assist pill strictly outside the QR code
 * and any compact framing dialog border. Returns null when no non-overlapping slot fits on screen. */
internal fun computeQrAssistPlacement(
    screen: QrBounds,
    rootRect: QrBounds,
    qrRect: QrBounds,
    popupWidth: Int,
    popupHeight: Int,
    gapPx: Int,
    edgePx: Int
): Pair<Int, Int>? {
    if (popupWidth <= 0 || popupHeight <= 0 || qrRect.width <= 0 || qrRect.height <= 0) return null
    val compactMargin = gapPx * 3
    val avoidTop = if (rootRect.top <= qrRect.top && qrRect.top - rootRect.top <= compactMargin) rootRect.top else qrRect.top
    val avoidBottom = if (rootRect.bottom >= qrRect.bottom && rootRect.bottom - qrRect.bottom <= compactMargin) rootRect.bottom else qrRect.bottom
    val avoidLeft = if (rootRect.left <= qrRect.left && qrRect.left - rootRect.left <= compactMargin) rootRect.left else qrRect.left
    val avoidRight = if (rootRect.right >= qrRect.right && rootRect.right - qrRect.right <= compactMargin) rootRect.right else qrRect.right
    val minX = screen.left + edgePx
    val maxX = screen.right - edgePx - popupWidth
    val minY = screen.top + edgePx
    val maxY = screen.bottom - edgePx - popupHeight
    if (maxX < minX || maxY < minY) return null

    val quiet = (gapPx / 2).coerceAtLeast(1)
    val paddedQr = QrBounds(qrRect.left - quiet, qrRect.top - quiet, qrRect.right + quiet, qrRect.bottom + quiet)
    val centeredX = (qrRect.centerX - popupWidth / 2).coerceIn(minX, maxX)
    val centeredY = (qrRect.centerY - popupHeight / 2).coerceIn(minY, maxY)

    val candidates = listOf(
        centeredX to (avoidBottom + gapPx),
        centeredX to (avoidTop - gapPx - popupHeight),
        (avoidRight + gapPx) to centeredY,
        (avoidLeft - gapPx - popupWidth) to centeredY
    )
    for ((x, y) in candidates) {
        if (x < minX || x > maxX || y < minY || y > maxY) continue
        val rect = QrBounds(x, y, x + popupWidth, y + popupHeight)
        if (!boundsOverlap(rect, paddedQr)) return x to y
    }
    return null
}
