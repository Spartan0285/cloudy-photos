package com.adam.photoframe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.util.AttributeSet
import android.view.View

/**
 * Always-on iOS-style Wi-Fi glyph for the top-right of the frame: a three-arc fan over a dot, the
 * arcs filled to match the current signal strength. Reads [WifiManager] on a light poll while
 * attached (no location permission needed — signal strength, unlike SSID, doesn't require it). Drawn
 * white with a soft shadow so it stays legible over any photo. Not a button; purely informational.
 */
class WifiSignalView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null)
    : View(context, attrs) {

    private val appCtx = context.applicationContext
    private val wifi = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var bars = 0            // 0..2 active arcs (iOS three-tier: base + 2 arcs)
    private var connected = false   // Wi-Fi is the active network

    private val on = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val off = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x59FFFFFF; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val dotOn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.FILL_AND_STROKE; strokeJoin = Paint.Join.ROUND
    }
    private val dotOff = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x59FFFFFF; style = Paint.Style.FILL_AND_STROKE; strokeJoin = Paint.Join.ROUND
    }


    private val poll = object : Runnable {
        override fun run() { refresh(); postDelayed(this, 10_000) }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh(); postDelayed(poll, 10_000) }
    override fun onDetachedFromWindow() { removeCallbacks(poll); super.onDetachedFromWindow() }

    /** Re-read the current signal; call externally (e.g. on resume / when chrome appears) for an
     *  immediate update. Detects connection via [ConnectivityManager] (the active network's WIFI
     *  transport) rather than WifiInfo.networkId, which Android 11 reports as -1 for apps without
     *  location even when connected — that was leaving the glyph grey with no bars. Strength comes
     *  from NetworkCapabilities.signalStrength (dBm), falling back to WifiInfo.rssi; neither is
     *  location-gated. */
    fun refresh() {
        var newBars = 0
        var newConnected = false
        try {
            val net = cm?.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                newConnected = true
                var rssi = if (Build.VERSION.SDK_INT >= 29) caps.signalStrength else Int.MIN_VALUE
                if (rssi == Int.MIN_VALUE || rssi == 0) {
                    @Suppress("DEPRECATION")
                    rssi = wifi?.connectionInfo?.rssi ?: -127
                }
                if (rssi > -127) {
                    @Suppress("DEPRECATION")
                    newBars = WifiManager.calculateSignalLevel(rssi, 3).coerceIn(0, 2)
                }
            }
        } catch (_: Exception) { /* keep last known */ }
        if (newBars != bars || newConnected != connected) {
            bars = newBars; connected = newConnected; invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = (width - paddingLeft - paddingRight).toFloat()
        val h = (height - paddingTop - paddingBottom).toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = paddingLeft + w / 2f
        val baseY = paddingTop + h * 0.80f   // the base wedge sits near the bottom; arcs fan up
        // Draw the glyph ~2% smaller than the box so it visually matches the duration/brightness icons.
        val sc = canvas.save()
        canvas.scale(0.98f, 0.98f, cx, paddingTop + h * 0.5f)
        val stroke = h * 0.11f
        on.strokeWidth = stroke; off.strokeWidth = stroke
        // base: a small filled fan-segment at the arcs' focal point (iOS's lowest tier)
        val basePaint = if (connected) dotOn else dotOff
        basePaint.strokeWidth = h * 0.05f
        val rb = h * 0.13f
        val rect = android.graphics.RectF(cx - rb, baseY - rb, cx + rb, baseY + rb)
        val path = android.graphics.Path().apply { moveTo(cx, baseY); arcTo(rect, 230f, 80f); close() }
        canvas.drawPath(path, basePaint)
        // two nested arcs opening upward
        val radii = floatArrayOf(h * 0.33f, h * 0.57f)
        for (i in radii.indices) {
            val r = radii[i]
            val rect = RectF(cx - r, baseY - r, cx + r, baseY + r)
            canvas.drawArc(rect, 230f, 80f, false, if (connected && i < bars) on else off)
        }
        canvas.restoreToCount(sc)
    }
}
