package com.adam.photoframe

import android.app.Application

/**
 * App-wide startup. On a rooted frame (the gift) we self-enable the return-to-frame accessibility
 * service so its floating "Back to Frame" button works with zero manual setup — these frames have no
 * Home button, so leaving the app (e.g. into system Settings) would otherwise strand the user. On a
 * frame without root it's enabled once in Accessibility settings instead. No-op off root.
 */
class CloudyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Thread {
            try { UpdateChecker.enableA11yService(FrameReturnService.COMPONENT) } catch (_: Exception) {}
        }.start()
    }
}
