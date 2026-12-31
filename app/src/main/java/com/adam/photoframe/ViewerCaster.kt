package com.adam.photoframe

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import coil.imageLoader
import coil.request.ImageRequest
import com.adam.photoframe.airplay.AirPlayDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Browse-and-cast glue shared by the full-screen viewers (Library grid + Album). Adds an AirPlay
 * button that opens a dark liquid-glass receiver dropdown, then streams whatever page you're viewing
 * to the TV with NO cover — the TV follows your swipes. Wraps [CastController]; the host just supplies
 * the current photo and (for a video page) the player's TextureView.
 *
 * Host wiring: button `setOnClickListener { onAirplayClick() }` + `updateButton()` once in setup;
 * `onPageChanged()` from onPageSelected; `onBackPressed()` first in the activity's back handler;
 * `teardown()` from closeViewer and onDestroy.
 */
class ViewerCaster(
    private val act: AppCompatActivity,
    private val root: ViewGroup,
    private val airplayBtn: ImageView,
    private val slideSeconds: Int,
    private val currentPhoto: () -> Photo?,
    private val currentTexture: () -> TextureView?,
    private val videoAspect: () -> Float?,   // current clip's width/height, to crop off the player's bars
    private val chromeLight: () -> Boolean = { false },   // viewer chrome theme: light => black resting icon
) {
    private val cast = CastController(act, root)
    private var pump: Job? = null
    private var picker: View? = null
    private var pickerCard: View? = null

    val casting: Boolean get() = cast.casting

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    fun onAirplayClick() { if (cast.casting) stop() else showPicker() }   // a second tap dismisses the dropdown

    fun updateButton() {
        // Casting => accent blue (reads on both themes). At rest, follow the chrome: white on the dark
        // viewer, black in light mode (never a bare white that vanishes on a white background).
        airplayBtn.imageTintList = android.content.res.ColorStateList.valueOf(
            if (cast.casting) Theme.accent else Theme.icon(chromeLight()))
    }

    /** Call from onPageSelected (after the video sync), so the TV follows the swipe. */
    fun onPageChanged() = castCurrentPage()

    fun stop() { cast.stop(); pump?.cancel(); cast.stopDiscovery(); updateButton(); dismissPicker() }

    /** First line of the activity's back handler: true = consumed (the dropdown was open). */
    fun onBackPressed(): Boolean { if (picker != null) { dismissPicker(); return true }; return false }

    /** From closeViewer / onDestroy: leaving the browse context ends the cast. */
    fun teardown() { dismissPicker(); if (cast.casting) stop() }

    private suspend fun jpeg(): ByteArray? {
        val photo = currentPhoto() ?: return null
        val frame = if (photo.isVideo) currentTexture()?.castPreview() else null
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            val bitmap = frame ?: runCatching {
                val request = ImageRequest.Builder(act).data(OfflinePhotos.local(act, photo) ?: photo.fallbackUri ?: photo.uri)
                    .allowHardware(false).size(1280).memoryCacheKey("${photo.cacheId}:disp").build()
                (act.imageLoader.execute(request).drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
            }.getOrNull()
            castJpeg(act, photo.id, bitmap)
        }
    }

    /** Push the current page to the TV: a photo bitmap, or (for a video) start the frame pump. */
    private fun castCurrentPage() {
        if (!cast.casting) return
        pump?.cancel()
        val p = currentPhoto()
        cast.endVideo()
        if (p != null && p.isVideo) {
            // Show THIS clip's poster on the TV immediately, so a video page never sits on the previous
            // slide while we wait for frames; the pump replaces it with live video once it arrives.
            sendPoster(p)
            // Re-fetch the surface each tick: right after a swipe the player's TextureView may not be
            // attached/available yet, so capturing it once (and bailing) would never start the pump.
            pump = act.lifecycleScope.launch(Dispatchers.Default) {
                var sent = 0; var waited = 0
                while (isActive && cast.casting) {
                    try {
                        val texture = currentTexture()
                        val tw = texture?.width ?: 0; val th = texture?.height ?: 0
                        if (texture != null && texture.isAvailable && tw > 0 && th > 0) {
                            val s = 720f / maxOf(tw, th)
                            val cap = texture.getBitmap(maxOf(2, (tw * s).toInt()), maxOf(2, (th * s).toInt()))
                            if (cap != null) {
                                val frame = com.adam.photoframe.airplay.cropVideoFrameToContent(cap, videoAspect())
                                cast.sendVideoFrame(frame)
                                frame.recycle(); if (frame !== cap) cap.recycle()
                                if (sent == 0) android.util.Log.i("AirPlay2", "pump: first frame ${tw}x$th")
                                sent++
                            } else if (waited % 10 == 0) android.util.Log.w("AirPlay2", "pump: getBitmap null ${tw}x$th")
                        } else if (waited % 10 == 0) {
                            android.util.Log.i("AirPlay2", "pump waiting tex=${texture != null} avail=${texture?.isAvailable} ${tw}x$th")
                        }
                        if (texture == null || !texture.isAvailable || tw <= 0 || th <= 0) waited++
                    } catch (t: Throwable) { android.util.Log.w("AirPlay2", "pump err ${t.message}") }
                    delay(90)
                }
            }
        } else if (p != null) {
            sendPoster(p)
        }
    }

    /** Push [p]'s still image to the TV: the SAME medium derivative the viewer shows, loaded as a
     *  software bitmap (allowHardware false — the canvas encoder draws on a software Canvas and can't
     *  read a HW bitmap). Hits Coil's cache when the page is on screen, so the TV updates on swipe. */
    private fun sendPoster(p: Photo) {
        val wantId = p.id
        val req = ImageRequest.Builder(act)
            .data(p.fallbackUri ?: p.uri).allowHardware(false).size(1280)
            .memoryCacheKey("${p.cacheId}:disp")
            .target(onSuccess = { d ->
                if (cast.casting && currentPhoto()?.id == wantId)   // swipes can race
                    cast.sendPhoto((d as? android.graphics.drawable.BitmapDrawable)?.bitmap, null)
            }, onError = {})
            .build()
        act.imageLoader.enqueue(req)
    }

    /** Dark liquid-glass receiver dropdown anchored under the AirPlay button (no Android dialog). */
    private fun showPicker() {
        if (picker != null) { dismissPicker(); return }
        val scrim = FrameLayout(act).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            isClickable = true; isFocusable = true
            setOnClickListener { dismissPicker() }
        }
        val card = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(8), dp(10), dp(8), dp(8))
            Glass.frostCard(this, false)   // canonical frosted card (fill/rim/radius/lift) — matches the morph
            isClickable = true   // taps inside the card don't fall through to the scrim
            alpha = 0f           // hidden until growFromAnchor positions it (no top-left flash)
        }
        card.addView(MenuCard.titleView(act, "AirPlay"))   // canonical 20sp semibold heading
        val listHolder = android.widget.LinearLayout(act).apply { orientation = android.widget.LinearLayout.VERTICAL }
        card.addView(listHolder)
        fun render() {
            listHolder.removeAllViews()
            if (cast.devices.isEmpty()) listHolder.addView(statusRow("Searching for receivers\u2026"))
            else for (d in cast.devices.values) listHolder.addView(deviceRow(d) {
                if (cast.casting && cast.castingName == d.name) { stop(); dismissPicker() }
                else act.lifecycleScope.launch {
                    val image = jpeg()
                    if (picker !== scrim || cast.connecting != null) return@launch
                    cast.connect(d, image, slideSeconds,
                    onState = { render() },
                    onConnected = { updateButton(); castCurrentPage(); dismissPicker() },
                    onFailed = { IosToast.show(act, it); render() },
                    showOverlay = false)
                }
            })
        }
        scrim.addView(card, FrameLayout.LayoutParams(dp(300), WRAP).apply { gravity = Gravity.TOP or Gravity.START })
        root.addView(scrim)
        picker = scrim; pickerCard = card
        // Grow the card out of the toolbar capsule's footprint — the Frame's toolbar->card morph.
        val anchor = (airplayBtn.parent as? View) ?: airplayBtn
        card.post { MenuCard.growFromAnchor(card, anchor) }
        cast.startDiscovery { render() }
        render()
    }

    private fun dismissPicker() {
        if (!cast.casting) cast.stopDiscovery()
        val scrim = picker; val card = pickerCard
        picker = null; pickerCard = null
        if (scrim == null) return
        val anchor = (airplayBtn.parent as? View) ?: airplayBtn
        if (card != null) {
            scrim.isClickable = false   // no second dismiss mid-animation
            MenuCard.shrinkToAnchor(card, anchor) { root.removeView(scrim) }
        } else root.removeView(scrim)
    }

    private fun statusRow(text: String) = android.widget.TextView(act).apply {
        this.text = text; setTextColor(0xB3FFFFFF.toInt())
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
        try { typeface = androidx.core.content.res.ResourcesCompat.getFont(act, R.font.sf_pro_text_semibold) } catch (_: Exception) {}
        setPadding(dp(18), dp(14), dp(18), dp(14))   // match the Frame's AirPlay status row
    }

    private fun deviceRow(d: AirPlayDevice, onTap: () -> Unit): View {
        val castingThis = cast.casting && cast.castingName == d.name
        val connecting = cast.connecting == d.name
        return android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(16), dp(11)); isEnabled = d.isResolved   // canonical MenuCard.row metrics
            background = ContextCompat.getDrawable(context, R.drawable.menu_row)
            isSoundEffectsEnabled = false
            val lead: View = if (connecting) android.widget.ProgressBar(act).apply {
                isIndeterminate = true
                indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            } else ImageView(act).apply {
                setImageResource(R.drawable.ic_airplay)
                imageTintList = android.content.res.ColorStateList.valueOf(if (castingThis) Theme.accent else Color.WHITE)
            }
            addView(lead, android.widget.LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(android.widget.TextView(act).apply {
                text = d.name
                setTextColor(if (castingThis) Theme.accent else Color.WHITE)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 19f)
                try { typeface = androidx.core.content.res.ResourcesCompat.getFont(act, R.font.sf_pro_text_regular) } catch (_: Exception) {}
            }, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
            setOnClickListener {
                if (!d.isResolved || cast.connecting != null) return@setOnClickListener
                onTap()
            }
        }
    }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}

internal fun castJpeg(ctx: android.content.Context, id: String, source: android.graphics.Bitmap?): ByteArray? {
    if (source != null) runCatching {
        val bytes = java.io.ByteArrayOutputStream()
        if (source.compress(android.graphics.Bitmap.CompressFormat.JPEG, 87, bytes)) return bytes.toByteArray()
    }
    return runCatching { ThumbStore.file(ctx, id).takeIf { it.length() > 0 }?.readBytes() }.getOrNull()
}

internal fun TextureView.castPreview(): android.graphics.Bitmap? {
    if (!isAvailable || width == 0 || height == 0) return null
    val scale = minOf(1f, 768f / maxOf(width, height))
    return runCatching { getBitmap(maxOf(1, (width * scale).toInt()), maxOf(1, (height * scale).toInt())) }.getOrNull()
}
