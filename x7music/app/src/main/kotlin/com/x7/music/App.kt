package com.x7.music

import android.app.Application
import android.webkit.WebView
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.request.allowRgb565
import com.x7.music.data.Account
import com.x7.music.data.Catalog
import android.util.Log
import timber.log.Timber

/** Created in both processes, so it does next to nothing: what a process needs is made when it is first used. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Timber.plant(object : Timber.DebugTree() {
            override fun isLoggable(tag: String?, priority: Int) = BuildConfig.DEBUG || priority >= Log.INFO
        })
        // Two processes may not share a browser's files.
        if (getProcessName().endsWith(":login")) WebView.setDataDirectorySuffix("login")
        if (getProcessName() != packageName) return
        Catalog.setLocale()
        Account.initialize(this)
        SingletonImageLoader.setSafe { context ->
            ImageLoader.Builder(context)
                .memoryCache { MemoryCache.Builder().maxSizeBytes(40L * 1024 * 1024).build() }
                .diskCache { DiskCache.Builder().directory(cacheDir.resolve("covers")).maxSizeBytes(150L * 1024 * 1024).build() }
                .allowRgb565(true)
                .build()
        }
    }
}
