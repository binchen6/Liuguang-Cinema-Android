package cn.liuguang.cinema.ui

import androidx.compose.runtime.staticCompositionLocalOf

/** Immutable focus anchor recalled when returning to a TV page/tab. */
data class FocusAnchor(
    val itemKey: String,
    val index: Int,
    val sectionKey: String = ""
)

/** Thread-safe bounded LRU store of TV focus anchors per page/bucket.
 * Shared singleton survives navigation and recomposition; access-order map evicts
 * only the least recently used bucket once capacity is exceeded. */
class TvFocusMemory(private val capacity: Int = 48) {
    init { require(capacity > 0) }
    private val lock = Any()
    private val buckets = object : LinkedHashMap<String, FocusAnchor>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FocusAnchor>?): Boolean =
            size > capacity
    }

    fun remember(bucket: String, key: String, index: Int, section: String = "") {
        if (bucket.isBlank() || key.isBlank()) return
        synchronized(lock) {
            buckets[bucket] = FocusAnchor(key, index.coerceAtLeast(0), section)
        }
    }

    fun recall(bucket: String): FocusAnchor? = synchronized(lock) { buckets[bucket] }

    fun clear(bucket: String) {
        synchronized(lock) { buckets.remove(bucket) }
    }

    fun clearAll() {
        synchronized(lock) { buckets.clear() }
    }

    val size: Int get() = synchronized(lock) { buckets.size }
    val maxCapacity: Int get() = capacity

    fun orderedBuckets(): List<String> = synchronized(lock) { buckets.keys.toList() }

    /** Exact itemKey match first; otherwise anchor's nearest valid index (precise fallback),
     * otherwise defaultIndex clamped to list bounds. Returns -1 for an empty list. */
    fun resolveIndex(bucket: String, itemKeys: List<String>, defaultIndex: Int = 0): Int =
        resolveAnchorIndex(recall(bucket), itemKeys, defaultIndex)

    companion object {
        val shared: TvFocusMemory by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { TvFocusMemory() }

        @JvmStatic
        fun resolveAnchorIndex(anchor: FocusAnchor?, itemKeys: List<String>, defaultIndex: Int = 0): Int {
            if (itemKeys.isEmpty()) return -1
            if (anchor != null) {
                val exact = itemKeys.indexOfFirst { it == anchor.itemKey }
                if (exact >= 0) return exact
                return anchor.index.coerceIn(0, itemKeys.lastIndex)
            }
            return defaultIndex.coerceIn(0, itemKeys.lastIndex)
        }
    }
}

internal val LocalTvFocusMemory = staticCompositionLocalOf<TvFocusMemory> { TvFocusMemory.shared }
