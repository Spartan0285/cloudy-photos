package com.adam.photoframe

import android.view.View
import android.view.ViewGroup

/** Silence the system "tap" click sound for this view and all its descendants. */
fun View.silenceTapSounds() {
    isSoundEffectsEnabled = false
    if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).silenceTapSounds()
}
