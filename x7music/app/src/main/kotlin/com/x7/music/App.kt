package com.x7.music

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.util.Log
import android.webkit.WebView
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.request.allowRgb565
import com.x7.music.data.Account
import com.x7.music.data.Catalog
import com.x7.music.ui.Tint
import timber.log.Timber

/** Created in both processes, so it does next to nothing: what a process needs is made when it is first used. */
class App : Application() {
    private var uiProcess = false

    override fun onCreate() {
        super.onCreate()
        Timber.plant(object : Timber.DebugTree() {
            override fun isLoggable(tag: String?, priority: Int) = BuildConfig.DEBUG || priority >= Log.INFO
        })
        // Two processes may not share a browser's files.
        if (getProcessName().endsWith(":login")) WebView.setDataDirectorySuffix("login")
        if (getProcessName() != packageName) return
        uiProcess = true
        Perf.init(this)
        Catalog.setLocale()
        Account.initialize(this)
        SingletonImageLoader.setSafe { context ->
            val dm = context.resources.displayMetrics
            val screenBytes = dm.widthPixels.coerceAtLeast(720).toLong() * dm.heightPixels.coerceAtLeast(720) * 4L
            val memClass = context.getSystemService(ActivityManager::class.java)?.memoryClass ?: 64
            ImageLoader.Builder(context)
                .memoryCache { MemoryCache.Builder().maxSizeBytes(Perf.memoryCacheBytes(memClass, screenBytes)).build() }
                .diskCache { DiskCache.Builder().directory(cacheDir.resolve("covers")).maxSizeBytes(Perf.diskCacheBytes()).build() }
                .allowRgb565(true)
                .build()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!uiProcess) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            SingletonImageLoader.get(this).memoryCache?.clear()
            Tint.clear()
        }
        // Not >=: the levels above it also come each time the app is merely hidden.
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ) {
            Perf.downgrade("mem_$level")
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (!uiProcess) return
        SingletonImageLoader.get(this).memoryCache?.clear()
        Tint.clear()
        Perf.downgrade("low_mem")
    }
}
