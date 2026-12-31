package com.adam.photoframe

import android.app.Dialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import coil.load
import coil.decode.SvgDecoder
import com.adam.photoframe.databinding.ActivityWidgetsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Locale

/**
 * The Widgets tab: an iOS-style dashboard laid out as a grid of square (and double-wide) cards over a
 * backdrop of the last photo the frame showed. Weather, world clock (analog), calendar, news (single
 * headline + article image), a followed MLB or NFL team, and the 4 most recent shared-album photos. All data
 * comes from free, no-key sources; long-press a card to customise it.
 */
class WidgetsActivity : AppCompatActivity() {

    /** While true, the photo backdrop and Recent-Photos tiles use placeholders (no children's photos)
     *  so the dashboard can be screenshot-audited. Set false for real content. */
    private val DEV_NO_PHOTOS = false
    /** Temporary: force the weather gradient to a given hour for screenshot preview. -1 = real time. */
    private val DEV_HOUR = -1
    /** Temporary: render a fake live MLB game so that state can be previewed in the offseason. */
    private val DEV_MOCK_LIVE = false

    private lateinit var b: ActivityWidgetsBinding
    private lateinit var prefs: Prefs

    private val gray = 0xFF8E8E93.toInt()
    private val bold by lazy { ResourcesCompat.getFont(this, R.font.sf_pro_display_bold) }
    private val semi by lazy { ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold) }
    private val regular by lazy { ResourcesCompat.getFont(this, R.font.sf_pro_display_regular) }
    private val medium by lazy { ResourcesCompat.getFont(this, R.font.sf_pro_text_medium) }

    /** Design units. The whole dashboard was tuned on the 800 px-wide test frame, so every size is
     *  scaled by the panel's actual width rather than by display density. That keeps the layout in the
     *  same proportions on any screen (identical on the 800 px frame, where scale == 1) instead of
     *  mixing density-based text/padding with the pixel-based card sizes — the mismatch that made the
     *  calendar type overflow its cells on smaller panels. */
    private val scale by lazy { resources.displayMetrics.widthPixels / DESIGN_WIDTH }
    private fun dp(v: Int) = (v * scale).toInt()
    private fun dpf(v: Float) = v * scale

    private var squarePx = 0
    private var gapPx = 0
    private val cardRadius get() = dpf(44f)
    private val sportsHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var sportsJob: kotlinx.coroutines.Job? = null
    private val sportsRefresh = Runnable { loadSports(refresh = true) }
    private val newsHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var newsJob: kotlinx.coroutines.Job? = null
    private var newsTopicLoaded: String? = null
    private var dashboardActive = false
    private val newsRefresh = Runnable { loadNews() }
    private var newsHeadlines: List<WidgetData.Headline> = emptyList()
    private var newsIndex = 0
    private val newsRotate = Runnable { rotateNews() }
    private var activeSheet: Dialog? = null   // the open action/text sheet, dismissed on destroy

    // ---- edit mode (jiggle + flip-to-settings) ----
    private var editMode = false
    private lateinit var editButton: TextView
    private lateinit var editGlass: ImageView
    private lateinit var editCapsule: FrameLayout   // morphs: Edit pill <-> blue check circle
    private lateinit var editSlot: FrameLayout       // fixed pill-width slot the capsule collapses within
    private lateinit var checkView: ImageView        // SF-style check, fades in for Done
    private lateinit var blueFill: View              // blue glass fill, fades in for Done
    private var editAnim: android.animation.ValueAnimator? = null
    private var editProgress = 0f                    // 0 = Edit pill, 1 = Done circle
    private var pillW = 0
    private var pillH = 0
    private val editEase = android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private var glassBackdrop: Bitmap? = null
    private val cardJiggle = HashMap<FrameLayout, android.animation.Animator>()
    private val cardBacks = HashMap<FrameLayout, View>()
    private val dirtyCards = HashSet<FrameLayout>()   // flipped cards whose front needs a rebuild on unflip
    private var flippedCard: FrameLayout? = null
    private val editableCards get() = listOf(weatherCard, clockCard, calendarCard, newsCard, sportsCard)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        b = ActivityWidgetsBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)
        goImmersive()

        // Side padding is set here (not left to the XML's density-dp) so it tracks `scale`; the two
        // square cards split whatever width is left after the padding and the inter-column gap.
        val sidePad = dp(28)
        b.cards.setPadding(sidePad, dp(30), sidePad, 0)
        gapPx = dp(22)
        squarePx = (resources.displayMetrics.widthPixels - 2 * sidePad - gapPx) / 2

        b.frameTabs.bind(FrameTabsView.Tab.WIDGETS) { tab ->
            when (tab) {
                FrameTabsView.Tab.FRAME -> { finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
                FrameTabsView.Tab.LIBRARY -> { FrameTabsView.openOnNextArrival = true; openGallery(false) }
                FrameTabsView.Tab.ALBUMS -> { FrameTabsView.openOnNextArrival = true; openGallery(true) }
                FrameTabsView.Tab.WIDGETS -> {}
            }
        }
        // Arrive with the tab group already fanned open, like the Frame and Library screens.
        b.frameTabs.setExpandedInstant(FrameTabsView.Tab.WIDGETS)

        loadBackground()
        buildDashboard()
    }

    private fun openGallery(albums: Boolean) {
        startActivity(Intent(this, GalleryActivity::class.java).putExtra(GalleryActivity.EXTRA_ALBUMS, albums))
        @Suppress("DEPRECATION") overridePendingTransition(0, 0); finish()
    }

    private val idle by lazy { IdleReturn(this) { CastState.isCasting } }   // don't return to the frame mid-cast
    override fun onUserInteraction() { super.onUserInteraction(); idle.reset() }
    override fun onResume() {
        super.onResume()
        idle.reset()
        dashboardActive = true
        lifecycleScope.launch(Dispatchers.IO) { SportsTeams.refresh(prefs.widgetNfl) }
        if (editMode) startJiggle() else {
            loadSports()
            resumeNews()
        }
    }
    override fun onPause() {
        dashboardActive = false
        pauseNews()
        super.onPause(); idle.cancel()
        sportsHandler.removeCallbacks(sportsRefresh); newsHandler.removeCallbacks(newsRefresh); newsHandler.removeCallbacks(newsRotate)
        sportsJob?.cancel()
        stopJiggle(); editAnim?.cancel(); setEditProgress(if (editMode) 1f else 0f)   // never leave the infinite jiggle animators running (e.g. Frame tab calls finish() mid-edit)
    }
    override fun onDestroy() {
        // Catch any delayed poll a coroutine re-queued after onPause, so it can't fire against a dead
        // Activity (which would run view code post-destroy and pin the Activity + its backdrop bitmap).
        sportsHandler.removeCallbacks(sportsRefresh); newsHandler.removeCallbacks(newsRefresh); newsHandler.removeCallbacks(newsRotate)
        // Dismiss an open sheet so IdleReturn finishing this screen (or a config change) can't leak its
        // window.
        try { activeSheet?.dismiss() } catch (_: Exception) {}; activeSheet = null
        super.onDestroy()
    }

    // ---------------- backdrop (last frame photo, blurred + dimmed) ----------------

    private fun loadBackground() {
        if (DEV_NO_PHOTOS) {
            b.bgImage.setImageDrawable(GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF20242E.toInt(), 0xFF0C0D12.toInt())))
            return
        }
        val id = prefs.lastFrameId
        if (id.isBlank()) return
        val f = ThumbStore.file(this, id)
        if (!f.exists() || f.length() == 0L) return
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try {
                    val src = BitmapFactory.decodeFile(f.absolutePath) ?: return@withContext null
                    BlurUtil.blurredFill(src, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
                } catch (_: Exception) { null }
            } ?: return@launch
            b.bgImage.setImageBitmap(bmp)
            glassBackdrop = bmp
            applyEditGlass()   // frost the Edit pill over the real backdrop now that it exists
        }
    }

    // ---------------- card scaffolding ----------------

    private lateinit var weatherCard: FrameLayout
    private lateinit var clockCard: FrameLayout
    private lateinit var calendarCard: FrameLayout
    private lateinit var newsCard: FrameLayout
    private lateinit var sportsCard: FrameLayout

    private fun buildDashboard() {
        val cards = b.cards
        // Header row: "Widgets" title + an Edit/Done button (iOS-style) on the right.
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), 0, 0, dp(18)) }
        header.addView(TextView(this).apply {
            text = "Widgets"; setTextColor(Color.WHITE); typeface = bold
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 40f * scale); includeFontPadding = false
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // Liquid-glass Edit control: a frosted-glass pill with an edge glow, matching the slideshow
        // chrome. It morphs into a blue check circle in edit mode (see animateEdit).
        editGlass = ImageView(this)
        blueFill = View(this).apply {
            background = GradientDrawable().apply { cornerRadius = dpf(100f); setColor(0xF00091FF.toInt()) }
            alpha = 0f
        }
        editButton = TextView(this).apply {
            isSingleLine = true; text = "Edit"; setTextColor(Color.WHITE); typeface = semi
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 17f * scale); includeFontPadding = false
            setPadding(dp(20), dp(10), dp(20), dp(10)); gravity = Gravity.CENTER
        }
        checkView = ImageView(this).apply {
            setImageResource(R.drawable.ic_check)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            alpha = 0f; scaleX = 0.6f; scaleY = 0.6f
        }
        // One capsule holds the frosted-glass fill, the blue fill, the "Edit" label and the check.
        // A tap morphs it (see animateEdit): the pill collapses rightward into a blue circle as the
        // label fades out and the check fades in; tapping again expands it back to the pill.
        editCapsule = FrameLayout(this).apply {
            isClickable = true
            contentDescription = "Edit"
            addView(editGlass, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(blueFill, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(editButton, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(checkView, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            foreground = GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.5f)   // auto pill/circle edge glow
            setOnClickListener { toggleEditMode() }
        }
        // Measure the resting pill so the morph can lerp between pill width and a circle (= pill height).
        val uns = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        editButton.measure(uns, uns)
        pillW = editButton.measuredWidth
        pillH = maxOf(dp(44), editButton.measuredHeight)
        // Keep the label at its natural width throughout the morph. Only the shell shrinks.
        editButton.layoutParams = FrameLayout.LayoutParams(pillW, pillH, Gravity.CENTER)
        editCapsule.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, v.height / 2f)
            }
        }
        editCapsule.clipToOutline = true
        editSlot = FrameLayout(this).apply {
            addView(editCapsule, FrameLayout.LayoutParams(pillW, pillH, Gravity.END or Gravity.CENTER_VERTICAL))
        }
        header.addView(editSlot, LinearLayout.LayoutParams(pillW, pillH))
        applyEditGlass()
        cards.addView(header)

        weatherCard = card(); clockCard = card()
        calendarCard = card(); newsCard = card()
        sportsCard = card()

        cards.addView(squareRow(weatherCard, clockCard))
        cards.addView(squareRow(calendarCard, newsCard))
        cards.addView(wideRow(sportsCard))

        // In edit mode a tap flips the card to its settings; long-press still works as a shortcut.
        weatherCard.setOnClickListener { if (editMode) flipCard(weatherCard) }
        clockCard.setOnClickListener { if (editMode) flipCard(clockCard) }
        calendarCard.setOnClickListener { if (editMode) flipCard(calendarCard) }
        newsCard.setOnClickListener { if (editMode) flipCard(newsCard) }
        sportsCard.setOnClickListener { if (editMode) flipCard(sportsCard) }
        weatherCard.setOnLongClickListener { editWeather(); true }
        clockCard.setOnLongClickListener { editCity(); true }
        sportsCard.setOnLongClickListener { editTeam(); true }

        // Tapping empty dashboard space leaves edit mode.
        b.root.setOnClickListener { if (editMode) toggleEditMode() }

        b.root.silenceTapSounds()   // no system click sound on card / button taps
        renderAll()
    }

    private fun card(): FrameLayout = FrameLayout(this).apply {
        background = GradientDrawable().apply { cornerRadius = cardRadius; setColor(0xE6161820.toInt()) }
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, cardRadius) }
        }
        clipToOutline = true
    }

    /** iOS-style glass edge: a thin glowing border, intense top & bottom, wrapping the corners.
     *  Added last (on top) and non-interactive, so long-press still reaches the card. */
    private fun applyGlass(card: FrameLayout) {
        card.addView(GlassEdgeView(this, cardRadius),
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun squareRow(left: FrameLayout, right: FrameLayout): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(left, LinearLayout.LayoutParams(squarePx, squarePx))
        row.addView(right, LinearLayout.LayoutParams(squarePx, squarePx).apply { marginStart = gapPx })
        row.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, squarePx).apply { bottomMargin = gapPx }
        return row
    }

    private fun wideRow(card: FrameLayout): LinearLayout {
        val row = LinearLayout(this)
        row.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, squarePx))
        row.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, squarePx).apply { bottomMargin = gapPx }
        return row
    }

    private fun renderAll() {
        loadWeather(); buildClock(); buildCalendar()
    }

    /** The cards are ~2.4× an iPhone small widget, so all content type is scaled up to match. */
    private val TEXT_SCALE = 1.42f

    private fun tv(size: Float, color: Int, tf: Typeface?, text: String = ""): TextView = TextView(this).apply {
        setTextColor(color); typeface = tf; setTextSize(TypedValue.COMPLEX_UNIT_PX, size * TEXT_SCALE * scale)
        includeFontPadding = false; this.text = text
    }

    private fun placeholder(card: FrameLayout, title: String) {
        card.removeAllViews()
        card.addView(tv(15f, gray, semi, title), FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    // ---------------- Weather (square) ----------------

    private fun loadWeather() {
        placeholder(weatherCard, "Weather\u2026")
        lifecycleScope.launch {
            val place = withContext(Dispatchers.IO) { resolveWeatherPlace() } ?: run { placeholder(weatherCard, "Set a ZIP"); return@launch }
            val wx = withContext(Dispatchers.IO) { WidgetData.weatherDetail(place.first, place.second) }
            if (wx == null) { placeholder(weatherCard, "Weather unavailable"); return@launch }
            weatherCard.removeAllViews()
            weatherCard.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, wxGradient(wx.code, wx.isDay))
                .apply { cornerRadius = cardRadius }

            val pad = dp(40)
            val cityName = place.third.substringBefore(",").trim().ifBlank { place.third }
            // One left-aligned column: city + big temp at the top, then glyph/condition/H-L pinned bottom.
            val col = LinearLayout(this@WidgetsActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
            col.addView(tv(20f, Color.WHITE, medium, cityName).apply { maxLines = 1 })
            col.addView(tv(78f, Color.WHITE, regular, "${wx.tempF}\u00B0").apply { letterSpacing = -0.02f; setPadding(0, dp(2), 0, 0) })
            col.addView(View(this@WidgetsActivity), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            col.addView(ImageView(this@WidgetsActivity).apply { setImageResource(wxGlyph(wx.code, wx.isDay)) },
                LinearLayout.LayoutParams(dp(46), dp(46)))
            col.addView(tv(19f, Color.WHITE, regular, wx.condition).apply { setPadding(0, dp(6), 0, 0) })
            col.addView(tv(19f, 0xFFEDEFF4.toInt(), regular, "H:${wx.hiF}\u00B0   L:${wx.loF}\u00B0").apply { setPadding(0, dp(2), 0, 0) })
            weatherCard.addView(col, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            applyGlass(weatherCard)
        }
    }

    private fun resolveWeatherPlace(): Triple<Double, Double, String>? {
        val q = prefs.widgetZip.trim()
        if (q.isNotEmpty()) GeocodeService.resolve(q)?.let { return Triple(it.lat, it.lon, it.label) }
        val lat = prefs.weatherLat; val lon = prefs.weatherLon
        if (!lat.isNaN() && !lon.isNaN() && (lat != 0.0 || lon != 0.0))
            return Triple(lat, lon, prefs.weatherPlace.ifBlank { "Weather" })
        return null
    }

    private fun wxGlyph(code: Int, isDay: Boolean): Int = when (code) {
        0, 1 -> if (isDay) R.drawable.ic_wx_clear else R.drawable.ic_wx_moon
        2 -> R.drawable.ic_wx_partly
        3 -> R.drawable.ic_wx_cloud
        45, 48 -> R.drawable.ic_wx_fog
        in 51..67, in 80..82 -> R.drawable.ic_wx_rain
        in 71..77, 85, 86 -> R.drawable.ic_wx_snow
        in 95..99 -> R.drawable.ic_wx_storm
        else -> R.drawable.ic_wx_cloud
    }

    /** iOS-style sky gradient: time-of-day driven (pink toward the bottom in the afternoon/at sunset),
     *  desaturated toward grey when overcast. Night is a deep blue. Tunable. */
    private fun wxGradient(code: Int, isDay: Boolean): IntArray {
        val hour = if (DEV_HOUR >= 0) DEV_HOUR else Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val night = (DEV_HOUR < 0 && !isDay) || hour >= 20 || hour < 5
        val base = when {
            night -> intArrayOf(0xFF0A1A33.toInt(), 0xFF152440.toInt(), 0xFF25354F.toInt())
            hour in 5..6 -> intArrayOf(0xFF3B3F77.toInt(), 0xFF9A6FA0.toInt(), 0xFFE7A08B.toInt())   // dawn
            hour in 7..10 -> intArrayOf(0xFF2A79D6.toInt(), 0xFF4F9BE4.toInt(), 0xFF8FC0EF.toInt())  // morning
            hour in 11..15 -> intArrayOf(0xFF2E86E6.toInt(), 0xFF57A3EC.toInt(), 0xFF9DC9F3.toInt()) // midday
            hour in 16..17 -> intArrayOf(0xFF2C73D4.toInt(), 0xFF6E97D8.toInt(), 0xFFDDA6BE.toInt()) // afternoon, pink base
            else -> intArrayOf(0xFF463F86.toInt(), 0xFF9C6E9E.toInt(), 0xFFF0A277.toInt())           // sunset
        }
        val cloudy = code == 3 || code in 45..48 || code in 51..67 || code in 71..86 || code in 95..99
        if (!cloudy) return base
        val grey = 0xFF6B7684.toInt()
        return IntArray(base.size) { blend(base[it], grey, 0.45f) }
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(sh: Int) = (((a shr sh) and 0xFF) * (1 - t) + ((b shr sh) and 0xFF) * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    // ---------------- World clock (square, analog) ----------------

    private fun buildClock() {
        clockCard.removeAllViews()
        val pad = dp(16)
        val abbrev = prefs.widgetCityLabel.substringBefore(",").trim().take(3).uppercase(Locale.US)
        val now = System.currentTimeMillis()
        val cityTz = try { java.util.TimeZone.getTimeZone(prefs.widgetCityTz) } catch (_: Exception) { java.util.TimeZone.getDefault() }
        val diffH = (cityTz.getOffset(now) - java.util.TimeZone.getDefault().getOffset(now)) / 3_600_000.0
        val sign = if (diffH > 0) "+" else ""
        val offLabel = if (diffH == 0.0) "" else if (diffH == Math.floor(diffH)) "$sign${diffH.toInt()}" else "$sign$diffH"
        val clock = AnalogClockView(this).apply { setZone(prefs.widgetCityTz); setFace(abbrev, offLabel) }
        val lp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            .apply { setMargins(pad, pad, pad, pad) }
        clockCard.addView(clock, lp)
        applyGlass(clockCard)
    }

    // ---------------- Calendar (square) ----------------

    private fun buildCalendar() {
        calendarCard.removeAllViews()
        val pad = dp(26)   // equal on all four sides
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val cal = Calendar.getInstance()
        val monthH = dp(42)
        col.addView(tv(21f, 0xFFFF383C.toInt(), bold, java.text.SimpleDateFormat("MMMM", Locale.US).format(cal.time).uppercase(Locale.US)).apply {
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, monthH).apply { marginStart = dp(11) })

        val today = cal.get(Calendar.DAY_OF_MONTH)
        val first = (cal.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, 1) }
        // DAY_OF_WEEK: Sun=1..Sat=7. Column 0 is Sunday, or Monday when the user starts the week there.
        val mon = prefs.weekStartMonday
        val lead = if (mon) (first.get(Calendar.DAY_OF_WEEK) + 5) % 7 else first.get(Calendar.DAY_OF_WEEK) - 1
        val weekendCols = if (mon) setOf(5, 6) else setOf(0, 6)
        val days = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        val weeks = Math.ceil((lead + days) / 7.0).toInt()
        // Size each row so the header + weeks exactly fill the square → equal bottom padding, extra
        // leading between weeks for months with fewer rows.
        val rowsTotal = weeks + 1
        val rowH = ((squarePx - 2 * pad - monthH) / rowsTotal).coerceAtLeast(dp(34))

        val grid = GridLayout(this).apply { columnCount = 7 }
        val dows = if (mon) arrayOf("M", "T", "W", "T", "F", "S", "S") else arrayOf("S", "M", "T", "W", "T", "F", "S")
        for (i in 0..6) grid.addView(dayCell(dows[i], if (i in weekendCols) gray else Color.WHITE, false, true), cellLp(rowH))

        for (i in 0 until lead) grid.addView(dayCell("", gray, false, false), cellLp(rowH))
        for (day in 1..days) {
            val col0 = (lead + day - 1) % 7
            val weekend = col0 in weekendCols
            val color = if (day == today) Color.WHITE else if (weekend) gray else Color.WHITE
            grid.addView(dayCell(day.toString(), color, day == today, false), cellLp(rowH))
        }
        col.addView(grid)
        calendarCard.addView(col)
        applyGlass(calendarCard)
    }

    private fun cellLp(rowH: Int) = GridLayout.LayoutParams().apply {
        width = 0; height = rowH
        columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
    }

    private fun dayCell(text: String, color: Int, today: Boolean, header: Boolean): View {
        val t = tv(if (header) 13f else 15f, color, if (header) bold else medium, text).apply { gravity = Gravity.CENTER }
        if (!today) return t
        val wrap = FrameLayout(this)
        wrap.addView(View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFFF383C.toInt()) }
        }, FrameLayout.LayoutParams(dp(35), dp(35), Gravity.CENTER))
        wrap.addView(t, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        return wrap
    }

    // ---------------- News (square: image behind one headline) ----------------

    private fun pauseNews() {
        newsJob?.cancel()
        newsHandler.removeCallbacks(newsRefresh)
        newsHandler.removeCallbacks(newsRotate)
        if (newsCard !in flipping) {
            newsCard.animate().cancel()
            newsCard.alpha = 1f
        }
    }

    private fun resumeNews() {
        if (!dashboardActive || editMode) return
        if (newsTopicLoaded != prefs.widgetNewsTopic || newsHeadlines.isEmpty()) loadNews()
        else { scheduleNews(); scheduleNewsRotation() }
    }

    private fun loadNews() {
        if (!dashboardActive || editMode || flippedCard === newsCard) return
        val topic = prefs.widgetNewsTopic
        newsJob?.cancel()
        if (newsTopicLoaded != topic) {
            newsHeadlines = emptyList()
            placeholder(newsCard, "News…")
        }
        newsJob = lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                WidgetData.topHeadlines(topic).ifEmpty { listOfNotNull(WidgetData.topHeadline(topic)) }
            }
            if (!dashboardActive || editMode || flippedCard === newsCard || prefs.widgetNewsTopic != topic) return@launch
            if (list.isNotEmpty()) {
                newsTopicLoaded = topic
                newsHeadlines = list
                newsIndex = 0
                renderHeadline(list.first())
            } else if (newsHeadlines.isEmpty()) placeholder(newsCard, "News unavailable")
            scheduleNews()
            scheduleNewsRotation()
        }
    }

    /** Draw one story into the news card (image + legibility gradient + source/headline). */
    private fun renderHeadline(h: WidgetData.Headline) {
        newsCard.removeAllViews()
        newsCard.background = null
        if (h.image != null) {
            newsCard.addView(ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                load(h.image) { crossfade(true) }
            }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        } else {
            newsCard.background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF3A3F4A.toInt(), 0xFF1A1C22.toInt())).apply { cornerRadius = cardRadius }
        }
        newsCard.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xF2000000.toInt(), 0x66000000, 0x00000000))
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(220), Gravity.BOTTOM))
        val pad = dp(34)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        if (h.source.isNotBlank()) col.addView(tv(12f, 0xFFD0D3DA.toInt(), bold, h.source.uppercase(Locale.US)).apply { maxLines = 1 })
        col.addView(tv(17f, Color.WHITE, bold, h.title).apply {
            maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END; setLineSpacing(0f, 1.02f); setPadding(0, dp(5), 0, 0)
        })
        newsCard.addView(col, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        applyGlass(newsCard)
    }

    private fun scheduleNewsRotation() {
        newsHandler.removeCallbacks(newsRotate)
        if (!dashboardActive || editMode || newsHeadlines.size < 2 || isDestroyed || isFinishing) return
        newsHandler.postDelayed(newsRotate, prefs.widgetNewsRotateSec.coerceAtLeast(5) * 1000L)
    }

    /** Crossfade the news card to the next story in the blended list. */
    private fun rotateNews() {
        if (!dashboardActive || editMode || newsHeadlines.size < 2) { scheduleNewsRotation(); return }
        newsIndex = (newsIndex + 1) % newsHeadlines.size
        val next = newsHeadlines[newsIndex]
        newsCard.animate().alpha(0f).setDuration(260).withEndAction {
            if (!dashboardActive || editMode || flippedCard === newsCard) return@withEndAction
            renderHeadline(next)
            newsCard.alpha = 0f
            newsCard.animate().alpha(1f).setDuration(260).start()
        }.start()
        scheduleNewsRotation()
    }

    // ---------------- Sports (double-wide, square height) ----------------

    private fun loadSports(refresh: Boolean = false) {
        sportsJob?.cancel()
        sportsHandler.removeCallbacks(sportsRefresh)
        val nfl = prefs.widgetNfl
        val team = prefs.followedTeam
        if (!dashboardActive) return
        if (!refresh) {
            val last = SportsCache.last(nfl, team.id)
            if (last == null) placeholder(sportsCard, "Loading ${team.name}…")
            else renderGame(last.game, nfl, last.time)
        }
        fun shade(amount: Float) = androidx.core.graphics.ColorUtils.blendARGB(team.color, 0xFF101423.toInt(), amount)
        val bright = androidx.core.graphics.ColorUtils.calculateLuminance(team.color) > 0.22
        sportsCard.background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(shade(if (bright) 0.46f else 0.12f), shade(0.64f))).apply { cornerRadius = cardRadius }
        sportsJob = lifecycleScope.launch {
            val g = if (DEV_MOCK_LIVE) mockLiveGame() else withContext(Dispatchers.IO) {
                if (nfl) Nfl.game(team.id) else WidgetData.mlbGame(team.id)
            }
            if (flippedCard === sportsCard) return@launch
            if (g == null) {
                val last = SportsCache.last(nfl, team.id)
                if (last == null) placeholder(sportsCard, "${team.name} unavailable")
                else renderGame(last.game, nfl, last.time)
                if (!editMode) sportsHandler.postDelayed(sportsRefresh, 60_000L)
                return@launch
            }
            if (!editMode && !DEV_MOCK_LIVE) {
                sportsHandler.postDelayed(sportsRefresh, if (g.state == "LIVE") 20_000L else 60_000L)
            }
            if (!DEV_MOCK_LIVE) SportsCache.remember(nfl, team.id, g)
            renderGame(g, nfl)
        }
    }

    private fun renderGame(g: WidgetData.SportsGame, nfl: Boolean, staleAt: Long? = null) {
        sportsCard.removeAllViews()
        val pad = dp(30)
        val col = LinearLayout(this@WidgetsActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad); gravity = Gravity.CENTER_HORIZONTAL }
        val leagueName = if (nfl) "NFL" else "MLB"
        val heading = if (staleAt == null) leagueName else {
            val stamp = java.text.SimpleDateFormat("MMM d, h:mm a", Locale.US).format(java.util.Date(staleAt))
            "$leagueName · Last updated $stamp"
        }
        col.addView(tv(15f, 0xFFB9C4D4.toInt(), bold, heading).apply { gravity = Gravity.CENTER; letterSpacing = 0.08f })

        if (g.state == "NONE") {
            col.addView(tv(17f, Color.WHITE, semi, g.statusLine).apply { gravity = Gravity.CENTER; setPadding(0, dp(40), 0, 0) })
            sportsCard.addView(col, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            applyGlass(sportsCard); return
        }

        val live = g.state == "LIVE"
        val showScore = g.state != "UPCOMING"

        // Which team goes on the left: home by default, or the followed team if the user chose that.
        val homeLeft = if (prefs.widgetHomeLeft) true else g.homeIsFollowed
        val lLogo = if (homeLeft) g.homeLogo else g.awayLogo
        val lName = if (homeLeft) g.homeName else g.awayName
        val lScore = if (homeLeft) g.homeScore else g.awayScore
        val rLogo = if (homeLeft) g.awayLogo else g.homeLogo
        val rName = if (homeLeft) g.awayName else g.homeName
        val rScore = if (homeLeft) g.awayScore else g.homeScore

        // Center column: bases + outs + inning line (live), else date/time or Final.
        val center = LinearLayout(this@WidgetsActivity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        if (live && nfl) {
            center.addView(tv(21f, Color.WHITE, bold, g.statusLine).apply { gravity = Gravity.CENTER })
            if (g.downAndDistance.isNotBlank()) {
                center.addView(tv(15f, 0xE6FFFFFF.toInt(), semi, g.downAndDistance).apply {
                    gravity = Gravity.CENTER; setPadding(0, dp(10), 0, 0); maxLines = 2
                })
            }
        } else if (live) {
            center.addView(BasesView(this@WidgetsActivity).apply { setState(g.onFirst, g.onSecond, g.onThird) },
                LinearLayout.LayoutParams(dp(55), dp(31)))
            center.addView(outsView(g.outs), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            val inn = if (g.inningOrdinal.isNotBlank()) g.inningOrdinal else g.statusLine
            val inningRow = LinearLayout(this@WidgetsActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            // Slender rounded triangle, ~digit height, vertically centered (matches the iPhone widget).
            inningRow.addView(TriangleView(this@WidgetsActivity, g.isTop),
                LinearLayout.LayoutParams(dp(14), dp(16)).apply { marginEnd = dp(6) })
            inningRow.addView(tv(17f, Color.WHITE, bold, "$inn  \u2022  ${g.balls}-${g.strikes}").apply { maxLines = 1 })
            center.addView(inningRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        } else if (g.state == "FINAL") {
            center.addView(tv(20f, Color.WHITE, bold, g.statusLine).apply { gravity = Gravity.CENTER })
        } else {
            center.addView(tv(16f, Color.WHITE, bold, g.statusLine).apply { gravity = Gravity.CENTER; maxLines = 1 })
            if (g.timeLine.isNotBlank()) center.addView(tv(15f, 0xFFB9C4D4.toInt(), semi, g.timeLine).apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0) })
        }

        // Score row: sides anchored to the card edges (logo outer, score inner), center floating between.
        val row = FrameLayout(this@WidgetsActivity)
        row.addView(teamSide(lLogo, lName, lScore, true, showScore, live && nfl && g.possession == (if (homeLeft) g.homeAbbrev else g.awayAbbrev)),
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
        row.addView(center, FrameLayout.LayoutParams(dp(258), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        row.addView(teamSide(rLogo, rName, rScore, false, showScore, live && nfl && g.possession == (if (homeLeft) g.awayAbbrev else g.homeAbbrev)),
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL))
        // Sit the score cluster a touch above center (iPhone-style), last play pinned near the bottom.
        col.addView(View(this@WidgetsActivity), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.85f))
        col.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        col.addView(View(this@WidgetsActivity), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.25f))

        if (live && g.lastPlay.isNotBlank())
            col.addView(tv(15.5f, 0xFFD6DEEA.toInt(), regular, g.lastPlay).apply {
                gravity = Gravity.CENTER; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(8), 0, dp(8), 0)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        sportsCard.addView(col, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        applyGlass(sportsCard)

    }

    private fun mockLiveGame() = WidgetData.SportsGame(
        "LIVE", "NYY", "TOR", "Yankees", "Blue Jays", 3, 2, "", "",
        "Aaron Judge homers to center (441 feet).",
        WidgetData.mlbCapLogo(147), WidgetData.mlbCapLogo(141), true,
        inningOrdinal = "6th", isTop = true, balls = 1, strikes = 1, outs = 1,
        onFirst = true, onSecond = false, onThird = false)

    /** A team's logo + score; logo on the outer edge, score inner; full team name below, aligned outward. */
    private fun teamSide(logoUrl: String, name: String, score: Int, leftSide: Boolean, showScore: Boolean, possession: Boolean): View {
        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = if (leftSide) Gravity.START else Gravity.END }
        val lrow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val logo = teamLogo(logoUrl)
        val logoLp = LinearLayout.LayoutParams(dp(94), dp(94))
        val sc = if (showScore) scoreText(score) else null
        if (leftSide) {
            lrow.addView(logo, logoLp)
            if (sc != null) lrow.addView(sc, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(16) })
        } else {
            if (sc != null) lrow.addView(sc, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(16) })
            lrow.addView(logo, logoLp)
        }
        side.addView(lrow, LinearLayout.LayoutParams(WC, WC))
        side.addView(tv(16f, 0xDEFFFFFF.toInt(), semi, name).apply {
            if (possession) {
                val ball = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_possession)
                ball?.setBounds(0, 0, dp(21), dp(21))
                setCompoundDrawables(if (leftSide) null else ball, null, if (leftSide) ball else null, null)
                compoundDrawablePadding = dp(8)
                contentDescription = "$name, possession"
            }
            gravity = if (leftSide) Gravity.START else Gravity.END; maxLines = 1; setPadding(0, dp(10), 0, 0)
        }, LinearLayout.LayoutParams(WC, WC))
        return side
    }

    /** Preserve the original colors of dark-mode MLB SVGs and NFL PNGs. */
    private fun teamLogo(url: String): ImageView = ImageView(this).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        if (url.isNotBlank()) load(url) {
            crossfade(true)
            if (url.endsWith(".svg")) decoderFactory(SvgDecoder.Factory())
        }
    }

    /** Condensed score font (Barlow Condensed SemiBold — Impact-like but lighter than Anton). */
    private fun scoreText(n: Int): TextView = TextView(this).apply {
        text = n.toString(); setTextColor(Color.WHITE); includeFontPadding = false
        typeface = androidx.core.content.res.ResourcesCompat.getFont(this@WidgetsActivity, R.font.score_condensed)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 61f * TEXT_SCALE * scale)   // match the team-logo height
    }

    /** Three dots for outs: filled white as outs accumulate, else dim. */
    private fun outsView(outs: Int): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in 0 until 3) row.addView(View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (i < outs) Color.WHITE else 0x40FFFFFF) }
        }, LinearLayout.LayoutParams(dp(9), dp(9)).apply { if (i > 0) marginStart = dp(7) })
        return row
    }

    // ---------------- customization ----------------

    private fun textDialog(title: String, current: String, hint: String, onSave: (String) -> Unit) =
        iosTextSheet(title, current, hint, "Save", onSave)

    // ---------------- iOS-themed modals ----------------

    private val MP get() = LinearLayout.LayoutParams.MATCH_PARENT
    private val WC get() = LinearLayout.LayoutParams.WRAP_CONTENT

    private fun pressBg(): android.graphics.drawable.Drawable? {
        val ta = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        val d = ta.getDrawable(0); ta.recycle(); return d
    }

    private fun sheetDivider() = View(this).apply {
        setBackgroundColor(0x1AFFFFFF)
        layoutParams = LinearLayout.LayoutParams(MP, Math.max(1, dp(1) / 2))
    }

    /** iOS action sheet: a grouped list of choices at the bottom, with a separate Cancel pill. */
    private fun iosActionSheet(title: String?, options: List<String>, selected: Int, teams: List<SportsTeam>? = null, onPick: (Int) -> Unit) {
        lateinit var dialog: Dialog
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, dp(10), dp(16))
        }
        val group = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = dpf(16f); setColor(0xF21C1C1E.toInt()) }
            clipToOutline = true
        }
        if (!title.isNullOrBlank()) {
            group.addView(TextView(this).apply {
                text = title; setTextColor(0x99FFFFFF.toInt()); typeface = semi
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); gravity = Gravity.CENTER
                setPadding(dp(16), dp(16), dp(16), dp(14))
            })
            group.addView(sheetDivider())
        }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        options.forEachIndexed { i, opt ->
            val row = MenuCard.row(this, opt, i == selected) { dialog.dismiss(); onPick(i) }
            if (teams != null && row is LinearLayout) {
                val team = teams[i]
                val url = if (prefs.widgetNfl) team.nflLogo else WidgetData.mlbCapLogo(team.id)
                row.addView(teamLogo(url), 1, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginStart = dp(8) })
            }
            rows.addView(row, LinearLayout.LayoutParams(MP, WC))
            if (i < options.lastIndex) rows.addView(sheetDivider())
        }
        val scroll = android.widget.ScrollView(this).apply {
            addView(rows)
            isVerticalScrollBarEnabled = true
            setOnTouchListener { _, _ -> idle.reset(); false }
        }
        // Only the rows scroll. Header and dismissal stay reachable on short displays.
        rows.measure(View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.widthPixels - dp(20), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val limit = (resources.displayMetrics.heightPixels * 0.58f).toInt()
        group.addView(scroll, LinearLayout.LayoutParams(MP, minOf(rows.measuredHeight, limit)))
        if (selected in options.indices) scroll.post {
            val row = rows.getChildAt(selected * 2)
            scroll.scrollTo(0, row.top - (scroll.height - row.height) / 2)
        }
        outer.addView(group, LinearLayout.LayoutParams(MP, WC))
        outer.addView(TextView(this).apply {
            text = if (teams != null) "Back" else "Cancel"; setTextColor(0xFF0091FF.toInt()); typeface = bold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f); gravity = Gravity.CENTER
            setPadding(0, dp(17), 0, dp(17)); isClickable = true
            background = GradientDrawable().apply { cornerRadius = dpf(16f); setColor(0xF22C2C2E.toInt()) }
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(MP, WC).apply { topMargin = dp(8) })
        outer.silenceTapSounds()   // sheet buttons make no system click tone
        dialog = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar).apply {
            setContentView(outer)
            window?.apply {
                setLayout(MP, WC); setGravity(Gravity.BOTTOM)
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); setDimAmount(0.45f)
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            }
        }
        activeSheet = dialog
        dialog.show()
    }

    /** iOS text-entry sheet: a titled field over an in-app iOS keyboard (no system keyboard). */
    private fun iosTextSheet(title: String, current: String, hint: String, saveLabel: String, onSave: (String) -> Unit) {
        lateinit var dialog: Dialog
        val field = EditText(this).apply {
            setText(current); setSelection(text.length); this.hint = hint
            setHintTextColor(0x66FFFFFF); setTextColor(Color.WHITE); typeface = regular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); setSingleLine()
            background = GradientDrawable().apply { cornerRadius = dpf(10f); setColor(0xFF2C2C2E.toInt()) }
            setPadding(dp(14), dp(13), dp(14), dp(13))
            isFocusableInTouchMode = true
            showSoftInputOnFocus = false   // never raise the generic Android keyboard
        }
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        nav.addView(TextView(this).apply {
            text = "Cancel"; setTextColor(0xFF0091FF.toInt()); typeface = regular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); isClickable = true
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(WC, WC))
        nav.addView(TextView(this).apply {
            text = title; setTextColor(Color.WHITE); typeface = semi
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(0, WC, 1f))
        nav.addView(TextView(this).apply {
            text = saveLabel; setTextColor(0xFF0091FF.toInt()); typeface = bold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); isClickable = true
            setOnClickListener { dialog.dismiss(); onSave(field.text.toString().trim()) }
        }, LinearLayout.LayoutParams(WC, WC))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(14))
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(dpf(16f), dpf(16f), dpf(16f), dpf(16f), 0f, 0f, 0f, 0f)
                setColor(0xF21C1C1E.toInt())
            }
        }
        panel.addView(nav, LinearLayout.LayoutParams(MP, WC))
        panel.addView(field, LinearLayout.LayoutParams(MP, WC).apply { topMargin = dp(12) })

        val kb = IosKeyboardView(this).apply {
            returnLabel = saveLabel
            onChar = { s ->
                val st = field.selectionStart.coerceAtLeast(0)
                val en = field.selectionEnd.coerceAtLeast(st)
                field.text.replace(st, en, s)
            }
            onDelete = {
                val st = field.selectionStart; val en = field.selectionEnd
                if (en > st) field.text.delete(st, en) else if (st > 0) field.text.delete(st - 1, st)
            }
            onDone = { dialog.dismiss(); onSave(field.text.toString().trim()) }
        }

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(panel, LinearLayout.LayoutParams(MP, WC))
        col.addView(kb, LinearLayout.LayoutParams(MP, WC))

        col.silenceTapSounds()   // field sheet + keys make no system click tone
        dialog = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar).apply {
            setContentView(col)
            window?.apply {
                setLayout(MP, WC); setGravity(Gravity.BOTTOM)
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); setDimAmount(0.45f)
                // Keep the generic Android IME from ever appearing — our own keyboard drives the field.
                addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            }
            setOnShowListener { field.requestFocus() }
        }
        activeSheet = dialog
        dialog.show()
    }

    private fun editWeather() = textDialog("Weather location", prefs.widgetZip, "ZIP or city") {
        prefs.widgetZip = it; applyFrontChange(weatherCard) { loadWeather() }
    }

    private fun editCity() = textDialog("World clock city", prefs.widgetCity, "e.g. Tokyo") { city ->
        if (city.isBlank()) return@textDialog
        lifecycleScope.launch {
            val tz = withContext(Dispatchers.IO) { WidgetData.cityTimeZone(city) }
            if (tz != null) { prefs.widgetCity = city; prefs.widgetCityTz = tz.timeZoneId; prefs.widgetCityLabel = tz.label }
            else { prefs.widgetCity = city; prefs.widgetCityLabel = city }
            applyFrontChange(clockCard) { buildClock() }
        }
    }

    private fun editTeam() {
        val placement = if (prefs.widgetHomeLeft) "Layout: home team on left" else "Layout: my team on left"
        iosActionSheet("Sports", listOf("League · $league", "Team · ${prefs.followedTeam.name}", placement), -1) { which ->
            when (which) {
                0 -> pickLeague()
                1 -> pickTeam()
                2 -> { prefs.widgetHomeLeft = !prefs.widgetHomeLeft; applyFrontChange(sportsCard) { loadSports() } }
            }
        }
    }

    private val league get() = if (prefs.widgetNfl) "NFL" else "MLB"

    private fun pickLeague() {
        iosActionSheet("League", listOf("MLB", "NFL"), if (prefs.widgetNfl) 1 else 0) {
            prefs.widgetNfl = it == 1
            applyFrontChange(sportsCard) { loadSports() }
        }
    }

    private fun pickTeam() {
        val teams = prefs.widgetTeams
        val current = teams.indexOf(prefs.followedTeam)
        iosActionSheet("$league teams", teams.map { it.name }, current, teams) { i ->
            prefs.followedTeam = teams[i]
            applyFrontChange(sportsCard) { loadSports() }
        }
    }

    // ---------------- edit mode: jiggle + flip-to-settings ----------------

    /** The resting Edit state: frost the glass fill over the backdrop, white label. The blue circle
     *  and check are driven separately by the morph, so this is safe to re-call at any progress. */
    private fun applyEditGlass() {
        editButton.background = null
        editButton.setTextColor(Color.WHITE)
        Glass.apply(editGlass, glassBackdrop, pillH / 2f, tint = 0.34f, light = 0.16f, opacity = 0.86f)
    }

    private fun toggleEditMode() {
        if (flipping.isNotEmpty()) return
        editMode = !editMode
        editCapsule.contentDescription = if (editMode) "Done" else "Edit"
        if (editMode) {
            sportsJob?.cancel()
            pauseNews()
            // Pause the live refreshers so nothing rebuilds a card's front (wiping a flipped back) mid-edit.
            sportsHandler.removeCallbacks(sportsRefresh); newsHandler.removeCallbacks(newsRefresh); newsHandler.removeCallbacks(newsRotate)
            startJiggle()
        } else {
            // A flipped sports card must finish turning before its children can be replaced.
            val turning = flippedCard === sportsCard
            if (turning) dirtyCards.add(sportsCard)
            flippedCard?.let { unflip(it) }
            stopJiggle()
            if (!turning) loadSports(refresh = true)
            if (newsCard !in flipping) resumeNews()
        }
        animateEdit(editMode)
    }

    /** Morph the Edit control: the pill collapses right into a blue glass circle (label fades out,
     *  check fades/scales in) for Done, and expands back for Edit. One ValueAnimator lerps width +
     *  the cross-fades, with the same iOS ease-out the tab bar uses. */
    private fun animateEdit(toDone: Boolean) {
        editAnim?.cancel()
        editAnim = android.animation.ValueAnimator.ofFloat(editProgress, if (toDone) 1f else 0f).apply {
            duration = 300
            interpolator = editEase
            addUpdateListener { setEditProgress(it.animatedValue as Float) }
            start()
        }
    }

    private fun setEditProgress(p: Float) {
        editProgress = p
        editCapsule.layoutParams = editCapsule.layoutParams.apply { width = (pillW + (pillH - pillW) * p).toInt() }
        editCapsule.invalidateOutline()
        editButton.alpha = (1f - 2f * p).coerceAtLeast(0f)
        blueFill.alpha = p
        checkView.alpha = (2f * p - 1f).coerceAtLeast(0f)
        val s = 0.6f + 0.4f * p
        checkView.scaleX = s; checkView.scaleY = s
    }

    /** Apply a setting that changes a card's FRONT: if that card is flipped open, defer the rebuild
     *  until it flips back (so removeAllViews doesn't wipe the settings panel); otherwise rebuild now. */
    private fun applyFrontChange(card: FrameLayout, rebuild: () -> Unit) {
        if (editMode && flippedCard == card) { dirtyCards.add(card); refreshBack(card) }
        else rebuild()
    }

    private fun rebuildFront(card: FrameLayout) = when (card) {
        weatherCard -> loadWeather()
        clockCard -> buildClock()
        calendarCard -> buildCalendar()
        newsCard -> loadNews()
        sportsCard -> loadSports()
        else -> {}
    }

    private fun startJiggle() {
        stopJiggle()
        editableCards.forEachIndexed { i, c ->
            val a = android.animation.ObjectAnimator.ofFloat(c, View.ROTATION, -1.1f, 1.1f).apply {
                duration = 130
                repeatCount = android.animation.ValueAnimator.INFINITE
                repeatMode = android.animation.ValueAnimator.REVERSE
                startDelay = (i * 21).toLong()
            }
            a.start(); cardJiggle[c] = a
        }
    }

    private fun stopJiggle() {
        cardJiggle.values.forEach { it.cancel() }
        cardJiggle.clear()
        editableCards.forEach { it.rotation = 0f }
    }

    /** Flip a card between its live face and its settings panel (back). One open at a time. */
    private fun flipCard(card: FrameLayout) {
        if (flipping.isNotEmpty()) return   // ignore taps while any card is mid-flip (prevents edge-on stalls)
        if (flippedCard == card) { unflip(card); return }
        flippedCard?.let { unflip(it) }
        cardJiggle[card]?.cancel(); card.rotation = 0f   // steady while its settings show
        val back = cardBacks.getOrPut(card) {
            buildBack(card).also { card.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)); it.visibility = View.GONE; it.silenceTapSounds() }
        }
        flip(card, back, showBack = true)
        flippedCard = card
    }

    private fun unflip(card: FrameLayout) {
        val back = cardBacks[card] ?: return
        val dirty = card in dirtyCards
        flip(card, back, showBack = false)
        if (flippedCard == card) flippedCard = null
        if (editMode) cardJiggle[card]?.start()
        // After the flip settles, drop the back view entirely (always rebuilt fresh on next flip) and
        // rebuild the front if a setting changed while it was open.
        card.postDelayed({
            cardBacks.remove(card)?.let { card.removeView(it) }
            if (dirty) { dirtyCards.remove(card); rebuildFront(card) }
            else if (card === newsCard) resumeNews()
        }, 320)
    }

    private val flipping = HashSet<FrameLayout>()

    /** Two-stage 3D flip of the whole card; swap which children show at the 90° midpoint. [flipping]
     *  tracks the in-flight animation so a second flip can't start mid-way and leave the card stuck
     *  edge-on (see the guard in flipCard). */
    private fun flip(card: FrameLayout, back: View, showBack: Boolean) {
        flipping.add(card)
        card.cameraDistance = 9000 * resources.displayMetrics.density
        val fronts = (0 until card.childCount).map { card.getChildAt(it) }.filter { it !== back }
        card.animate().rotationY(90f).setDuration(140)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction {
                fronts.forEach { it.visibility = if (showBack) View.GONE else View.VISIBLE }
                back.visibility = if (showBack) View.VISIBLE else View.GONE
                card.rotationY = -90f
                card.animate().rotationY(0f).setDuration(140)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .withEndAction { flipping.remove(card) }.start()
            }.start()
    }

    // ---- settings-panel scaffolding ----

    private fun buildBack(card: FrameLayout): View = when (card) {
        weatherCard -> backPanel("Weather") { col ->
            col.addView(settingRow("Location", prefs.widgetZip.ifBlank { "Set ZIP or city" }) { editWeather() })
        }
        clockCard -> backPanel("World Clock") { col ->
            col.addView(settingRow("City", prefs.widgetCityLabel.ifBlank { prefs.widgetCity.ifBlank { "Set a city" } }) { editCity() })
        }
        calendarCard -> backPanel("Calendar") { col ->
            col.addView(toggleRow("Start week on Monday", prefs.weekStartMonday) {
                prefs.weekStartMonday = it; applyFrontChange(calendarCard) { buildCalendar() }
            })
        }
        newsCard -> backPanel("News") { col ->
            col.addView(settingRow("Topic", prefs.widgetNewsTopic) { pickNewsTopic() })
            col.addView(divider())
            col.addView(tv(14f, gray, regular, "Rotate stories every").apply { setPadding(0, dp(10), 0, dp(6)) })
            col.addView(chipRow(listOf("8s" to 8, "12s" to 12, "20s" to 20, "30s" to 30), prefs.widgetNewsRotateSec) {
                prefs.widgetNewsRotateSec = it; scheduleNewsRotation(); refreshBack(newsCard)
            })
            col.addView(divider())
            col.addView(tv(14f, gray, regular, "Refresh headlines every").apply { setPadding(0, dp(10), 0, dp(6)) })
            col.addView(chipRow(listOf("15m" to 15, "30m" to 30, "60m" to 60), prefs.widgetNewsIntervalMin) {
                prefs.widgetNewsIntervalMin = it; scheduleNews(); refreshBack(newsCard)
            })
        }
        sportsCard -> backPanel("Sports") { col ->
            col.addView(settingRow("League", league) { pickLeague() })
            col.addView(divider())
            col.addView(settingRow("Team", prefs.followedTeam.name) { pickTeam() })
            col.addView(divider())
            col.addView(toggleRow("My team on left", !prefs.widgetHomeLeft) {
                prefs.widgetHomeLeft = !it; applyFrontChange(sportsCard) { loadSports() }
            })
        }
        else -> backPanel("Widget") {}
    }

    /** Re-sync a back panel's displayed values after an edit dialog changes them (rebuild it). */
    private fun refreshBack(card: FrameLayout) {
        val old = cardBacks[card] ?: return
        val showing = old.visibility == View.VISIBLE
        card.removeView(old)
        val fresh = buildBack(card).also {
            card.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            it.visibility = if (showing) View.VISIBLE else View.GONE
            it.silenceTapSounds()
        }
        cardBacks[card] = fresh
    }

    private fun backPanel(title: String, build: (LinearLayout) -> Unit): View {
        val pad = dp(26)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { cornerRadius = cardRadius; setColor(0xF21A1C22.toInt()) }
        }
        col.addView(tv(15f, gray, semi, title.uppercase(Locale.US)).apply { letterSpacing = 0.06f; setPadding(0, 0, 0, dp(6)) })
        build(col)
        return col
    }

    private fun settingRow(label: String, value: String, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(14)); isClickable = true; setOnClickListener { onClick() }
        }
        row.addView(tv(17f, Color.WHITE, regular, label), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(tv(16f, gray, regular, "$value  \u203A").apply { maxLines = 1 })
        return row
    }

    private fun toggleRow(label: String, initial: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(14), 0, dp(14))
        }
        row.addView(tv(17f, Color.WHITE, regular, label), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val sw = IosSwitch(this).apply { isChecked = initial; setOnCheckedChangeListener { _, v -> onChange(v) } }
        row.addView(sw, LinearLayout.LayoutParams(dp(50), dp(30)))
        return row
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(0x1AFFFFFF); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
    }

    /** A row of rounded pill chips; the chip whose value == [selected] is filled white. */
    private fun chipRow(options: List<Pair<String, Int>>, selected: Int, onPick: (Int) -> Unit): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        options.forEachIndexed { i, (label, value) ->
            val sel = selected == value
            row.addView(TextView(this).apply {
                text = label; setTextColor(if (sel) 0xFF101114.toInt() else Color.WHITE); typeface = semi
                setTextSize(TypedValue.COMPLEX_UNIT_PX, 15f * scale); gravity = Gravity.CENTER; includeFontPadding = false
                setPadding(dp(14), dp(9), dp(14), dp(9)); isClickable = true
                background = GradientDrawable().apply { cornerRadius = dpf(18f); setColor(if (sel) 0xFFFFFFFF.toInt() else 0x22FFFFFF) }
                setOnClickListener { onPick(value) }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { if (i > 0) marginStart = dp(10) })
        }
        return row
    }

    private fun pickNewsTopic() {
        val topics = WidgetData.NEWS_TOPICS
        val cur = topics.indexOf(prefs.widgetNewsTopic)
        iosActionSheet("News topic", topics, cur) { i ->
            prefs.widgetNewsTopic = topics[i]; applyFrontChange(newsCard) { loadNews() }
        }
    }

    private fun scheduleNews() {
        newsHandler.removeCallbacks(newsRefresh)
        if (!dashboardActive || editMode || isDestroyed || isFinishing) return
        val ms = prefs.widgetNewsIntervalMin.coerceAtLeast(5) * 60_000L
        newsHandler.postDelayed(newsRefresh, ms)
    }

    private fun goImmersive() {
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
    }

    private companion object {
        /** Reference panel width (px) the dashboard proportions were designed against. */
        const val DESIGN_WIDTH = 800f
    }
}
