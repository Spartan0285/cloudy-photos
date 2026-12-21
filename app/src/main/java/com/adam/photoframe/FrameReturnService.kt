package com.adam.photoframe

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView

/**
 * Floating "return to frame" button for frames with no Home button. Implemented as an accessibility
 * service because its overlay ([WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY]) is a trusted
 * window that still shows over the system Settings / Developer-options screens — unlike an ordinary
 * app overlay, which Android force-hides there (anti-tapjacking). The chip appears only while some
 * OTHER app is in front and, when tapped, performs Home — which on these frames IS our slideshow
 * (it's the launcher). Self-enabled via root on the gift (see [CloudyApp]); enabled once in
 * Accessibility settings on frames without root.
 */
class FrameReturnService : AccessibilityService() {

    private var chip: View? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString() ?: ""
        // Hide only when one of OUR OWN activities is in front (the frame is already the frame). Show
        // over any other real app. Everything else is IGNORED (keep the current state): ambiguous
        // "android"/systemui/IME events, AND — crucially — the window event our own chip fires when
        // added (className is a plain View, not an activity), which would otherwise hide it instantly.
        when {
            pkg == packageName && cls.startsWith("com.adam.photoframe.") -> hideChip()
            pkg == packageName -> { /* our chip/overlay or a popup: keep current state */ }
            pkg == "android" || pkg == "com.android.systemui" -> { /* keep current state */ }
            pkg.contains("inputmethod") || pkg.endsWith(".ime") -> { /* keep current state */ }
            else -> showChip()
        }
    }

    override fun onInterrupt() {}
    override fun onUnbind(intent: android.content.Intent?): Boolean { hideChip(); return super.onUnbind(intent) }

    private fun showChip() {
        if (chip != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val tv = buildChip()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (28 * resources.displayMetrics.density).toInt()
        }
        try { wm.addView(tv, lp); chip = tv } catch (_: Exception) {}
    }

    private fun hideChip() {
        val v = chip ?: return
        chip = null
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Exception) {}
    }

    private fun buildChip(): View {
        val d = resources.displayMetrics.density
        fun dp(x: Int) = (x * d).toInt()
        return TextView(this).apply {
            text = "\u2302  Back to Frame"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(20), dp(12), dp(22), dp(12))
            background = GradientDrawable().apply {
                setColor(0xE6000000.toInt()); cornerRadius = dp(24).toFloat(); setStroke(dp(1), 0x40FFFFFF)
            }
            isClickable = true
            setOnClickListener { performGlobalAction(GLOBAL_ACTION_HOME) }
        }
    }

    companion object {
        const val COMPONENT = "com.adam.photoframe/com.adam.photoframe.FrameReturnService"
    }
}
