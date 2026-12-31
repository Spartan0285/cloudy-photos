package com.adam.photoframe

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory

/**
 * App-wide startup. On a rooted frame (the gift) we self-enable the return-to-frame accessibility
 * service so its floating "Back to Frame" button works with zero manual setup — these frames have no
 * Home button, so leaving the app (e.g. into system Settings) would otherwise strand the user. On a
 * frame without root it's enabled once in Accessibility settings instead. No-op off root.
 *
 * Also provides the app-wide Coil ImageLoader (used by every `.load` in the grid/album/viewer screens)
 * with a large disk cache and header-independent caching, so thumbnails/photos persist across the
 * ~20-min expiry of CloudKit's URL tokens instead of being re-downloaded on every visit.
 */
class CloudyApp : Application(), ImageLoaderFactory {
    val repository by lazy { PhotoRepository(this) }
    val slideshowLoader by lazy {
        ImageLoader.Builder(this).crossfade(false).allowHardware(false).respectCacheHeaders(false)
            .memoryCache { coil.memory.MemoryCache.Builder(this).maxSizePercent(0.25).build() }
            .diskCache {
                coil.disk.DiskCache.Builder().directory(Storage.photoCacheDir(this))
                    .maxSizeBytes(1024L * 1024 * 1024).build()
            }.build()
    }

    override fun onCreate() {
        super.onCreate()
        Thread {
            try { UpdateChecker.enableA11yService(FrameReturnService.COMPONENT) } catch (_: Exception) {}
        }.start()
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .crossfade(true)
            .respectCacheHeaders(false)
            .memoryCache { coil.memory.MemoryCache.Builder(this).maxSizePercent(0.20).build() }
            .diskCache {
                coil.disk.DiskCache.Builder()
                    .directory(Storage.imageCacheDir(this))   // SD card if roomier, else internal
                    .maxSizeBytes(512L * 1024 * 1024)   // 512 MB
                    .build()
            }
            .build()
}
