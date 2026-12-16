package com.example.data.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.example.util.NetworkUtils
import okhttp3.OkHttpClient
import java.io.File

@OptIn(UnstableApi::class)
object PlayerMediaCache {

    const val MAX_CACHE_BYTES = 25L * 1024L * 1024L

    @Volatile
    private var simpleCache: SimpleCache? = null

    fun getCache(context: Context): SimpleCache {
        return simpleCache ?: synchronized(this) {
            simpleCache ?: run {
                val appContext = context.applicationContext
                val cacheDir = File(appContext.cacheDir, "anilab_video_cache").apply { mkdirs() }
                SimpleCache(
                    cacheDir,
                    LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES),
                    StandaloneDatabaseProvider(appContext)
                ).also { cache ->
                    trimCacheToLimit(cache, MAX_CACHE_BYTES)
                    simpleCache = cache
                }
            }
        }
    }

    internal fun trimCacheToLimit(cache: SimpleCache, maxBytes: Long = MAX_CACHE_BYTES) {
        runCatching {
            if (cache.cacheSpace <= maxBytes) return
            val keysByAge = cache.keys.map { key ->
                val oldestTouch = cache.getCachedSpans(key)
                    .minOfOrNull { it.lastTouchTimestamp } ?: 0L
                key to oldestTouch
            }.sortedBy { it.second }

            for ((key, _) in keysByAge) {
                if (cache.cacheSpace <= maxBytes) break
                cache.removeResource(key)
            }
        }
    }

    fun isLocalUri(uri: Uri?): Boolean {
        val scheme = uri?.scheme?.lowercase()
        return scheme == null || scheme in setOf("file", "content", "asset", "android.resource")
    }

    fun buildDataSourceFactory(
        context: Context,
        okHttpClient: OkHttpClient,
        referer: String = ""
    ): DataSource.Factory {
        val headers = LinkedHashMap<String, String>()
        if (referer.isNotBlank()) {
            headers["Referer"] = referer
            val origin = NetworkUtils.originFromUrl(referer)
            if (origin.isNotBlank()) headers["Origin"] = origin
        }
        val okHttpFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
            .apply {
                if (headers.isNotEmpty()) {
                    setDefaultRequestProperties(headers)
                }
            }
        val defaultFactory = DefaultDataSource.Factory(context.applicationContext, okHttpFactory)
        val cacheFactory = CacheDataSource.Factory()
            .setCache(getCache(context))
            .setUpstreamDataSourceFactory(defaultFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        return DataSource.Factory {
            RoutingCacheDataSource(
                directDataSource = defaultFactory.createDataSource(),
                cachedDataSource = cacheFactory.createDataSource()
            )
        }
    }

    private class RoutingCacheDataSource(
        private val directDataSource: DataSource,
        private val cachedDataSource: DataSource
    ) : DataSource {
        private var activeSource: DataSource? = null
        private val transferListeners = mutableListOf<TransferListener>()

        override fun addTransferListener(transferListener: TransferListener) {
            transferListeners += transferListener
            directDataSource.addTransferListener(transferListener)
            cachedDataSource.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val target = if (isLocalUri(dataSpec.uri)) directDataSource else cachedDataSource
            activeSource = target
            return target.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            return activeSource?.read(buffer, offset, length) ?: -1
        }

        override fun getUri(): Uri? = activeSource?.uri

        override fun getResponseHeaders(): Map<String, List<String>> {
            return activeSource?.responseHeaders ?: emptyMap()
        }

        override fun close() {
            try {
                activeSource?.close()
            } finally {
                activeSource = null
            }
        }
    }
}
