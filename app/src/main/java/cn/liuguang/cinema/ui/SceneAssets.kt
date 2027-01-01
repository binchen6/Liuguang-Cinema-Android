package cn.liuguang.cinema.ui

import android.app.ActivityManager
import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object SceneAssets {
    private val tokenLock = Mutex()
    @Volatile private var tokenCache: JSONObject? = null
    private val bitmaps = object : LinkedHashMap<String, ImageBitmap>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>) = size > 12
    }
    private val bitmapLocks = ConcurrentHashMap<String, Mutex>()
    private val warming = AtomicBoolean()

    fun peekTokens(): JSONObject? = tokenCache

    suspend fun tokens(context: Context): JSONObject = tokenCache ?: tokenLock.withLock {
        tokenCache ?: readTokens(context.applicationContext).also { tokenCache = it }
    }

    private fun readTokens(context: Context): JSONObject =
        context.assets.open("tokens.json").bufferedReader().use { JSONObject(it.readText()) }

    fun peekBackdrop(name: String): ImageBitmap? = synchronized(bitmaps) { bitmaps[name] }

    suspend fun backdrop(context: Context, name: String): ImageBitmap? = peekBackdrop(name)
        ?: bitmapLocks.getOrPut(name) { Mutex() }.withLock {
            peekBackdrop(name) ?: withContext(Dispatchers.IO) {
                runCatching {
                    context.applicationContext.assets.open("scenes/$name.webp").use {
                        BitmapFactory.decodeStream(it)?.asImageBitmap()
                    }
                }.getOrNull()?.also { bitmap ->
                    synchronized(bitmaps) { bitmaps[name] = bitmap }
                }
            }
        }

    @OptIn(DelicateCoroutinesApi::class)
    fun prewarm(context: Context) {
        if (!warming.compareAndSet(false, true)) return
        val app = context.applicationContext
        GlobalScope.launch(Dispatchers.IO) {
            tokens(app)
            val memory = app.getSystemService(ActivityManager::class.java)
            if (!memory.isLowRamDevice) {
                for (name in listOf("theatre", "solstice", "aurora", "screening")) backdrop(app, name)
            }
        }
    }
}
