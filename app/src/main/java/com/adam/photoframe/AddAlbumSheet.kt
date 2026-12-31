package com.adam.photoframe

import android.app.Dialog
import androidx.core.widget.doAfterTextChanged
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * iOS-style "Add Shared Album" card: enter the code from a public iCloud link, add it, and
 * manage the albums already added. Shown as a floating card near the top so the
 * on-screen keyboard (bottom) never covers the field on short landscape frames.
 * When a [backdrop] (blurred screenshot) is supplied, the card renders on
 * liquid glass. Calls [onChanged] after any change so the slideshow can reload.
 */
object AddAlbumSheet {

    fun show(ctx: Context, prefs: Prefs, backdrop: Bitmap?, onChanged: () -> Unit) {
        val dialog = Dialog(ctx, R.style.Theme_PhotoFrame_Dialog)
        val view = LayoutInflater.from(ctx).inflate(R.layout.sheet_add_album, null)

        val dm = ctx.resources.displayMetrics
        val useGlass = backdrop != null && Glass.supported
        var glassLayer: ImageView? = null
        if (useGlass) {
            view.setBackgroundColor(Color.TRANSPARENT)
            val frame = FrameLayout(ctx)
            val glass = ImageView(ctx)
            glassLayer = glass
            frame.addView(glass, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            frame.addView(view, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            dialog.setContentView(frame)
        } else {
            dialog.setContentView(view)
        }
        view.silenceTapSounds()   // add / remove taps make no system click tone

        val widthPx = (minOf(560f * dm.density, dm.widthPixels * 0.92f)).toInt()
        dialog.window?.apply {
            setLayout(widthPx, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.also { it.y = (28f * dm.density).toInt() }
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            )
        }

        val input = view.findViewById<EditText>(R.id.linkInput)
        view.findViewById<View>(R.id.cancelAlbum).setOnClickListener { dialog.dismiss() }
        val addBtn = view.findViewById<ImageView>(R.id.addBtn)
        addBtn.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(Theme.accent)
        }
        val status = view.findViewById<TextView>(R.id.sheetStatus)
        val albumsHeader = view.findViewById<TextView>(R.id.albumsHeader)
        val albumList = view.findViewById<LinearLayout>(R.id.albumList)

        fun refreshList() {
            val albums = prefs.icloudAlbums
            albumList.removeAllViews()
            albumsHeader.visibility = if (albums.isEmpty()) View.GONE else View.VISIBLE
            albums.forEach { link ->
                val row = LayoutInflater.from(ctx).inflate(R.layout.item_album_row, albumList, false)
                row.findViewById<TextView>(R.id.albumName).text = prettyName(link)
                row.findViewById<TextView>(R.id.albumRemove).setOnClickListener {
                    prefs.icloudAlbums = prefs.icloudAlbums.filter { it != link }
                    refreshList()
                    onChanged()
                }
                row.silenceTapSounds()
                albumList.addView(row)
            }
        }

        fun setStatus(msg: String) {
            status.text = msg
            status.visibility = View.VISIBLE
        }

        var prefix = ""
        val preview = view.findViewById<TextView>(R.id.previewLink)
        val valid = Regex("[a-zA-Z0-9_-]{8,128}")
        fun update() {
            val code = input.text.toString().trim()
            addBtn.isEnabled = valid.matches(code)
            addBtn.alpha = if (addBtn.isEnabled) 1f else .36f
            preview.text = android.text.SpannableString(prefix + code.ifBlank { "CODE" }).apply {
                setSpan(android.text.style.ForegroundColorSpan(0xff71caff.toInt()), prefix.length, length, 33)
            }
            status.visibility = View.GONE
        }
        input.doAfterTextChanged { update() }
        view.findViewById<LinearLayout>(R.id.formats).segments(listOf("Legacy", "iOS 27"), 1, false) { i ->
            prefix = if (i == 1) "https://photos.icloud.com/shared/album/" else "https://www.icloud.com/sharedalbum/#"
            val marker = if (i == 1) "/album/" else "#"
            view.findViewById<TextView>(R.id.tip).text = "Type only the part after $marker. Match uppercase and lowercase letters."
            update()
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_DONE) false
            else {
                if (addBtn.isEnabled) addBtn.performClick() else setStatus("Check the album code")
                true
            }
        }
        addBtn.setOnClickListener {
            val link = prefix + input.text.toString().trim()
            val token = ICloudSharedAlbum.extractToken(link)
            if (token.isNullOrEmpty()) {
                setStatus("That doesn't look like an iCloud shared-album link")
                return@setOnClickListener
            }
            if (prefs.icloudAlbums.any { ICloudSharedAlbum.extractToken(it) == token }) {
                setStatus("That album is already added")
                return@setOnClickListener
            }
            prefs.icloudAlbums = prefs.icloudAlbums + link
            input.setText("")
            setStatus("Added \u2014 loading photos\u2026")
            refreshList()
            onChanged()
        }

        refreshList()

        dialog.setOnShowListener {
            glassLayer?.let { g -> g.post { Glass.apply(g, backdrop, 22f * dm.density) } }
            input.requestFocus()
            input.postDelayed({
                val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }, 150)
        }
        dialog.show()
    }

    /** A short readable label for an album link. */
    private fun prettyName(link: String): String {
        val token = ICloudSharedAlbum.extractToken(link) ?: link
        return "Shared album \u00B7 " + token.take(8)
    }
}
