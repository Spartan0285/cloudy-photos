package com.adam.photoframe

import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/** Silence the system "tap" click sound for this view and all its descendants. */
fun View.silenceTapSounds() {
    isSoundEffectsEnabled = false
    if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).silenceTapSounds()
}

/** Show grouped reaction emoji ("❤️ 3  👍") in [view], or hide it when there are none. */
fun showReactions(view: TextView, reactions: List<Reaction>?) {
    if (reactions.isNullOrEmpty()) { view.visibility = View.GONE; return }
    view.text = reactions.groupingBy { it.emoji }.eachCount().entries
        .joinToString("   ") { (e, c) -> if (c > 1) "$e $c" else e }
    view.visibility = View.VISIBLE
}
