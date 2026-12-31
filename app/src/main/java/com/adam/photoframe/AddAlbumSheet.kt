package com.adam.photoframe

import androidx.core.widget.doAfterTextChanged
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Public album code editor with a fixed header and an independently scrolling form. */
object AddAlbumSheet {

    fun show(ctx: Context, prefs: Prefs, onChanged: () -> Unit) {
        val dialog = IosEntry.dialog(ctx)
        val view = LayoutInflater.from(ctx).inflate(R.layout.sheet_add_album, null) as android.widget.ScrollView
        val dm = ctx.resources.displayMetrics
        val input = view.findViewById<EditText>(R.id.linkInput)
        input.showSoftInputOnFocus = false
        view.findViewById<View>(R.id.cancelAlbum).setOnClickListener { dialog.dismiss() }
        val addBtn = view.findViewById<ImageView>(R.id.addBtn)
        addBtn.setColorFilter(Color.WHITE)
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
            status.post { status.requestRectangleOnScreen(android.graphics.Rect(0, 0, status.width, status.height)) }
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

        fun dp(n: Int) = (dm.density * n).toInt()
        val keyboard = IosKeyboardView(ctx, input, "Add") {
            if (addBtn.isEnabled) addBtn.performClick() else setStatus("Check the album code")
        }
        val body = view.getChildAt(0) as LinearLayout
        val nav = body.getChildAt(0)
        body.removeView(nav)
        body.setPadding(dp(18), 0, dp(18), dp(12))
        nav.setPadding(dp(14), dp(10), dp(14), dp(4))
        view.background = null
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Glass.cardBg(dp(24).toFloat(), false)
            clipToOutline = true
            addView(nav)
            addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val stack = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(card, LinearLayout.LayoutParams(-1, 0, 1f).apply {
                marginStart = dp(12); marginEnd = dp(12)
                topMargin = dp(8); bottomMargin = dp(8)
            })
            addView(keyboard, LinearLayout.LayoutParams(-1, -2))
            silenceTapSounds()
        }
        dialog.setContentView(stack)
        dialog.window?.setLayout(-1, -1)
        dialog.setOnShowListener { input.requestFocus(); view.post { view.scrollTo(0, 0) } }
        dialog.show()
    }

    /** A short readable label for an album link. */
    private fun prettyName(link: String): String {
        val token = ICloudSharedAlbum.extractToken(link) ?: link
        return "Shared album \u00B7 " + token.take(8)
    }
}
