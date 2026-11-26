package com.fasha.threefingershot.screenlens

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.fasha.threefingershot.R
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Seamless Full-Screen Native Arabic Translation + Native Word/Paragraph Mark & Select Overlay.
 * - Matches the page's exact active system font (Typeface.DEFAULT / DEFAULT_BOLD), original ink color,
 *   original font size, bullet points, and untouched icons on 100% opaque pure page background!
 * - Native text selection (Mark): tap any word to highlight, double-tap to select paragraph, or drag
 *   the start/end handles across words & multiple paragraphs -> floating Copy / Original / Select All / Share / Search bar!
 * - Built-in Scroll Up (↑) & Scroll Down (↓) buttons on the tiny draggable mini-pill for reading long posts seamlessly!
 */
@SuppressLint("ViewConstructor")
class ScreenLensOverlayView(
    context: Context,
    private val capturedBitmap: Bitmap,
    private val callbacks: Callbacks,
    initialPillTx: Float = 0f,
    initialPillTy: Float = 0f
) : FrameLayout(context) {

    interface Callbacks {
        fun onScrollPage(scrollDown: Boolean)
        fun onCopyText(text: String, toastMessage: String)
        fun onShareText(text: String)
        fun onSearchWeb(query: String)
        fun onCallPhone(dialNumber: String)
        fun onOpenWhatsApp(whatsAppDigits: String, packageName: String?)
        fun availableWhatsAppPackages(): List<String>
        fun onSaveContact(dialNumber: String)
        fun onOpenUrl(url: String)
        fun onSendEmail(email: String)
        fun onDismiss()
    }

    // Unified DayNight Carbon/Alabaster, Emerald Jade & Warm Champagne Gold Palette (Zero Purple, Zero Blue)
    private val isNightMode =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private val colSurfaceTop = Color.parseColor(if (isNightMode) "#F5121514" else "#FAFFFFFF")
    private val colSurfaceBot = Color.parseColor(if (isNightMode) "#F5171C1A" else "#FAF6F7F5")
    private val colCardInner = Color.parseColor(if (isNightMode) "#E8191E1C" else "#F5F6F7F5")
    private val colRim = Color.parseColor(if (isNightMode) "#4D10B981" else "#3D059669")
    private val colActiveBorder = Color.parseColor(if (isNightMode) "#34D399" else "#059669")
    private val colSubtleBorder = Color.parseColor(if (isNightMode) "#2D3532" else "#D5DBD7")
    private val colTrackFill = Color.parseColor(if (isNightMode) "#1CFFFFFF" else "#1018181B")
    private val colTintFill = Color.parseColor(if (isNightMode) "#1E10B981" else "#F2F4F2")
    private val colAccentStart = Color.parseColor(if (isNightMode) "#10B981" else "#059669")
    private val colAccentEnd = Color.parseColor(if (isNightMode) "#059669" else "#047857")
    private val colAccentStroke = Color.parseColor(if (isNightMode) "#806EE7B7" else "#66047857")
    private val colAccentDot = Color.parseColor(if (isNightMode) "#34D399" else "#059669")
    private val colHairline = Color.parseColor(if (isNightMode) "#2EFFFFFF" else "#2418181B")
    private val colGripTint = Color.parseColor(if (isNightMode) "#A1A1AA" else "#71717A")
    private val colSelectedChipFill = Color.parseColor(if (isNightMode) "#2B10B981" else "#1C059669")
    private val colTextPrimary = Color.parseColor(if (isNightMode) "#FAFAFA" else "#18181B")
    private val colTextSecondary = Color.parseColor(if (isNightMode) "#D4D4D8" else "#52525B")
    private val colTextMuted = Color.parseColor(if (isNightMode) "#A1A1AA" else "#71717A")
    private val colEmeraldBorder = Color.parseColor(if (isNightMode) "#7710B981" else "#80059669")
    private val colEmeraldFill = Color.parseColor(if (isNightMode) "#2410B981" else "#18059669")
    private val colEmeraldText = Color.parseColor(if (isNightMode) "#6EE7B7" else "#047857")
    private val colEntitiesBorder = Color.parseColor(if (isNightMode) "#77F59E0B" else "#80D97706")
    private val colEntitiesFill = Color.parseColor(if (isNightMode) "#24F59E0B" else "#18F59E0B")
    private val colEntitiesText = Color.parseColor(if (isNightMode) "#FCD34D" else "#B45309")
    private val colDangerFill = Color.parseColor(if (isNightMode) "#28F43F5E" else "#18E11D48")
    private val colDangerBorder = Color.parseColor(if (isNightMode) "#77F43F5E" else "#80E11D48")
    private val colDangerText = Color.parseColor(if (isNightMode) "#FDA4AF" else "#BE123C")
    private val colSelectHighlight = Color.parseColor(if (isNightMode) "#4410B981" else "#36059669")
    private val colSelectHandle = Color.parseColor(if (isNightMode) "#FF10B981" else "#FF059669")

    private val density = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dpF(v: Float): Float = v * density

    private val lensCanvas: LensCanvasView
    private val statusBannerCard: LinearLayout
    private val statusPulseDot: View
    private val statusToastPill: TextView

    // Native-style Floating Selection Capsule (HorizontalScrollView prevents clipping on narrow screens / large fonts)
    private val selectionActionBar: HorizontalScrollView

    // Unified Stadium Capsule Dock
    private val floatingPill: LinearLayout
    private val pillScroll: HorizontalScrollView
    private val segTabArabic: TextView
    private val segTabOriginal: TextView
    private val scrollUpBtn: View
    private val scrollDownBtn: View
    private val copyPill: LinearLayout
    private val copyIcon: View
    private val copyLabelTv: TextView
    private val entitiesToggleBtn: LinearLayout
    private val entitiesToggleLabel: TextView

    // Expandable Smart Entities Sheet (Phones / EGP Prices / Links / Emails / Codes)
    private val entitiesPopoverCard: LinearLayout
    private val entitiesPopoverHeaderTv: TextView
    private val entitiesScrollView: ScrollView
    private val entitiesItemsContainer: LinearLayout

    private var currentBlocks: List<OcrTextBlock> = emptyList()
    private var currentEntities: List<SmartEntity> = emptyList()
    private var showTranslated: Boolean = true
    private var isEntitiesPopoverOpen: Boolean = false
    private var isChromeVisible: Boolean = true
    private var topInsetPx: Int = dp(32)
    private var bottomInsetPx: Int = dp(24)

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        layoutDirection = LAYOUT_DIRECTION_LTR
        setBackgroundColor(Color.parseColor(if (isNightMode) "#FF090A0A" else "#FFF6F7F5"))

        // 1. Full-screen seamless native translated canvas with word/paragraph selection
        lensCanvas = LensCanvasView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        addView(lensCanvas)

        // 2. Top Status Capsule (dot + EN->AR badge + status message)
        statusBannerCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            elevation = dpF(14f)
            setPadding(dp(12), dp(7), dp(15), dp(7))
            background = auroraGradientDrawable(colSurfaceTop, colSurfaceBot, colRim, dpF(999f), dpF(1.2f))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = topInsetPx + dp(10)
            }
        }
        statusPulseDot = View(context).apply {
            background = solidPillDrawable(colAccentDot, dpF(999f))
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(8)
            }
        }
        statusBannerCard.addView(statusPulseDot)
        statusToastPill = TextView(context).apply {
            text = ""
            setTextColor(colTextPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
        }
        statusBannerCard.addView(statusToastPill)
        addView(statusBannerCard)

        // 3. Selection Action Capsule (Copy | Original | All | Share | Search) inside HorizontalScrollView
        val selectionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = if (isArabicLocale()) LAYOUT_DIRECTION_RTL else LAYOUT_DIRECTION_LTR
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }
        selectionRow.addView(makeSelectionMenuBtn(context.getString(R.string.lens_btn_copy), isPrimary = true) {
            val txt = lensCanvas.getSelectedText(preferTranslated = showTranslated)
            if (txt.isNotEmpty()) {
                performCopy(txt, context.getString(R.string.lens_copied_selection))
                lensCanvas.clearSelection()
            }
        })
        selectionRow.addView(makeSelectionMenuBtn(context.getString(R.string.lens_btn_original)) {
            val txt = lensCanvas.getSelectedOriginalBlocksText()
            if (txt.isNotEmpty()) {
                performCopy(txt, context.getString(R.string.lens_copied_original))
                lensCanvas.clearSelection()
            }
        })
        selectionRow.addView(makeSelectionMenuBtn(context.getString(R.string.lens_btn_all)) {
            lensCanvas.selectAllText()
        })
        selectionRow.addView(makeSelectionMenuBtn(context.getString(R.string.lens_btn_share)) {
            val txt = lensCanvas.getSelectedText(preferTranslated = showTranslated)
            if (txt.isNotEmpty()) callbacks.onShareText(txt)
        })
        selectionRow.addView(makeSelectionMenuBtn(context.getString(R.string.lens_btn_search), isLast = true) {
            val txt = lensCanvas.getSelectedText(preferTranslated = showTranslated)
            if (txt.isNotEmpty()) callbacks.onSearchWeb(txt)
        })
        selectionActionBar = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            elevation = dpF(18f)
            background = auroraGradientDrawable(colSurfaceTop, colSurfaceBot, colRim, dpF(999f), dpF(1.25f))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            addView(selectionRow)
        }
        addView(selectionActionBar)

        // 4. Extracted Data Sheet (Phones / EGP Prices / Links / Emails / Codes)
        entitiesPopoverCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = if (isArabicLocale()) LAYOUT_DIRECTION_RTL else LAYOUT_DIRECTION_LTR
            visibility = View.GONE
            elevation = dpF(18f)
            background = auroraGradientDrawable(colSurfaceTop, colSurfaceBot, colRim, dpF(24f), dpF(1.25f))
            setPadding(dp(15), dp(10), dp(15), dp(14))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
                bottomMargin = bottomInsetPx + dp(74)
                marginStart = dp(12)
                marginEnd = dp(12)
            }
        }
        // Subtle top sheet handle accent
        entitiesPopoverCard.addView(View(context).apply {
            background = solidPillDrawable(colRim, dpF(999f))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
        })
        val entHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        entitiesPopoverHeaderTv = TextView(context).apply {
            text = context.getString(R.string.lens_extracted_data)
            setTextColor(colActiveBorder)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        entHeaderRow.addView(entitiesPopoverHeaderTv)
        entHeaderRow.addView(TextView(context).apply {
            text = context.getString(R.string.lens_btn_hide)
            setTextColor(colTextSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = glassRoundedDrawable(colTintFill, colSubtleBorder, dpF(999f), dpF(1f))
            setOnClickListener {
                isEntitiesPopoverOpen = false
                updateEntitiesPopoverVisibility()
            }
        })
        entitiesPopoverCard.addView(entHeaderRow)

        entitiesItemsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        entitiesScrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
            addView(entitiesItemsContainer)
        }
        entitiesPopoverCard.addView(entitiesScrollView)
        addView(entitiesPopoverCard)

        // 5. Unified Stadium Capsule Dock: grip (left) & closeOrb (right) stay pinned outside the scroll container
        // so buttons NEVER clip at the pill edges even when Entities badge appears or large/custom fonts are used!
        floatingPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = auroraGradientDrawable(colSurfaceTop, colSurfaceBot, colRim, dpF(999f), dpF(1.3f))
            setPadding(dp(7), dp(5), dp(7), dp(5))
            elevation = dpF(20f)
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = bottomInsetPx + dp(12)
                marginStart = dp(8)
                marginEnd = dp(8)
            }
        }

        // Tactile 6-dot vector drag handle (pinned left)
        val gripHandle = LensVectorIconView(context, LensIconKind.GRIP, colGripTint).apply {
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(36)).apply {
                marginEnd = dp(4)
            }
        }
        floatingPill.addView(gripHandle)

        val pillContentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Dual-State Segmented Mode Capsule: [ الترجمة | الأصل ]
        val modeSegmentTrack = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassRoundedDrawable(colTrackFill, colSubtleBorder, dpF(999f), dpF(1f))
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(38)).apply {
                marginEnd = dp(5)
            }
        }
        segTabArabic = makeSegmentTab(context.getString(R.string.lens_btn_arabic)) {
            if (!showTranslated) {
                lightTick()
                showTranslated = true
                updateCompareVisual()
                lensCanvas.setShowTranslated(true)
            }
        }
        segTabOriginal = makeSegmentTab(context.getString(R.string.lens_btn_original)) {
            if (showTranslated) {
                lightTick()
                showTranslated = false
                updateCompareVisual()
                lensCanvas.setShowTranslated(false)
            }
        }
        modeSegmentTrack.addView(segTabArabic)
        modeSegmentTrack.addView(segTabOriginal)
        pillContentRow.addView(modeSegmentTrack)

        // Crisp Vector Scroll Capsule (⌃ / ⌄)
        val scrollGroup = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassRoundedDrawable(colTintFill, colSubtleBorder, dpF(999f), dpF(1f))
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(38)).apply {
                marginEnd = dp(5)
            }
        }
        scrollUpBtn = makeVectorRoundBtn(
            LensIconKind.CHEVRON_UP,
            colTextPrimary,
            context.getString(R.string.lens_cd_scroll_up)
        ) { callbacks.onScrollPage(scrollDown = false) }
        scrollDownBtn = makeVectorRoundBtn(
            LensIconKind.CHEVRON_DOWN,
            colTextPrimary,
            context.getString(R.string.lens_cd_scroll_down)
        ) { callbacks.onScrollPage(scrollDown = true) }
        scrollGroup.addView(scrollUpBtn)
        scrollGroup.addView(makeHairlineDivider(16))
        scrollGroup.addView(scrollDownBtn)
        pillContentRow.addView(scrollGroup)

        // Copy Pill (automatically compacts into a clean circular icon orb when Entities appear on narrow screens)
        copyPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            contentDescription = context.getString(R.string.lens_cd_copy_all)
            background = glassRoundedDrawable(colTintFill, colSubtleBorder, dpF(999f), dpF(1f))
            setPadding(dp(10), 0, dp(11), 0)
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(38))
            setOnClickListener { copyAllVisibleText() }
        }
        copyIcon = LensVectorIconView(context, LensIconKind.COPY, colActiveBorder).apply {
            layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                marginEnd = dp(5)
            }
        }
        copyPill.addView(copyIcon)
        copyLabelTv = TextView(context).apply {
            text = context.getString(R.string.lens_btn_copy)
            setTextColor(colTextPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        copyPill.addView(copyLabelTv)
        pillContentRow.addView(copyPill)

        // Warm Champagne Gold Smart Entities Pill (auto-shown when phones / EGP prices / links exist)
        entitiesToggleBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            contentDescription = context.getString(R.string.lens_cd_entities)
            setPadding(dp(9), 0, dp(10), 0)
            background = glassRoundedDrawable(colEntitiesFill, colEntitiesBorder, dpF(999f), dpF(1.1f))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(38)).apply {
                marginStart = dp(5)
            }
            setOnClickListener {
                lightTick()
                isEntitiesPopoverOpen = !isEntitiesPopoverOpen
                if (isEntitiesPopoverOpen) lensCanvas.clearSelection()
                updateEntitiesPopoverVisibility()
            }
        }
        entitiesToggleBtn.addView(LensVectorIconView(context, LensIconKind.LAYERS, colEntitiesText).apply {
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply {
                marginEnd = dp(4)
            }
        })
        entitiesToggleLabel = TextView(context).apply {
            text = ""
            setTextColor(colEntitiesText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        entitiesToggleBtn.addView(entitiesToggleLabel)
        pillContentRow.addView(entitiesToggleBtn)

        pillScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(10))
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 1f)
            addView(pillContentRow)
        }
        floatingPill.addView(pillScroll)

        // Circular Frosted Rose Close Orb (pinned right — NEVER clipped!)
        val closeOrb = FrameLayout(context).apply {
            contentDescription = context.getString(R.string.lens_cd_close)
            background = glassRoundedDrawable(colDangerFill, colDangerBorder, dpF(999f), dpF(1.1f))
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                marginStart = dp(5)
            }
            setOnClickListener {
                lightTick()
                callbacks.onDismiss()
            }
        }
        closeOrb.addView(LensVectorIconView(context, LensIconKind.CLOSE, colDangerText).apply {
            layoutParams = LayoutParams(dp(15), dp(15), Gravity.CENTER)
        })
        floatingPill.addView(closeOrb)

        updateCompareVisual()
        attachPillDragHandler(floatingPill, floatingPill)
        attachPillDragHandler(gripHandle, floatingPill)
        floatingPill.translationX = initialPillTx
        floatingPill.translationY = initialPillTy
        addView(floatingPill)
        adaptFloatingPillToWidth()

        setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                topInsetPx = max(sys.top, dp(24))
                bottomInsetPx = max(sys.bottom, dp(16))
            } else {
                @Suppress("DEPRECATION")
                topInsetPx = max(insets.systemWindowInsetTop, dp(24))
                @Suppress("DEPRECATION")
                bottomInsetPx = max(insets.systemWindowInsetBottom, dp(16))
            }
            (statusBannerCard.layoutParams as LayoutParams).topMargin = topInsetPx + dp(10)
            (floatingPill.layoutParams as LayoutParams).bottomMargin = bottomInsetPx + dp(10)
            (entitiesPopoverCard.layoutParams as LayoutParams).bottomMargin = bottomInsetPx + dp(68)
            requestLayout()
            insets
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && w != oldw) {
            adaptFloatingPillToWidth(w)
        }
    }

    /**
     * Automatically adapts the bottom dock so all buttons (including the green Entities pill and red Close orb)
     * fit cleanly inside the stadium capsule with zero cut-off edges on any screen width or custom system font.
     */
    private fun adaptFloatingPillToWidth(containerWidthPx: Int = width) {
        val availW = (if (containerWidthPx > 0) containerWidthPx else resources.displayMetrics.widthPixels) - dp(16)
        if (availW <= 0) return

        fun applyTier(compactCopy: Boolean, tight: Boolean) {
            val tabPad = dp(if (tight) 7 else if (compactCopy) 9 else 10)
            val tabTextSp = if (tight) 11.5f else 12f
            segTabArabic.setPadding(tabPad, 0, tabPad, 0)
            segTabOriginal.setPadding(tabPad, 0, tabPad, 0)
            segTabArabic.setTextSize(TypedValue.COMPLEX_UNIT_SP, tabTextSp)
            segTabOriginal.setTextSize(TypedValue.COMPLEX_UNIT_SP, tabTextSp)

            val scrollBtnW = dp(if (tight) 29 else 33)
            (scrollUpBtn.layoutParams as? LinearLayout.LayoutParams)?.width = scrollBtnW
            (scrollDownBtn.layoutParams as? LinearLayout.LayoutParams)?.width = scrollBtnW

            if (compactCopy) {
                copyLabelTv.visibility = View.GONE
                copyPill.setPadding(0, 0, 0, 0)
                (copyPill.layoutParams as? LinearLayout.LayoutParams)?.width = dp(38)
                (copyIcon.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = 0
            } else {
                copyLabelTv.visibility = View.VISIBLE
                copyPill.setPadding(dp(10), 0, dp(11), 0)
                (copyPill.layoutParams as? LinearLayout.LayoutParams)?.width = LayoutParams.WRAP_CONTENT
                (copyIcon.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = dp(5)
            }
            val entPad = dp(if (tight) 8 else 9)
            entitiesToggleBtn.setPadding(entPad, 0, entPad + dp(1), 0)
        }

        fun measureUnconstrainedPillWidth(): Int {
            floatingPill.measure(
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            )
            return floatingPill.measuredWidth
        }

        // Tier 0: Full spacious dock with "Copy" text
        applyTier(compactCopy = false, tight = false)
        if (measureUnconstrainedPillWidth() > availW) {
            // Tier 1: Compact circular Copy icon orb (saves ~46dp so Entities + all controls fit cleanly!)
            applyTier(compactCopy = true, tight = false)
            if (measureUnconstrainedPillWidth() > availW) {
                // Tier 2: Extra-tight tabs & chevrons for narrow 320-360dp screens or wide custom fonts
                applyTier(compactCopy = true, tight = true)
            }
        }

        pillScroll.scrollTo(0, 0)
        val finalW = measureUnconstrainedPillWidth().coerceAtMost(availW)
        val maxTx = ((availW + dp(16) - finalW) * 0.5f - dpF(6f)).coerceAtLeast(0f)
        floatingPill.translationX = floatingPill.translationX.coerceIn(-maxTx, maxTx)
        floatingPill.requestLayout()
    }

    private fun auroraGradientDrawable(
        topColor: Int,
        bottomColor: Int,
        strokeColor: Int,
        radius: Float,
        strokeW: Float
    ): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(topColor, bottomColor)
        ).apply {
            cornerRadius = radius
            setStroke(strokeW.toInt().coerceAtLeast(1), strokeColor)
        }
    }

    private fun activeAccentPillDrawable(radius: Float): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(colAccentStart, colAccentEnd)
        ).apply {
            cornerRadius = radius
            setStroke(dp(1).coerceAtLeast(1), colAccentStroke)
        }
    }

    private fun makeSegmentTab(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
            setOnClickListener { onClick() }
        }
    }

    private fun makeHairlineDivider(heightDp: Int): View {
        return View(context).apply {
            setBackgroundColor(colHairline)
            layoutParams = LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(heightDp)).apply {
                marginStart = dp(1)
                marginEnd = dp(1)
            }
        }
    }

    private fun solidPillDrawable(fill: Int, radius: Float): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = radius
            setColor(fill)
        }
    }

    private fun makeVectorRoundBtn(kind: LensIconKind, tint: Int, cd: String, onClick: () -> Unit): View {
        return FrameLayout(context).apply {
            contentDescription = cd
            layoutParams = LinearLayout.LayoutParams(dp(33), dp(34))
            addView(LensVectorIconView(context, kind, tint).apply {
                layoutParams = LayoutParams(dp(15), dp(15), Gravity.CENTER)
            })
            setOnClickListener { lightTick(); onClick() }
        }
    }

    private fun makeSelectionMenuBtn(
        label: String,
        isPrimary: Boolean = false,
        isLast: Boolean = false,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(if (isPrimary) Color.WHITE else colTextPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(13), 0, dp(13), 0)
            background = if (isPrimary) {
                activeAccentPillDrawable(dpF(999f))
            } else {
                solidPillDrawable(colTintFill, dpF(999f))
            }
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(38)).apply {
                if (!isLast) marginEnd = dp(4)
            }
            setOnClickListener { lightTick(); onClick() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPillDragHandler(touchView: View, targetPill: View) {
        var downRawX = 0f
        var downRawY = 0f
        var startTx = 0f
        var startTy = 0f
        var dragging = false
        val slop = dpF(6f)

        touchView.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX; downRawY = ev.rawY
                    startTx = targetPill.translationX; startTy = targetPill.translationY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        val maxTx = ((width - targetPill.width) * 0.5f - dpF(6f)).coerceAtLeast(0f)
                        val minTy = -(height - topInsetPx - bottomInsetPx - targetPill.height - dpF(24f)).coerceAtLeast(0f)
                        targetPill.translationX = (startTx + dx).coerceIn(-maxTx, maxTx)
                        targetPill.translationY = (startTy + dy).coerceIn(minTy, 0f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    private var backInvokedCallback: Any? = null

    internal fun handleBackAction(): Boolean {
        when {
            lensCanvas.hasSelection() -> lensCanvas.clearSelection()
            isEntitiesPopoverOpen -> {
                isEntitiesPopoverOpen = false
                updateEntitiesPopoverVisibility()
            }
            else -> callbacks.onDismiss()
        }
        return true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val cb = android.window.OnBackInvokedCallback {
                    handleBackAction()
                }
                findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb
                )
                backInvokedCallback = cb
            } catch (_: Throwable) {}
        }
    }

    override fun onDetachedFromWindow() {
        statusBannerCard.removeCallbacks(hideStatusRunnable)
        statusBannerCard.animate().cancel()
        statusPulseDot.animate().cancel()
        floatingPill.animate().cancel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val cb = backInvokedCallback as? android.window.OnBackInvokedCallback
                if (cb != null) {
                    findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb)
                }
            } catch (_: Throwable) {}
            backInvokedCallback = null
        }
        cleanupBitmaps()
        super.onDetachedFromWindow()
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) {
                handleBackAction()
            }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) {
                handleBackAction()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    data class CleanXLimits(
        val leftX: Int,
        val leftHitObstacle: Boolean,
        val rightX: Int,
        val rightHitObstacle: Boolean
    )

    data class PreparedLensRenderData(
        val cleanedBitmap: Bitmap?,
        val cleanXLimitsByBlockId: Map<Int, CleanXLimits>
    )

    fun prepareRenderDataOffThread(
        blocks: List<OcrTextBlock>,
        protectedArabicRects: List<Rect> = emptyList()
    ): PreparedLensRenderData {
        val cleaned = lensCanvas.createCleanedBitmap(blocks, protectedArabicRects)
        val limits = lensCanvas.precomputeCleanXLimits(blocks)
        return PreparedLensRenderData(cleaned, limits)
    }

    fun cleanupBitmaps() {
        lensCanvas.releaseCleanedBitmap()
    }

    fun getPillTranslation(): Pair<Float, Float> = floatingPill.translationX to floatingPill.translationY

    // ── Haptics: light tick on every selection change, double-tick confirm on every copy ──
    private val vibratorService: Vibrator? by lazy {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (_: Throwable) {
            null
        }
    }
    private var lastTickMs = 0L
    private val hideStatusRunnable = Runnable {
        statusPulseDot.animate().cancel()
        statusBannerCard.animate().alpha(0f).setDuration(220L)
            .withEndAction { statusBannerCard.visibility = View.GONE }.start()
    }

    /** Very light, short vibration — used every time the marked text changes. */
    internal fun lightTick() {
        val now = System.currentTimeMillis()
        if (now - lastTickMs < 30L) return
        lastTickMs = now
        try {
            val v = vibratorService ?: return
            if (!v.hasVibrator()) return
            v.vibrate(VibrationEffect.createOneShot(12L, 70))
        } catch (_: Throwable) {}
    }

    /** Crisp, lightweight haptic tick — confirms every copy action consistently across the app. */
    private fun confirmHaptic() {
        com.fasha.threefingershot.HapticFeedbackHelper.playLightCopyHaptic(context)
    }

    /** Single entry point for EVERY copy button in the Smart Lens: haptic + visible ✓ + clipboard. */
    private fun performCopy(text: String, message: String) {
        if (text.isEmpty()) {
            lightTick()
            showStatusPill(message, success = false)
            return
        }
        callbacks.onCopyText(text, message)
        confirmHaptic()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            showStatusPill("✓  $message", success = true)
        }
    }

    fun showScanningState() {
        statusBannerCard.removeCallbacks(hideStatusRunnable)
        statusBannerCard.animate().cancel()
        statusPulseDot.animate().cancel()
        statusPulseDot.background = solidPillDrawable(colAccentDot, dpF(999f))
        statusPulseDot.visibility = View.VISIBLE
        statusPulseDot.alpha = 1f
        statusToastPill.text = "EN ➔ عربي  •  ${context.getString(R.string.lens_scanning)}"
        statusToastPill.setTextColor(colTextPrimary)
        statusBannerCard.background = auroraGradientDrawable(
            colSurfaceTop,
            colSurfaceBot,
            colRim,
            dpF(999f),
            dpF(1.3f)
        )
        statusBannerCard.alpha = 0.98f
        statusBannerCard.visibility = View.VISIBLE
        statusBannerCard.bringToFront()
    }

    fun showTransientError(message: String) = showStatusPill(message, success = false)

    private fun showStatusPill(message: String, success: Boolean) {
        statusBannerCard.removeCallbacks(hideStatusRunnable)
        statusBannerCard.animate().cancel()
        statusPulseDot.animate().cancel()
        statusPulseDot.background = solidPillDrawable(
            if (success) colEmeraldText else colDangerText,
            dpF(999f)
        )
        statusPulseDot.visibility = View.VISIBLE
        statusToastPill.text = message
        statusToastPill.setTextColor(if (success) colEmeraldText else colTextPrimary)
        statusBannerCard.background = auroraGradientDrawable(
            colSurfaceTop,
            colSurfaceBot,
            if (success) colEmeraldBorder else colRim,
            dpF(999f),
            dpF(1.2f)
        )
        statusBannerCard.alpha = 1f
        statusBannerCard.visibility = View.VISIBLE
        statusBannerCard.bringToFront()
        statusBannerCard.postDelayed(hideStatusRunnable, 1500L)
    }

    fun updateScanResults(
        blocks: List<OcrTextBlock>,
        entities: List<SmartEntity>,
        mode: TranslationEngineMode?,
        prebuiltCleanedBitmap: Bitmap? = null,
        prebuiltCleanXLimits: Map<Int, CleanXLimits>? = null,
        protectedArabicRects: List<Rect> = emptyList()
    ) {
        statusBannerCard.removeCallbacks(hideStatusRunnable)
        statusBannerCard.animate().cancel()
        statusPulseDot.animate().cancel()
        currentBlocks = blocks
        currentEntities = entities
        lensCanvas.setBlocks(blocks, prebuiltCleanedBitmap, prebuiltCleanXLimits, protectedArabicRects)

        val translatedCount = blocks.count { !it.translatedText.isNullOrBlank() }
        when {
            blocks.isEmpty() && entities.isEmpty() -> {
                showTransientError(context.getString(R.string.lens_empty_text))
            }
            blocks.isNotEmpty() && translatedCount == 0 -> {
                showTransientError(context.getString(R.string.lens_error_network))
            }
            mode == TranslationEngineMode.OFFLINE && translatedCount > 0 -> {
                showStatusPill(context.getString(R.string.lens_offline_badge), success = true)
            }
            else -> {
                statusBannerCard.visibility = View.GONE
            }
        }
        rebuildEntitiesPopover()
    }

    private fun updateSelectionBarPosition(selectionBounds: RectF?) {
        if (selectionBounds == null || selectionBounds.isEmpty || width <= 0 || height <= 0) {
            selectionActionBar.visibility = View.GONE
            return
        }
        isEntitiesPopoverOpen = false
        updateEntitiesPopoverVisibility()
        selectionActionBar.visibility = View.VISIBLE
        val maxBarW = (width - dp(20)).coerceAtLeast(0)
        selectionActionBar.measure(
            MeasureSpec.makeMeasureSpec(maxBarW, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        val barW = selectionActionBar.measuredWidth
        val barH = selectionActionBar.measuredHeight
        val pad = dpF(10f)
        val x = (selectionBounds.centerX() - barW / 2f).coerceIn(pad, (width - barW - pad).coerceAtLeast(pad))
        // Place neatly above the selection; flip below if too close to top status bar
        val aboveY = selectionBounds.top - barH - dpF(14f)
        val belowY = selectionBounds.bottom + dpF(26f)
        val maxY = (height - bottomInsetPx - barH - dp(60)).toFloat().coerceAtLeast(topInsetPx.toFloat())
        val y = if (aboveY >= topInsetPx + dp(6)) aboveY else belowY.coerceAtMost(maxY)

        selectionActionBar.x = x
        selectionActionBar.y = y
    }

    private fun toggleChromeVisibility() {
        isChromeVisible = !isChromeVisible
        floatingPill.animate().cancel()
        if (isChromeVisible) {
            floatingPill.visibility = View.VISIBLE
            floatingPill.animate().alpha(1f).setDuration(140L).setInterpolator(DecelerateInterpolator()).start()
        } else {
            isEntitiesPopoverOpen = false
            updateEntitiesPopoverVisibility()
            floatingPill.animate().alpha(0f).setDuration(140L)
                .withEndAction { floatingPill.visibility = View.GONE }.start()
        }
    }

    private fun updateCompareVisual() {
        if (showTranslated) {
            segTabArabic.setTextColor(Color.WHITE)
            segTabArabic.background = activeAccentPillDrawable(dpF(999f))
            segTabOriginal.setTextColor(colTextMuted)
            segTabOriginal.background = null
        } else {
            segTabOriginal.setTextColor(Color.WHITE)
            segTabOriginal.background = activeAccentPillDrawable(dpF(999f))
            segTabArabic.setTextColor(colTextMuted)
            segTabArabic.background = null
        }
    }

    private fun copyAllVisibleText() {
        val text = if (showTranslated) {
            currentBlocks.mapNotNull { it.translatedText?.takeIf { t -> t.isNotBlank() } ?: it.originalText }
                .joinToString("\n\n")
        } else {
            currentBlocks.joinToString("\n\n") { it.originalText }
        }
        if (text.isBlank()) {
            performCopy("", context.getString(R.string.lens_copied_nothing))
        } else {
            performCopy(
                text,
                if (showTranslated) context.getString(R.string.lens_copied_all_translated)
                else context.getString(R.string.lens_copied_all_original)
            )
        }
    }

    private fun isArabicLocale(): Boolean =
        Locale.getDefault().language.startsWith("ar", ignoreCase = true)

    private fun rebuildEntitiesPopover() {
        entitiesItemsContainer.removeAllViews()
        if (currentEntities.isEmpty()) {
            entitiesToggleBtn.visibility = View.GONE
            isEntitiesPopoverOpen = false
            entitiesPopoverCard.visibility = View.GONE
            adaptFloatingPillToWidth()
            return
        }

        val phones = currentEntities.filterIsInstance<SmartEntity.Phone>()
        val currencies = currentEntities.filterIsInstance<SmartEntity.Currency>()
        val urls = currentEntities.filterIsInstance<SmartEntity.Url>()
        val emails = currentEntities.filterIsInstance<SmartEntity.Email>()
        val codes = currentEntities.filterIsInstance<SmartEntity.SmartCode>()
        val egpLabel = context.getString(R.string.lens_currency_egp)

        entitiesToggleBtn.visibility = View.VISIBLE
        entitiesToggleLabel.text = when {
            phones.isNotEmpty() && currentEntities.size > phones.size -> "${phones.size}+"
            phones.isNotEmpty() -> "${phones.size}"
            currencies.isNotEmpty() -> egpLabel
            else -> "${currentEntities.size}"
        }
        adaptFloatingPillToWidth()

        val summaryParts = mutableListOf<String>()
        if (phones.isNotEmpty()) summaryParts.add(context.getString(R.string.lens_unit_phones, phones.size))
        if (currencies.isNotEmpty()) summaryParts.add(context.getString(R.string.lens_unit_prices, currencies.size))
        if (urls.isNotEmpty()) summaryParts.add(context.getString(R.string.lens_unit_links, urls.size))
        if (emails.isNotEmpty()) summaryParts.add(context.getString(R.string.lens_unit_emails, emails.size))
        if (codes.isNotEmpty()) summaryParts.add(context.getString(R.string.lens_unit_codes, codes.size))
        entitiesPopoverHeaderTv.text = context.getString(R.string.lens_extracted_prefix, summaryParts.joinToString(" • "))

        for (phone in phones) entitiesItemsContainer.addView(buildPhoneCard(phone))

        if (currencies.isNotEmpty()) {
            val hScroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                }
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (cur in currencies) {
                val egpLocalized = cur.formattedEgp.replace("ج.م", egpLabel)
                row.addView(TextView(context).apply {
                    text = "${cur.originalText}  ≈  $egpLocalized"
                    setTextColor(colTextPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = glassRoundedDrawable(colCardInner, colActiveBorder, dpF(12f), dpF(1.1f))
                    layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(6)
                    }
                    setOnClickListener {
                        performCopy("${cur.originalText} ≈ $egpLocalized", context.getString(R.string.lens_copied_price))
                    }
                })
            }
            hScroll.addView(row)
            entitiesItemsContainer.addView(hScroll)
        }

        val copyLabel = context.getString(R.string.lens_btn_copy)
        for (code in codes) {
            entitiesItemsContainer.addView(
                buildCompactActionRow(
                    code.label,
                    code.value,
                    copyLabel,
                    { performCopy(code.value, context.getString(R.string.lens_copied_item, code.label)) },
                    null,
                    null
                )
            )
        }
        val linkBadge = context.getString(R.string.lens_badge_link)
        for (url in urls.take(5)) {
            entitiesItemsContainer.addView(
                buildCompactActionRow(
                    linkBadge,
                    url.displayUrl,
                    context.getString(R.string.lens_btn_open),
                    { callbacks.onOpenUrl(url.openUrl) },
                    copyLabel,
                    { performCopy(url.openUrl, context.getString(R.string.lens_copied_link)) }
                )
            )
        }
        val emailBadge = context.getString(R.string.lens_badge_email)
        for (email in emails.take(4)) {
            entitiesItemsContainer.addView(
                buildCompactActionRow(
                    emailBadge,
                    email.address,
                    context.getString(R.string.lens_btn_send),
                    { callbacks.onSendEmail(email.address) },
                    copyLabel,
                    { performCopy(email.address, context.getString(R.string.lens_copied_email)) }
                )
            )
        }

        val maxDockHeight = (resources.displayMetrics.heightPixels * 0.30f).toInt().coerceAtLeast(dp(160))
        entitiesItemsContainer.measure(
            MeasureSpec.makeMeasureSpec((resources.displayMetrics.widthPixels - dp(48)).coerceAtLeast(0), MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        val measuredH = entitiesItemsContainer.measuredHeight
        entitiesScrollView.layoutParams = (entitiesScrollView.layoutParams as LinearLayout.LayoutParams).apply {
            height = if (measuredH > maxDockHeight) maxDockHeight else LayoutParams.WRAP_CONTENT
        }
        updateEntitiesPopoverVisibility()
    }

    private fun updateEntitiesPopoverVisibility() {
        entitiesPopoverCard.visibility = if (isEntitiesPopoverOpen && currentEntities.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun buildPhoneCard(phone: SmartEntity.Phone): View {
        var activePhone = phone
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = glassRoundedDrawable(colCardInner, colSubtleBorder, dpF(14f), dpF(1f))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        val numberTv = TextView(context).apply {
            text = activePhone.displayNumber
            layoutDirection = LAYOUT_DIRECTION_LTR
            textDirection = TEXT_DIRECTION_LTR
            setTextColor(colTextPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(numberTv)

        val countryPickerScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = if (activePhone.needsCountryPick) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(7)
            }
        }

        val arUi = isArabicLocale()
        val pickerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        countryPickerScroll.addView(pickerRow)

        var pickerBuilt = false
        val countryChips = ArrayList<Pair<String, TextView>>()
        lateinit var countryBadgeTv: TextView

        fun styleCountryChip(tv: TextView, selected: Boolean) {
            tv.setTextColor(if (selected) colTextPrimary else colTextMuted)
            tv.background = glassRoundedDrawable(
                if (selected) colSelectedChipFill else Color.TRANSPARENT,
                if (selected) colActiveBorder else colSubtleBorder,
                dpF(999f),
                dpF(1f)
            )
        }

        // Lazy-build the 55-country selector only when actually expanded (avoids inflating 55+ TextViews per phone card upfront)
        fun ensureCountryPickerBuilt() {
            if (pickerBuilt) return
            pickerBuilt = true
            countryChips.ensureCapacity(SmartEntityExtractor.QUICK_COUNTRY_CHOICES.size)
            for (choice in SmartEntityExtractor.QUICK_COUNTRY_CHOICES) {
                val isSelected = choice.dialCode == activePhone.countryCode
                val chipTv = TextView(context).apply {
                    text = if (arUi) "${choice.nameAr} +${choice.dialCode}" else "${choice.nameEn} +${choice.dialCode}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(11), dp(6), dp(11), dp(6))
                    styleCountryChip(this, isSelected)
                    layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(5)
                    }
                    setOnClickListener {
                        lightTick()
                        activePhone = SmartEntityExtractor.applyCountryCode(activePhone, choice.dialCode)
                        numberTv.text = activePhone.displayNumber
                        val newBadge = if (arUi) activePhone.countryBadge else SmartEntityExtractor.englishCountryBadge(activePhone)
                        countryBadgeTv.text = "$newBadge ▾"
                        countryBadgeTv.setTextColor(colTextSecondary)
                        countryBadgeTv.background = glassRoundedDrawable(Color.TRANSPARENT, colActiveBorder, dpF(999f), dpF(1f))
                        for ((code, tv) in countryChips) {
                            styleCountryChip(tv, code == activePhone.countryCode)
                        }
                        countryPickerScroll.visibility = View.GONE
                    }
                }
                countryChips.add(choice.dialCode to chipTv)
                pickerRow.addView(chipTv)
            }
        }

        countryBadgeTv = TextView(context).apply {
            val badgeLabel = if (arUi) activePhone.countryBadge else SmartEntityExtractor.englishCountryBadge(activePhone)
            text = "$badgeLabel ▾"
            setTextColor(if (activePhone.needsCountryPick) colEmeraldText else colTextSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = glassRoundedDrawable(
                if (activePhone.needsCountryPick) colEmeraldFill else Color.TRANSPARENT,
                if (activePhone.needsCountryPick) colEmeraldBorder else colSubtleBorder,
                dpF(999f),
                dpF(1f)
            )
            setOnClickListener {
                if (countryPickerScroll.visibility == View.VISIBLE) {
                    countryPickerScroll.visibility = View.GONE
                } else {
                    ensureCountryPickerBuilt()
                    countryPickerScroll.visibility = View.VISIBLE
                }
            }
        }
        topRow.addView(countryBadgeTv)
        card.addView(topRow)

        if (activePhone.needsCountryPick) {
            ensureCountryPickerBuilt()
        }
        card.addView(countryPickerScroll)

        val waChooserRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        actionsRow.addView(makeActionChip(context.getString(R.string.lens_btn_copy), colSubtleBorder, Color.TRANSPARENT, colTextPrimary).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(5) }
            setOnClickListener {
                performCopy(activePhone.dialNumber, context.getString(R.string.lens_copied_item, activePhone.displayNumber))
            }
        })
        actionsRow.addView(makeActionChip(context.getString(R.string.lens_btn_call), colActiveBorder, Color.TRANSPARENT, colTextPrimary).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(5) }
            setOnClickListener { callbacks.onCallPhone(activePhone.dialNumber) }
        })
        actionsRow.addView(makeActionChip(context.getString(R.string.lens_btn_whatsapp), colEmeraldBorder, colEmeraldFill, colEmeraldText).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1.2f).apply { marginEnd = dp(5) }
            setOnClickListener {
                val pkgs = callbacks.availableWhatsAppPackages()
                if (pkgs.size >= 2) {
                    waChooserRow.removeAllViews()
                    for (pkg in pkgs) {
                        val label = if (pkg.endsWith(".w4b")) {
                            context.getString(R.string.lens_btn_wa_business)
                        } else {
                            context.getString(R.string.lens_btn_whatsapp)
                        }
                        waChooserRow.addView(makeActionChip(label, colEmeraldBorder, colEmeraldFill, colEmeraldText).apply {
                            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(5) }
                            setOnClickListener { callbacks.onOpenWhatsApp(activePhone.whatsAppDigits, pkg) }
                        })
                    }
                    waChooserRow.visibility =
                        if (waChooserRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                } else {
                    callbacks.onOpenWhatsApp(activePhone.whatsAppDigits, pkgs.firstOrNull())
                }
            }
        })
        actionsRow.addView(makeActionChip(context.getString(R.string.lens_btn_save), colSubtleBorder, Color.TRANSPARENT, colTextSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 0.9f)
            setOnClickListener { callbacks.onSaveContact(activePhone.dialNumber) }
        })
        card.addView(actionsRow)
        card.addView(waChooserRow)
        return card
    }

    private fun buildCompactActionRow(
        badge: String,
        value: String,
        primaryLabel: String,
        onPrimary: () -> Unit,
        secondaryLabel: String?,
        onSecondary: (() -> Unit)?
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassRoundedDrawable(colCardInner, colSubtleBorder, dpF(12f), dpF(1f))
            setPadding(dp(10), dp(7), dp(8), dp(7))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        row.addView(TextView(context).apply {
            text = badge
            setTextColor(colTextMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(7), dp(3), dp(7), dp(3))
            background = glassRoundedDrawable(Color.TRANSPARENT, colSubtleBorder, dpF(8f), dpF(1f))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            }
        })
        row.addView(TextView(context).apply {
            text = value
            setTextColor(colTextPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textDirection = TEXT_DIRECTION_LTR
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        })
        if (secondaryLabel != null && onSecondary != null) {
            row.addView(makeActionChip(secondaryLabel, colSubtleBorder, Color.TRANSPARENT, colTextSecondary).apply {
                layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(5) }
                setPadding(dp(10), 0, dp(10), 0)
                setOnClickListener { onSecondary() }
            })
        }
        row.addView(makeActionChip(primaryLabel, colActiveBorder, Color.TRANSPARENT, colTextPrimary).apply {
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36))
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { onPrimary() }
        })
        return row
    }

    private fun makeActionChip(label: String, strokeColor: Int, fillColor: Int, textColor: Int): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            background = glassRoundedDrawable(fillColor, strokeColor, dpF(10f), dpF(1.1f))
        }
    }

    private fun glassRoundedDrawable(fill: Int, stroke: Int, radius: Float, strokeW: Float): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = radius
            setColor(fill)
            setStroke(strokeW.toInt().coerceAtLeast(1), stroke)
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Inner Seamless Native Page Canvas + Native Text Mark/Selection + Handles
    // ═══════════════════════════════════════════════════════════════════════════

    private data class TextPos(val blockIndex: Int, val offset: Int) : Comparable<TextPos> {
        override fun compareTo(other: TextPos): Int {
            return if (blockIndex != other.blockIndex) blockIndex.compareTo(other.blockIndex)
            else offset.compareTo(other.offset)
        }
    }

    private inner class LensCanvasView(context: Context) : View(context) {

        private var renderedBlocks: List<RenderedBlock> = emptyList()
        private var protectedArabicRects: List<Rect> = emptyList()
        private var showTranslatedBlocks: Boolean = true

        // Native selection state (Mark across single word, sentence, or multiple paragraphs!)
        private var selAnchor: TextPos? = null
        private var selFocus: TextPos? = null
        private var startHandleX = -1f
        private var startHandleY = -1f
        private var endHandleX = -1f
        private var endHandleY = -1f

        private val DRAG_NONE = 0
        private val DRAG_START_HANDLE = 1
        private val DRAG_END_HANDLE = 2
        private val DRAG_SWIPE_SELECT = 3
        private var dragKind = DRAG_NONE
        private var dragFixedPos: TextPos? = null
        private var downX = 0f
        private var downY = 0f
        private var lastTapTime = 0L
        private var lastTapBlockIdx = -1

        private val bitmapSrcRect = Rect()
        private val bitmapDstRect = RectF()
        private val selectionPath = Path()
        private val selectionUnionBounds = RectF()

        private val eraseBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colSelectHighlight
            style = Paint.Style.FILL
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colSelectHandle
            style = Paint.Style.FILL
        }
        private val handleStemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colSelectHandle
            style = Paint.Style.STROKE
            strokeWidth = dpF(2f)
        }

        private var cleanedBitmap: Bitmap? = null
        private var precomputedCleanXLimits: Map<Int, CleanXLimits> = emptyMap()

        private inner class RenderedBlock(
            val source: OcrTextBlock,
            val displayText: String,
            val eraseRect: RectF,
            val textLeftX: Float,
            val textTopY: Float,
            val layout: StaticLayout,
            val inkColor: Int,
            val pureBgColor: Int
        )

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0 && currentBlocks.isNotEmpty()) {
                rebuildRenderedBlocks(currentBlocks)
            }
        }

        fun setShowTranslated(show: Boolean) {
            showTranslatedBlocks = show
            clearSelection()
            invalidate()
        }

        fun setBlocks(
            newBlocks: List<OcrTextBlock>,
            prebuiltCleanedBitmap: Bitmap? = null,
            prebuiltCleanXLimits: Map<Int, CleanXLimits>? = null,
            newProtectedArabicRects: List<Rect> = emptyList()
        ) {
            clearSelection()
            precomputedCleanXLimits = prebuiltCleanXLimits ?: emptyMap()
            protectedArabicRects = newProtectedArabicRects
            if (prebuiltCleanedBitmap != null) {
                cleanedBitmap?.let { if (it !== prebuiltCleanedBitmap && !it.isRecycled) try { it.recycle() } catch (_: Throwable) {} }
                cleanedBitmap = prebuiltCleanedBitmap
            } else {
                buildCleanedBitmap(newBlocks, newProtectedArabicRects)
            }
            rebuildRenderedBlocks(newBlocks)
            invalidate()
        }

        fun hasSelection(): Boolean = selAnchor != null && selFocus != null && selAnchor != selFocus

        private var lastSelectionKey = 0L

        fun clearSelection() {
            lastSelectionKey = 0L
            selAnchor = null
            selFocus = null
            startHandleX = -1f
            endHandleX = -1f
            updateSelectionBarPosition(null)
            invalidate()
        }

        fun selectAllText() {
            if (renderedBlocks.isEmpty()) return
            selAnchor = TextPos(0, 0)
            val lastIdx = renderedBlocks.lastIndex
            selFocus = TextPos(lastIdx, renderedBlocks[lastIdx].displayText.length)
            recomputeSelectionOverlayAndBar()
            invalidate()
        }

        fun getSelectedText(preferTranslated: Boolean): String {
            val a = selAnchor ?: return ""
            val f = selFocus ?: return ""
            val start = minOf(a, f)
            val end = maxOf(a, f)
            if (start == end || renderedBlocks.isEmpty()) return ""

            val sb = StringBuilder()
            for (i in start.blockIndex..end.blockIndex.coerceAtMost(renderedBlocks.lastIndex)) {
                val rb = renderedBlocks[i]
                val txt = if (preferTranslated) rb.displayText else rb.source.originalText
                val sOff = if (i == start.blockIndex) start.offset.coerceIn(0, txt.length) else 0
                val eOff = if (i == end.blockIndex) end.offset.coerceIn(sOff, txt.length) else txt.length
                val piece = if (preferTranslated) txt.substring(sOff, eOff).replace("\u2067", "").replace("\u2069", "").trim() else txt.trim()
                if (piece.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append("\n")
                    sb.append(piece)
                }
            }
            return sb.toString().trim()
        }

        fun getSelectedOriginalBlocksText(): String {
            val a = selAnchor ?: return ""
            val f = selFocus ?: return ""
            val start = minOf(a, f)
            val end = maxOf(a, f)
            if (renderedBlocks.isEmpty()) return ""
            val sb = StringBuilder()
            for (i in start.blockIndex..end.blockIndex.coerceAtMost(renderedBlocks.lastIndex)) {
                val orig = renderedBlocks[i].source.originalText.trim()
                if (orig.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append("\n")
                    sb.append(orig)
                }
            }
            return sb.toString().trim()
        }

        private fun scaleXToView(): Float = if (capturedBitmap.width > 0) width.toFloat() / capturedBitmap.width else 1f
        private fun scaleYToView(): Float = if (capturedBitmap.height > 0) height.toFloat() / capturedBitmap.height else 1f

        fun releaseCleanedBitmap() {
            cleanedBitmap?.let { if (!it.isRecycled) try { it.recycle() } catch (_: Throwable) {} }
            cleanedBitmap = null
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            releaseCleanedBitmap()
        }

        /**
         * Builds a spotless copy of the page where ONLY translated text blocks are removed:
         * - Clamps erase padding strictly against untranslated neighbours & protected visual markers.
         * - On uniform/solid UI backdrops (~90% of screens), fills the tight box cleanly with the
         *   exact perimeter backdrop color + 1px feathered rim (eliminates ALL leftover English
         *   ascenders/descenders, gray horizontal stripes, AA halos, and un-erased colored words!).
         * - On gradients/photos, uses 4-edge bilinear smooth interpolation + hue-agnostic contrast mask.
         */
        fun createCleanedBitmap(
            blocks: List<OcrTextBlock>,
            protectedArabicRects: List<Rect> = emptyList()
        ): Bitmap? {
            if (capturedBitmap.isRecycled) return null
            val targets = blocks.filter { !it.translatedText.isNullOrBlank() }
            if (targets.isEmpty()) return null
            val out = try {
                capturedBitmap.copy(Bitmap.Config.ARGB_8888, true)
            } catch (_: Throwable) {
                null
            } ?: return null
            val untranslated = blocks.filter { it.translatedText.isNullOrBlank() }
            for (b in targets) {
                try { inpaintBlockText(out, b, untranslated, protectedArabicRects) } catch (_: Throwable) {}
            }
            return out
        }

        private fun buildCleanedBitmap(
            blocks: List<OcrTextBlock>,
            protectedArabicRects: List<Rect> = emptyList()
        ) {
            cleanedBitmap?.let { if (!it.isRecycled) try { it.recycle() } catch (_: Throwable) {} }
            cleanedBitmap = createCleanedBitmap(blocks, protectedArabicRects)
        }

        private fun blendColors50(a: Int, b: Int): Int {
            return Color.rgb(
                (Color.red(a) + Color.red(b)) shr 1,
                (Color.green(a) + Color.green(b)) shr 1,
                (Color.blue(a) + Color.blue(b)) shr 1
            )
        }

        private fun cleanAndSmoothEdge(raw: IntArray, inkCol: Int, fallback: Int): IntArray {
            val n = raw.size
            if (n == 0) return raw
            val cleaned = IntArray(n)
            var lastValid = fallback
            for (i in 0 until n) {
                if (colorDistPx(raw[i], inkCol) >= 52) {
                    lastValid = raw[i]
                    cleaned[i] = raw[i]
                } else {
                    cleaned[i] = -1
                }
            }
            var nextValid = lastValid
            for (i in n - 1 downTo 0) {
                if (cleaned[i] == -1) {
                    cleaned[i] = nextValid
                } else {
                    nextValid = cleaned[i]
                }
            }
            // 3-tap box smooth prevents any single noisy edge pixel from producing horizontal/vertical stripes
            if (n < 3) return cleaned
            val smooth = IntArray(n)
            smooth[0] = cleaned[0]
            smooth[n - 1] = cleaned[n - 1]
            for (i in 1 until n - 1) {
                val p0 = cleaned[i - 1]; val p1 = cleaned[i]; val p2 = cleaned[i + 1]
                smooth[i] = Color.rgb(
                    (Color.red(p0) + Color.red(p1) * 2 + Color.red(p2)) shr 2,
                    (Color.green(p0) + Color.green(p1) * 2 + Color.green(p2)) shr 2,
                    (Color.blue(p0) + Color.blue(p1) * 2 + Color.blue(p2)) shr 2
                )
            }
            return smooth
        }

        private fun inpaintBlockText(
            out: Bitmap,
            b: OcrTextBlock,
            untranslatedBlocks: List<OcrTextBlock>,
            protectedArabicRects: List<Rect> = emptyList()
        ) {
            val bw = out.width
            val bh = out.height
            val bd = b.backdropColor
            val inkCol = b.inkColor
            // Adaptive padding scaled to line height catches ML Kit tight descenders (g, y, p, q), ascenders,
            // stylized font overhangs, and launcher drop shadows cleanly without crossing protected Arabic or barriers!
            val padH = (b.avgLineHeightPx * 0.22f).toInt().coerceIn(5, 10)
            val padV = (b.avgLineHeightPx * 0.22f).toInt().coerceIn(4, 9)

            // Check whether a protected Arabic / untranslated neighbor sits right beside each horizontal edge
            var hasNearLeftBarrier = (b.markerBounds != null && b.markerBounds.right >= b.bounds.left - padH - 6)
            var hasNearRightBarrier = false
            fun checkNearSideBarrier(nr: Rect) {
                val vOverlap = min(b.bounds.bottom + padV, nr.bottom) - max(b.bounds.top - padV, nr.top) > 0
                if (!vOverlap) return
                if (nr.right <= b.bounds.left + 4 && nr.right >= b.bounds.left - padH - 8) hasNearLeftBarrier = true
                if (nr.left >= b.bounds.right - 4 && nr.left <= b.bounds.right + padH + 8) hasNearRightBarrier = true
            }
            for (nb in untranslatedBlocks) checkNearSideBarrier(nb.bounds)
            for (ar in protectedArabicRects) checkNearSideBarrier(ar)

            // Bulk-read the probe neighborhood ONCE (eliminates hundreds of per-pixel JNI getPixel calls!)
            val probeX0 = (b.bounds.left - padH).coerceIn(0, bw - 1)
            val probeX1 = (b.bounds.right + padH).coerceIn(probeX0, bw - 1)
            val probeY0 = (b.bounds.top - padV).coerceIn(0, bh - 1)
            val probeY1 = (b.bounds.bottom + padV).coerceIn(probeY0, bh - 1)
            val probeW = probeX1 - probeX0 + 1
            val probeH = probeY1 - probeY0 + 1
            if (probeW < 2 || probeH < 2 || probeW.toLong() * probeH > 3_200_000L) return
            val probeBuf = IntArray(probeW * probeH)
            out.getPixels(probeBuf, 0, probeW, probeX0, probeY0, probeW, probeH)

            fun probePx(gx: Int, gy: Int): Int {
                val cx = gx.coerceIn(probeX0, probeX1) - probeX0
                val cy = gy.coerceIn(probeY0, probeY1) - probeY0
                return probeBuf[cy * probeW + cx]
            }

            fun edgeMatchesBackdrop(xStart: Int, xEnd: Int, yPos: Int): Boolean {
                val y = yPos.coerceIn(0, bh - 1)
                val sx = xStart.coerceIn(0, bw - 1)
                val ex = xEnd.coerceIn(sx, bw - 1)
                val step = max(1, (ex - sx) / 8)
                var ok = 0; var total = 0
                var x = sx
                while (x <= ex) {
                    val p = probePx(x, y)
                    total++
                    if (colorDistPx(p, bd) <= 38 || colorDistPx(p, inkCol) <= 65) ok++
                    x += step
                }
                return total > 0 && ok * 2 >= total
            }

            // When a protected Arabic node sits nearby, ONLY expand through 100% pure backdrop (NEVER shaving adjacent Arabic!).
            // When the side is open (e.g. photo wallpaper or isolated label), allow full padH so outer strokes/shadows never stick out.
            fun colMatchesBackdrop(xPos: Int, yStart: Int, yEnd: Int): Boolean {
                val x = xPos.coerceIn(0, bw - 1)
                val sy = yStart.coerceIn(0, bh - 1)
                val ey = yEnd.coerceIn(sy, bh - 1)
                var y = sy
                while (y <= ey) {
                    val p = probePx(x, y)
                    if (colorDistPx(p, bd) > 30) return false
                    y += 1
                }
                return true
            }

            var actualPadL = if (!hasNearLeftBarrier) padH else 0
            if (hasNearLeftBarrier) {
                for (p in 1..padH) {
                    if (colMatchesBackdrop(b.bounds.left - p, b.bounds.top, b.bounds.bottom)) actualPadL = p else break
                }
            }
            var actualPadR = if (!hasNearRightBarrier) padH else 0
            if (hasNearRightBarrier) {
                for (p in 1..padH) {
                    if (colMatchesBackdrop(b.bounds.right + p, b.bounds.top, b.bounds.bottom)) actualPadR = p else break
                }
            }
            var actualPadT = 0
            for (p in 1..padV) {
                if (edgeMatchesBackdrop(b.bounds.left, b.bounds.right, b.bounds.top - p)) actualPadT = p else break
            }
            if (actualPadT < 3) actualPadT = min(3, padV)
            var actualPadB = 0
            for (p in 1..padV) {
                if (edgeMatchesBackdrop(b.bounds.left, b.bounds.right, b.bounds.bottom + p)) actualPadB = p else break
            }
            if (actualPadB < 3) actualPadB = min(3, padV)

            var x0 = (b.bounds.left - actualPadL).coerceIn(0, bw - 1)
            var x1 = (b.bounds.right + actualPadR).coerceIn(x0 + 1, bw)
            var y0 = (b.bounds.top - actualPadT).coerceIn(0, bh - 1)
            var y1 = (b.bounds.bottom + actualPadB).coerceIn(y0 + 1, bh)

            fun clampAgainstBarrierRect(nr: Rect) {
                val vOverlap = min(y1, nr.bottom) - max(y0, nr.top) > 0
                val hOverlap = min(x1, nr.right) - max(x0, nr.left) > 0
                if (vOverlap && nr.right <= b.bounds.left + 2) {
                    x0 = max(x0, (nr.right + 4).coerceAtMost(b.bounds.left))
                }
                if (vOverlap && nr.left >= b.bounds.right - 2) {
                    x1 = min(x1, (nr.left - 4).coerceAtLeast(b.bounds.right))
                }
                if (hOverlap && nr.bottom <= b.bounds.top + 2) {
                    y0 = max(y0, (nr.bottom + 3).coerceAtMost(b.bounds.top))
                }
                if (hOverlap && nr.top >= b.bounds.bottom - 2) {
                    y1 = min(y1, (nr.top - 3).coerceAtLeast(b.bounds.bottom))
                }
            }
            for (nb in untranslatedBlocks) clampAgainstBarrierRect(nb.bounds)
            for (ar in protectedArabicRects) clampAgainstBarrierRect(ar)

            val rw = x1 - x0
            val rh = y1 - y0
            if (rw < 2 || rh < 2 || rw.toLong() * rh > 3_000_000L) return

            val mr = b.markerBounds
            val protectL = if (mr != null) (mr.left - 2) else Int.MAX_VALUE
            val protectT = if (mr != null) (mr.top - 2) else Int.MAX_VALUE
            val protectR = if (mr != null) (mr.right + 2) else Int.MIN_VALUE
            val protectB = if (mr != null) (mr.bottom + 2) else Int.MIN_VALUE

            // Precompute bitmap-local protected Arabic rects overlapping [x0..x1, y0..y1] so Path A/B NEVER erases Arabic ink,
            // while ignoring any accidental container rect covering >= 50% of b.bounds (so English is ALWAYS cleanly erased!).
            val boxArea = (rw * rh).coerceAtLeast(1)
            val localProtectRects = ArrayList<Rect>(2)
            for (ar in protectedArabicRects) {
                if (ar.right > x0 && ar.left < x1 && ar.bottom > y0 && ar.top < y1) {
                    val pl = (ar.left - 2 - x0).coerceIn(0, rw - 1)
                    val pt = (ar.top - 2 - y0).coerceIn(0, rh - 1)
                    val pr = (ar.right + 2 - x0).coerceIn(0, rw - 1)
                    val pb = (ar.bottom + 2 - y0).coerceIn(0, rh - 1)
                    val interArea = (pr - pl + 1) * (pb - pt + 1)
                    if (interArea * 100 < boxArea * 50) {
                        localProtectRects.add(Rect(pl, pt, pr, pb))
                    }
                }
            }

            fun isInsideProtectedMarker(r: Int, c: Int): Boolean {
                if (mr != null) {
                    val gx = x0 + c
                    val gy = y0 + r
                    if (gx in protectL..protectR && gy in protectT..protectB) return true
                }
                for (i in 0 until localProtectRects.size) {
                    val pr = localProtectRects[i]
                    if (c in pr.left..pr.right && r in pr.top..pr.bottom) return true
                }
                return false
            }

            val px = IntArray(rw * rh)
            out.getPixels(px, 0, rw, x0, y0, rw, rh)

            // Sample all 4 outer border edges right outside [x0..x1, y0..y1]
            val lx = (x0 - 1).coerceAtLeast(0)
            val rx = x1.coerceAtMost(bw - 1)
            val ty = (y0 - 1).coerceAtLeast(0)
            val by = y1.coerceAtMost(bh - 1)
            val rawL = IntArray(rh); out.getPixels(rawL, 0, 1, lx, y0, 1, rh)
            val rawR = IntArray(rh); out.getPixels(rawR, 0, 1, rx, y0, 1, rh)
            val rawT = IntArray(rw); out.getPixels(rawT, 0, rw, x0, ty, rw, 1)
            val rawB = IntArray(rw); out.getPixels(rawB, 0, rw, x0, by, rw, 1)

            val bgL = cleanAndSmoothEdge(rawL, inkCol, bd)
            val bgR = cleanAndSmoothEdge(rawR, inkCol, bd)
            val bgT = cleanAndSmoothEdge(rawT, inkCol, bd)
            val bgB = cleanAndSmoothEdge(rawB, inkCol, bd)

            // Check whether outer perimeter is a uniform/solid UI surface vs gradient/photo
            val perimSamples = IntArray(64)
            var pCount = 0
            fun sampleEdge(arr: IntArray) {
                val step = max(1, arr.size / 16)
                var i = 0
                while (i < arr.size && pCount < perimSamples.size) {
                    perimSamples[pCount++] = arr[i]
                    i += step
                }
            }
            sampleEdge(bgT); sampleEdge(bgB); sampleEdge(bgL); sampleEdge(bgR)

            var bestBucket = 0
            var bestBucketCount = 0
            for (i in 0 until pCount) {
                val p = perimSamples[i]
                val key = ((Color.red(p) shr 4) shl 8) or ((Color.green(p) shr 4) shl 4) or (Color.blue(p) shr 4)
                var cnt = 0
                for (j in 0 until pCount) {
                    val q = perimSamples[j]
                    val qk = ((Color.red(q) shr 4) shl 8) or ((Color.green(q) shr 4) shl 4) or (Color.blue(q) shr 4)
                    if (qk == key) cnt++
                }
                if (cnt > bestBucketCount) {
                    bestBucketCount = cnt
                    bestBucket = key
                }
            }
            var rSum = 0; var gSum = 0; var bSum = 0; var mCount = 0
            for (i in 0 until pCount) {
                val p = perimSamples[i]
                val key = ((Color.red(p) shr 4) shl 8) or ((Color.green(p) shr 4) shl 4) or (Color.blue(p) shr 4)
                if (key == bestBucket) {
                    rSum += Color.red(p); gSum += Color.green(p); bSum += Color.blue(p); mCount++
                }
            }
            val rawSolidBg = if (mCount > 0) Color.rgb(rSum / mCount, gSum / mCount, bSum / mCount) else bd
            // If outer perimeter crossed a tight pill/button edge and disagrees strongly with tight backdropColor,
            // stay cleanly inside the surface color (bd) rather than letting gradient interpolation bleed page bg in!
            val crossedTightBorder = colorDistPx(rawSolidBg, bd) > 48
            val solidBg = if (crossedTightBorder) bd else rawSolidBg
            var closeToSolid = 0
            for (i in 0 until pCount) {
                if (colorDistPx(perimSamples[i], solidBg) <= 28) closeToSolid++
            }
            val isUniformSolidBackdrop = crossedTightBorder || (pCount > 0 && (closeToSolid * 100 / pCount) >= 74)

            if (isUniformSolidBackdrop) {
                // ── Path A: Spotless solid-backdrop fill (0 leftover letters, 0 gray stripes, 0 un-erased colored words!) ──
                for (r in 0 until rh) {
                    val base = r * rw
                    val isVertRim = (r == 0 || r == rh - 1)
                    for (c in 0 until rw) {
                        if (isInsideProtectedMarker(r, c)) continue
                        val idx = base + c
                        val isRim = isVertRim || c == 0 || c == rw - 1
                        px[idx] = if (isRim) blendColors50(px[idx], solidBg) else solidBg
                    }
                }
                out.setPixels(px, 0, rw, x0, y0, rw, rh)
                return
            }

            // ── Path B: Gradient / Photo backdrop — 4-edge smooth bilinear background + hue-agnostic text mask ──
            val invRw = 1f / (rw - 1).coerceAtLeast(1)
            val invRh = 1f / (rh - 1).coerceAtLeast(1)
            fun localBgAt(r: Int, c: Int): Int {
                val fx = c * invRw
                val fy = r * invRh
                val lC = bgL[r]; val rC = bgR[r]
                val tC = bgT[c]; val bC = bgB[c]
                val hr = Color.red(lC) + (Color.red(rC) - Color.red(lC)) * fx
                val hg = Color.green(lC) + (Color.green(rC) - Color.green(lC)) * fx
                val hb = Color.blue(lC) + (Color.blue(rC) - Color.blue(lC)) * fx
                val vr = Color.red(tC) + (Color.red(bC) - Color.red(tC)) * fy
                val vg = Color.green(tC) + (Color.green(bC) - Color.green(tC)) * fy
                val vb = Color.blue(tC) + (Color.blue(bC) - Color.blue(tC)) * fy
                // Weight vertical vs horizontal interpolation inversely by distance to closest edge
                val distH = min(c, rw - 1 - c).toFloat() + 1f
                val distV = min(r, rh - 1 - r).toFloat() + 1f
                val wH = 1f / distH
                val wV = 1f / distV
                val invSum = 1f / (wH + wV)
                return Color.rgb(
                    ((hr * wH + vr * wV) * invSum).toInt().coerceIn(0, 255),
                    ((hg * wH + vg * wV) * invSum).toInt().coerceIn(0, 255),
                    ((hb * wH + vb * wV) * invSum).toInt().coerceIn(0, 255)
                )
            }

            val inkMask = BooleanArray(rw * rh)
            for (r in 0 until rh) {
                val base = r * rw
                for (c in 0 until rw) {
                    if (isInsideProtectedMarker(r, c)) continue
                    val bg = localBgAt(r, c)
                    if (colorDistPx(px[base + c], bg) > 15) {
                        inkMask[base + c] = true
                    }
                }
            }

            // 1-D Separable Dilation (±2..3px H/V) eliminates 100% of AA / subpixel & launcher drop-shadow halos
            val dilRadius = if (rh >= 18) 3 else 2
            val dilH = BooleanArray(rw * rh)
            for (r in 0 until rh) {
                val base = r * rw
                for (c in 0 until rw) {
                    if (inkMask[base + c]) {
                        val cMin = (c - dilRadius).coerceAtLeast(0)
                        val cMax = (c + dilRadius).coerceAtMost(rw - 1)
                        for (nc in cMin..cMax) dilH[base + nc] = true
                    }
                }
            }
            val dil = BooleanArray(rw * rh)
            for (c in 0 until rw) {
                for (r in 0 until rh) {
                    if (dilH[r * rw + c]) {
                        val rMin = (r - dilRadius).coerceAtLeast(0)
                        val rMax = (r + dilRadius).coerceAtMost(rh - 1)
                        for (nr in rMin..rMax) dil[nr * rw + c] = true
                    }
                }
            }

            for (r in 0 until rh) {
                val base = r * rw
                val isVertRim = (r == 0 || r == rh - 1)
                for (c in 0 until rw) {
                    val i = base + c
                    if (!dil[i] || isInsideProtectedMarker(r, c)) continue
                    val bg = localBgAt(r, c)
                    val isRim = isVertRim || c == 0 || c == rw - 1
                    px[i] = if (isRim) blendColors50(px[i], bg) else bg
                }
            }
            out.setPixels(px, 0, rw, x0, y0, rw, rh)
        }

        private fun colorDistPx(a: Int, b: Int): Int =
            abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b))

        /**
         * Precomputes left/right uniform-backdrop horizontal limits (1px horizontal precision) for all
         * translated blocks OFF the Main Thread so layout on the UI thread never calls
         * capturedBitmap.getPixels() (zero UI jank!) and never grows over Arabic text, avatars, icons, or card edges.
         */
        fun precomputeCleanXLimits(blocks: List<OcrTextBlock>): Map<Int, CleanXLimits> {
            if (capturedBitmap.isRecycled) return emptyMap()
            val bw = capturedBitmap.width
            val bh = capturedBitmap.height
            if (bw <= 8 || bh <= 8) return emptyMap()
            val out = HashMap<Int, CleanXLimits>(blocks.size)
            val edgeMarginPx = (dpF(2f)).toInt().coerceIn(1, bw / 4)
            val leftBound = edgeMarginPx.coerceIn(0, bw - 1)
            val rightBound = (bw - 1 - edgeMarginPx).coerceIn(leftBound, bw - 1)

            fun scanDirection(startBmpX: Int, boundBmpX: Int, toLeft: Boolean, y0: Int, y1: Int, backdrop: Int): Pair<Int, Boolean> {
                var x = startBmpX.coerceIn(0, bw - 1)
                val bound = boundBmpX.coerceIn(0, bw - 1)
                val minX = min(x, bound).coerceIn(0, bw - 1)
                val maxX = max(x, bound).coerceIn(minX, bw - 1)
                val stripW = maxX - minX + 1
                val stripH = y1 - y0 + 1
                if (stripW <= 2 || stripH <= 0) return x to false
                // 1px-2px max vertical step so thin 2px horizontal Arabic strokes or diacritic dots are NEVER skipped!
                val yStep = if (y1 - y0 <= 72) 1 else 2
                val strip = IntArray(stripW * stripH)
                capturedBitmap.getPixels(strip, 0, stripW, minX, y0, stripW, stripH)
                val step = if (toLeft) -1 else 1
                while (true) {
                    val nx = x + step
                    if (nx < minX || nx > maxX) break
                    val colIdx = nx - minX
                    var clean = true
                    var r = 0
                    while (r < stripH) {
                        if (colorDistPx(strip[r * stripW + colIdx], backdrop) > 22) {
                            clean = false
                            break
                        }
                        r += yStep
                    }
                    if (clean && colorDistPx(strip[(stripH - 1) * stripW + colIdx], backdrop) > 22) clean = false
                    if (!clean) break
                    x = nx
                }
                val hitObstacle = if (toLeft) x > bound + 2 else x < bound - 2
                return x to hitObstacle
            }

            for (b in blocks) {
                if (b.translatedText.isNullOrBlank()) continue
                if (capturedBitmap.isRecycled) break
                try {
                    val safeLeftBmp = if (b.markerBounds != null) {
                        max(b.bounds.left, b.markerBounds.right + 4)
                    } else {
                        b.bounds.left
                    }
                    val y0 = (b.bounds.top - 2).coerceIn(0, bh - 1)
                    val y1 = (b.bounds.bottom + 2).coerceIn(y0, bh - 1)
                    val (lx, lHit) = scanDirection(safeLeftBmp, leftBound, true, y0, y1, b.backdropColor)
                    val (rx, rHit) = scanDirection(b.bounds.right, rightBound, false, y0, y1, b.backdropColor)
                    out[b.id] = CleanXLimits(lx, lHit, rx, rHit)
                } catch (_: Throwable) {}
            }
            return out
        }

        /** O(1) Main-Thread lookup converting precomputed off-thread bitmap clean X limits into view coordinates. */
        private fun resolvedCleanLimitX(block: OcrTextBlock, startV: Float, toLeft: Boolean, sx: Float): Float {
            val limits = precomputedCleanXLimits[block.id]
            if (limits != null) {
                val outV = (if (toLeft) limits.leftX else limits.rightX) * sx
                val hitObstacle = if (toLeft) limits.leftHitObstacle else limits.rightHitObstacle
                val buffer = if (hitObstacle) dpF(6f) else dpF(2f)
                return if (toLeft) min(startV, outV + buffer) else max(startV, outV - buffer)
            }
            val fallbackV = (if (toLeft) block.safeColumnBounds.left else block.safeColumnBounds.right) * sx
            return if (toLeft) min(startV, fallbackV) else max(startV, fallbackV)
        }

        /** Nearest neighbouring text block (or protected Arabic node) on the SAME visual row. */
        private fun rowNeighborLimit(
            blocks: List<OcrTextBlock>,
            placed: List<RenderedBlock>,
            selfIdx: Int,
            topV: Float,
            bottomV: Float,
            fromV: Float,
            toLeft: Boolean,
            sx: Float,
            sy: Float
        ): Float {
            var limit = if (toLeft) dpF(2f) else width - dpF(2f)
            val h = (bottomV - topV).coerceAtLeast(1f)
            val minGap = dpF(4.5f)
            for (j in blocks.indices) {
                if (j == selfIdx) continue
                val nb = blocks[j]
                val nt = nb.bounds.top * sy
                val nbm = nb.bounds.bottom * sy
                val overlap = min(bottomV, nbm) - max(topV, nt)
                if (overlap < 0.35f * min(h, (nbm - nt).coerceAtLeast(1f))) continue
                val nl = nb.bounds.left * sx
                val nr = nb.bounds.right * sx
                // Split the shared gap 50/50 so two adjacent items on the same row NEVER grow into each other!
                if (toLeft && nr <= fromV + dpF(2f)) {
                    val gap = (fromV - nr).coerceAtLeast(0f)
                    val midpoint = nr + max(gap * 0.5f, min(gap, minGap))
                    limit = max(limit, midpoint)
                }
                if (!toLeft && nl >= fromV - dpF(2f)) {
                    val gap = (nl - fromV).coerceAtLeast(0f)
                    val midpoint = nl - max(gap * 0.5f, min(gap, minGap))
                    limit = min(limit, midpoint)
                }
            }
            // Hard-stop BEFORE any protected Arabic text node sitting on this same row (with generous 6.5dp breathing room!)
            val arabicSafeGap = dpF(6.5f)
            for (ar in protectedArabicRects) {
                val nt = ar.top * sy
                val nbm = ar.bottom * sy
                val overlap = min(bottomV, nbm) - max(topV, nt)
                if (overlap < 0.22f * min(h, (nbm - nt).coerceAtLeast(1f))) continue
                val nl = ar.left * sx
                val nr = ar.right * sx
                if (toLeft && nr <= fromV + dpF(3f)) {
                    limit = max(limit, nr + arabicSafeGap)
                }
                if (!toLeft && nl >= fromV - dpF(3f)) {
                    limit = min(limit, nl - arabicSafeGap)
                }
            }
            // Also respect exact already-placed expanded rects so horizontal overlap is mathematically impossible!
            for (rb in placed) {
                val r = rb.eraseRect
                val overlap = min(bottomV, r.bottom) - max(topV, r.top)
                if (overlap < 0.30f * min(h, r.height().coerceAtLeast(1f))) continue
                if (toLeft && r.right <= fromV + dpF(2f)) {
                    limit = max(limit, r.right + minGap)
                }
                if (!toLeft && r.left >= fromV - dpF(2f)) {
                    limit = min(limit, r.left - minGap)
                }
            }
            return limit
        }

        /** Keeps the translated text exactly where the original sat: left-aligned stays left, centered stays centered, right stays right. */
        private fun decideAlign(b: OcrTextBlock, allBlocks: List<OcrTextBlock>, origLeftV: Float, origRightV: Float): LensHAlign {
            // Bulleted / numbered list items are NEVER centered titles!
            if (b.markerBounds != null || b.leadingPrefix.isNotBlank()) {
                return LensHAlign.LEFT
            }
            val screenW = width.toFloat()
            val cx = (origLeftV + origRightV) / 2f
            val w = origRightV - origLeftV
            val sx = scaleXToView()
            val sy = scaleYToView()

            // 1. Multi-line body paragraphs / chat bubbles (NEVER center-align a 3+ line paragraph!)
            if (b.lineCount >= 3) {
                return LensHAlign.LEFT
            }
            if (w > screenW * 0.35f) {
                if (b.lineCount <= 1 && abs(cx - screenW / 2f) < screenW * 0.04f && w < screenW * 0.60f) {
                    return LensHAlign.CENTER
                }
                return LensHAlign.LEFT
            }

            // 2. Left-margin documents, headings, and vertical lists (NEVER accidentally center a short list item!)
            if (origLeftV < screenW * 0.16f) {
                return LensHAlign.LEFT
            }
            val isPartOfVerticalLeftList = allBlocks.any { other ->
                other.id != b.id &&
                    abs((other.bounds.left * sx) - origLeftV) < dpF(24f) &&
                    abs((other.bounds.top * sy) - (b.bounds.top * sy)) > dpF(20f)
            }
            if (isPartOfVerticalLeftList) {
                return LensHAlign.LEFT
            }

            // 3. Right-aligned badges/timestamps: near right margin
            if ((screenW - origRightV) < screenW * 0.12f && origLeftV > screenW * 0.45f) {
                return LensHAlign.RIGHT
            }

            // 4. Center-aligned titles/headings:
            if (abs(cx - screenW / 2f) < screenW * 0.08f) {
                return LensHAlign.CENTER
            }

            // 5. Multi-column grid / Home Screen icon labels: only center if there is a same-row sibling column!
            val bTopV = b.bounds.top * sy
            val bBotV = b.bounds.bottom * sy
            val hasSameRowGridSibling = w <= screenW * 0.28f && allBlocks.any { other ->
                other.id != b.id &&
                    abs((other.bounds.top * sy) - bTopV) < dpF(16f) &&
                    abs((other.bounds.bottom * sy) - bBotV) < dpF(16f) &&
                    ((other.bounds.right - other.bounds.left) * sx) <= screenW * 0.32f
            }
            if (hasSameRowGridSibling) {
                return LensHAlign.CENTER
            }

            return LensHAlign.LEFT
        }

        private val tmpGlyphRect = Rect()
        private val latinRefPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)

        /**
         * Self-calibrates the exact original English `textSize` on this specific device's font & DPI (e.g. 720x1576 @ 280dpi):
         * Measures `firstLineSampleText` with the active system font at 100px and scales directly against
         * `firstLineInkHeightPx` measured on the screenshot bitmap — zero magic-ratio distortion!
         */
        private fun computeDeviceExactFontSize(b: OcrTextBlock, sy: Float): Float {
            val avgLineV = (b.avgLineHeightPx * sy).coerceAtLeast(dpF(9f))
            val minClamp = (avgLineV * 0.68f).coerceAtLeast(dpF(8.5f))
            val maxClamp = (avgLineV * 0.94f).coerceAtLeast(minClamp)
            val inkV = b.firstLineInkHeightPx * sy
            val sample = b.firstLineSampleText
            if (inkV > dpF(5f) && sample.length >= 2) {
                latinRefPaint.typeface = if (b.isBold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                latinRefPaint.textSize = 100f
                latinRefPaint.getTextBounds(sample, 0, sample.length.coerceAtMost(48), tmpGlyphRect)
                val refH = tmpGlyphRect.height()
                if (refH >= 32) {
                    val exact = (100f * inkV) / refH.toFloat()
                    return exact.coerceIn(minClamp, maxClamp)
                }
            }
            val fallback = (if (b.estimatedTextSizePx > 0f) b.estimatedTextSizePx * sy else avgLineV * 0.84f)
            return fallback.coerceIn(minClamp, maxClamp)
        }

        private fun rebuildRenderedBlocks(blocks: List<OcrTextBlock>) {
            if (width <= 0 || height <= 0) {
                renderedBlocks = emptyList()
                return
            }
            val sx = scaleXToView()
            val sy = scaleYToView()
            val erasePadH = dpF(3f)
            val erasePadV = dpF(2f)
            val textInsetH = dpF(3.5f)
            val list = ArrayList<RenderedBlock>(blocks.size)

            for (idx in blocks.indices) {
                val b = blocks[idx]
                val translated = b.translatedText?.takeIf { it.isNotBlank() } ?: continue

                // Never overlap the original visual bullet dot / icon on the left!
                val safeLeftBmp = if (b.markerBounds != null) {
                    max(b.bounds.left, b.markerBounds.right + 4)
                } else {
                    b.bounds.left
                }
                val origLeftV = safeLeftBmp * sx
                val origRightV = max(b.bounds.right * sx, origLeftV + dpF(12f))
                val origTopV = b.bounds.top * sy
                val origBotV = b.bounds.bottom * sy
                val origW = origRightV - origLeftV

                val maxTop = (height - dpF(16f)).coerceAtLeast(dpF(2f))
                var top = (origTopV - erasePadV).coerceIn(dpF(2f), maxTop)
                val minBottom = (top + dpF(13f)).coerceAtMost((height - dpF(2f)).coerceAtLeast(top))
                val maxBottom = (height - dpF(2f)).coerceAtLeast(minBottom)
                var bottom = (origBotV + erasePadV).coerceIn(minBottom, maxBottom)

                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    typeface = if (b.isBold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    color = b.inkColor
                }
                val styledText = buildStyledDisplayText(translated, b)
                val targetPitchV = if (b.linePitchPx > 0f) b.linePitchPx * sy else 0f
                var exactSize = computeDeviceExactFontSize(b, sy).coerceIn(dpF(8.5f), dpF(52f))
                if (b.lineCount >= 2 && targetPitchV > 0f) {
                    exactSize = min(exactSize, (targetPitchV * 0.80f).coerceAtLeast(dpF(8.5f)))
                }
                val minSingleLineSize = (exactSize * 0.56f).coerceAtLeast(dpF(8.0f))
                val minMultiLineSize = (exactSize * 0.74f).coerceAtLeast(dpF(8.5f))
                paint.textSize = exactSize

                val hAlign = decideAlign(b, blocks, origLeftV, origRightV)
                val forceLtr = b.leadingPrefix.isNotBlank() && hAlign == LensHAlign.LEFT
                val desiredW = if (b.lineCount <= 2) Layout.getDesiredWidth(styledText, paint) + dpF(2f) else 0f

                // Strict row barriers so eraseBox NEVER crosses adjacent Arabic words or neighbouring blocks by even 1px!
                val nbLeftHard = min(origLeftV, rowNeighborLimit(blocks, list, idx, origTopV, origBotV, origLeftV, true, sx, sy))
                val nbRightHard = max(origRightV, rowNeighborLimit(blocks, list, idx, origTopV, origBotV, origRightV, false, sx, sy))

                val rawCleanLeft = resolvedCleanLimitX(b, origLeftV, true, sx)
                val rawCleanRight = resolvedCleanLimitX(b, origRightV, false, sx)
                // Detect busy photo/gradient backdrop where uniform-color scan stopped immediately at both edges
                val isPhotoLikeBackdrop = b.lineCount <= 1 &&
                    rawCleanLeft >= origLeftV - dpF(3f) &&
                    rawCleanRight <= origRightV + dpF(3f)
                if (isPhotoLikeBackdrop) {
                    val inkLum = 0.299 * Color.red(b.inkColor) + 0.587 * Color.green(b.inkColor) + 0.114 * Color.blue(b.inkColor)
                    if (inkLum >= 165.0) {
                        paint.setShadowLayer(dpF(2.5f), 0f, dpF(1f), 0xCC000000.toInt())
                    }
                }

                var boxLeft: Float
                var boxRight: Float
                when (hAlign) {
                    LensHAlign.CENTER -> {
                        val cx = (origLeftV + origRightV) / 2f
                        val photoSlack = if (isPhotoLikeBackdrop) dpF(24f) else 0f
                        val leftLim = max(
                            if (photoSlack > 0f) min(rawCleanLeft, origLeftV - photoSlack) else rawCleanLeft,
                            nbLeftHard
                        )
                        val rightLim = min(
                            if (photoSlack > 0f) max(rawCleanRight, origRightV + photoSlack) else rawCleanRight,
                            nbRightHard
                        )
                        val maxHalf = max(origW / 2f, min(cx - leftLim, rightLim - cx))
                        val wantHalf = max(origW / 2f, (desiredW + textInsetH * 2f) / 2f + erasePadH)
                        val half = min(wantHalf, maxHalf)
                        boxLeft = (cx - half).coerceAtLeast(nbLeftHard)
                        boxRight = (cx + half).coerceAtMost(nbRightHard)
                    }
                    LensHAlign.RIGHT -> {
                        val photoSlack = if (isPhotoLikeBackdrop) dpF(20f) else 0f
                        val leftLim = max(
                            if (photoSlack > 0f) min(rawCleanLeft, origLeftV - photoSlack) else rawCleanLeft,
                            nbLeftHard
                        )
                        val wantW = max(origW, desiredW + textInsetH * 2f + dpF(4f))
                        boxRight = (origRightV + dpF(2f)).coerceAtMost(nbRightHard)
                        boxLeft = max(leftLim, boxRight - wantW)
                    }
                    LensHAlign.LEFT -> {
                        val safeRightV = max(b.bounds.right, b.safeColumnBounds.right) * sx
                        val photoSlack = if (isPhotoLikeBackdrop) dpF(20f) else 0f
                        val pixelRightV = if (photoSlack > 0f) max(rawCleanRight, origRightV + photoSlack) else rawCleanRight
                        val availRight = max(origRightV, min(max(safeRightV, pixelRightV), nbRightHard))
                        val minAfterMarkerV = b.markerBounds?.let { (it.right * sx) + dpF(4f) } ?: dpF(2f)
                        boxLeft = max(max(minAfterMarkerV, nbLeftHard), origLeftV - dpF(1f))
                        val neededW = max(origW, desiredW + textInsetH * 2f + dpF(4f))
                        boxRight = min(availRight, boxLeft + neededW)
                    }
                }
                boxLeft = boxLeft.coerceIn(dpF(2f), (width - dpF(16f)).coerceAtLeast(dpF(2f)))
                val minBoxW = min(dpF(22f), (nbRightHard - boxLeft).coerceAtLeast(dpF(12f)))
                boxRight = boxRight.coerceIn(boxLeft + minBoxW, (width - dpF(2f)).coerceAtLeast(boxLeft + minBoxW))

                // Hard clamp against any already-placed RenderedBlock above or beside us (ZERO intersection invariant!)
                for (prev in list) {
                    val pr = prev.eraseRect
                    val hOverlap = min(boxRight, pr.right) - max(boxLeft, pr.left) > dpF(2f)
                    val vOverlap = min(bottom, pr.bottom) - max(top, pr.top) > dpF(1.5f)
                    if (hOverlap && vOverlap) {
                        if (prev.source.bounds.centerY() * sy <= (origTopV + origBotV) * 0.5f - dpF(4f)) {
                            top = (pr.bottom + dpF(1.5f)).coerceAtMost(maxTop)
                            if (bottom < top + dpF(11f)) bottom = (top + dpF(11f)).coerceAtMost(height - dpF(2f))
                        } else if (pr.centerX() <= (boxLeft + boxRight) * 0.5f) {
                            boxLeft = (pr.right + dpF(3f)).coerceAtMost(boxRight - dpF(20f))
                        } else {
                            boxRight = (pr.left - dpF(3f)).coerceAtLeast(boxLeft + dpF(20f))
                        }
                    }
                }

                // Compute hard vertical ceiling before ANY lower block OR obstacle (numbers, timestamps, URLs, Arabic!)
                var nextObstacleTopY = height - dpF(3f)
                for (j in blocks.indices) {
                    if (j == idx) continue
                    val nb = blocks[j]
                    val nbLeft = nb.bounds.left * sx
                    val nbRight = nb.bounds.right * sx
                    val overlapsH = min(boxRight, nbRight) - max(boxLeft, nbLeft) > dpF(2f)
                    val nbTop = nb.bounds.top * sy
                    if (overlapsH && nbTop > origTopV + dpF(4f) && nbTop >= origBotV - dpF(6f)) {
                        val keepGap = ((nbTop - origBotV).coerceAtLeast(0f) * 0.45f).coerceIn(dpF(2f), dpF(6f))
                        val ceiling = nbTop - keepGap
                        if (ceiling < nextObstacleTopY) nextObstacleTopY = ceiling
                    }
                }
                for (ar in protectedArabicRects) {
                    val arLeft = ar.left * sx
                    val arRight = ar.right * sx
                    val overlapsH = min(boxRight, arRight) - max(boxLeft, arLeft) > dpF(2f)
                    val arTop = ar.top * sy
                    if (overlapsH && arTop > origTopV + dpF(4f) && arTop >= origBotV - dpF(6f)) {
                        val ceiling = arTop - dpF(3f)
                        if (ceiling < nextObstacleTopY) nextObstacleTopY = ceiling
                    }
                }

                bottom = min(bottom, nextObstacleTopY.coerceAtLeast(top + dpF(11f)))
                val eraseBox = RectF(boxLeft, top, boxRight, max(bottom, top + dpF(11f)))
                val leftPad = if (b.leadingPrefix.isNotBlank()) dpF(5f) else textInsetH
                val origH = eraseBox.height()

                // Align multi-line body paragraphs + headings directly above them along the same clean right column edge
                val isHeadingAboveParagraph = b.lineCount <= 1 && b.markerBounds == null && b.leadingPrefix.isBlank() &&
                    blocks.any { other ->
                        other.id != b.id &&
                            other.lineCount >= 2 &&
                            other.markerBounds == null &&
                            abs((other.bounds.left - b.bounds.left) * sx) < dpF(20f) &&
                            ((other.bounds.top - b.bounds.bottom) * sy) in -dpF(4f)..dpF(34f)
                    }
                val isNaturalRtlParagraph = b.markerBounds == null && b.leadingPrefix.isBlank() && hAlign == LensHAlign.LEFT &&
                    (b.lineCount >= 2 || isHeadingAboveParagraph)
                if (isHeadingAboveParagraph) {
                    val safeRightV = max(b.bounds.right, b.safeColumnBounds.right) * sx
                    val pixelRightV = resolvedCleanLimitX(b, origRightV, false, sx)
                    val nbRight = rowNeighborLimit(blocks, list, idx, origTopV, origBotV, origRightV, false, sx, sy)
                    val colRight = max(eraseBox.right, min(min(safeRightV, pixelRightV), nbRight)).coerceAtMost(width - dpF(2f))
                    if (colRight > eraseBox.right + dpF(6f)) {
                        eraseBox.right = colRight
                    }
                }
                val finalInnerW = (eraseBox.width() - leftPad - textInsetH).toInt().coerceAtLeast(dp(12))

                var layout: StaticLayout
                if (b.lineCount <= 1) {
                    // STRICT SINGLE-LINE LOCK: 1-line UI rows/titles/buttons NEVER wrap into 2 lines and collide below!
                    var singleSize = exactSize
                    if (desiredW > finalInnerW) {
                        singleSize = (exactSize * finalInnerW / desiredW).coerceIn(minSingleLineSize, exactSize)
                    }
                    paint.textSize = singleSize
                    layout = buildRtlLayout(
                        styledText, paint, finalInnerW, hAlign, forceLtr,
                        b.lineSpacingMult, 0f, isNaturalRtlParagraph,
                        maxLines = 1, ellipsize = TextUtils.TruncateAt.END
                    )
                } else {
                    // Multi-line paragraph: allow only bounded expansion into genuine whitespace before nextObstacleTopY
                    val maxExtraGrow = min((nextObstacleTopY - eraseBox.bottom).coerceAtLeast(0f), origH * 0.22f + dpF(6f))
                    val allowedTargetH = origH + maxExtraGrow
                    paint.textSize = exactSize
                    layout = buildRtlLayout(styledText, paint, finalInnerW, hAlign, forceLtr, b.lineSpacingMult, targetPitchV, isNaturalRtlParagraph)
                    if (layout.height > allowedTargetH) {
                        var lo = minMultiLineSize
                        var hi = exactSize
                        var best = minMultiLineSize
                        var bestLay: StaticLayout? = null
                        for (step in 0 until 7) {
                            val mid = (lo + hi) * 0.5f
                            paint.textSize = mid
                            val cand = buildRtlLayout(styledText, paint, finalInnerW, hAlign, forceLtr, b.lineSpacingMult, targetPitchV, isNaturalRtlParagraph)
                            if (cand.height <= allowedTargetH) {
                                best = mid
                                bestLay = cand
                                lo = mid
                            } else {
                                hi = mid
                            }
                        }
                        if (bestLay != null) {
                            paint.textSize = best
                            layout = bestLay
                        } else {
                            paint.textSize = minMultiLineSize
                            val minLay = buildRtlLayout(styledText, paint, finalInnerW, hAlign, forceLtr, b.lineSpacingMult, targetPitchV, isNaturalRtlParagraph)
                            if (minLay.height > allowedTargetH + dpF(1.5f) && minLay.lineCount > 1) {
                                val avgSingleLineH = (minLay.height.toFloat() / minLay.lineCount).coerceAtLeast(dpF(9f))
                                val fitLines = (allowedTargetH / avgSingleLineH).toInt().coerceAtLeast(1)
                                layout = buildRtlLayout(
                                    styledText, paint, finalInnerW, hAlign, forceLtr, b.lineSpacingMult, targetPitchV,
                                    isNaturalRtlParagraph, maxLines = fitLines, ellipsize = TextUtils.TruncateAt.END
                                )
                            } else {
                                layout = minLay
                            }
                        }
                    }
                    if (layout.height + dpF(2f) > eraseBox.height()) {
                        val minEraseBottom = eraseBox.top + dpF(11f)
                        val maxEraseBottom = (height - dpF(2f)).coerceAtLeast(minEraseBottom)
                        eraseBox.bottom = min(eraseBox.top + layout.height + dpF(2f), nextObstacleTopY)
                            .coerceIn(minEraseBottom, maxEraseBottom)
                    }
                }

                val pureOpaqueBg = Color.rgb(
                    Color.red(b.backdropColor),
                    Color.green(b.backdropColor),
                    Color.blue(b.backdropColor)
                )

                // Optical baseline alignment: compensates for Noto Naskh's tall empty top ascent so 1-line Arabic
                // sits dead-center on the original English line instead of sagging downward into the next row!
                val textTopY = if (layout.lineCount == 1) {
                    val plainStr = styledText.toString()
                    paint.getTextBounds(plainStr, 0, plainStr.length.coerceAtMost(80), tmpGlyphRect)
                    val baseInLayout = layout.getLineBaseline(0).toFloat()
                    val inkCenterInLayout = baseInLayout + (tmpGlyphRect.top + tmpGlyphRect.bottom) * 0.5f
                    val minCenterY = eraseBox.top + dpF(3f)
                    val maxCenterY = (eraseBox.bottom - dpF(3f)).coerceAtLeast(minCenterY)
                    val targetCenterY = ((origTopV + origBotV) * 0.5f).coerceIn(minCenterY, maxCenterY)
                    val minTopY = eraseBox.top - paint.textSize * 0.45f
                    val maxTopY = (eraseBox.bottom - dpF(6f)).coerceAtLeast(minTopY)
                    (targetCenterY - inkCenterInLayout).coerceIn(minTopY, maxTopY)
                } else {
                    val offsetY = ((eraseBox.height() - layout.height) * 0.5f).coerceIn(-dpF(2f), dpF(2f))
                    eraseBox.top + offsetY
                }

                list.add(
                    RenderedBlock(
                        source = b,
                        displayText = styledText.toString(),
                        eraseRect = eraseBox,
                        textLeftX = eraseBox.left + leftPad,
                        textTopY = textTopY,
                        layout = layout,
                        inkColor = b.inkColor,
                        pureBgColor = pureOpaqueBg
                    )
                )
            }
            renderedBlocks = list
        }

        /**
         * Preserves inline bold labels on "Label: Value" lines (e.g. "الراتب: 2000 دولار..." where "الراتب:" is bold).
         */
        private fun buildStyledDisplayText(translated: String, block: OcrTextBlock): CharSequence {
            val display = if (block.leadingPrefix.isNotBlank()) {
                val prefix = block.leadingPrefix.trimEnd()
                val body = if (translated.trimStart().startsWith(prefix)) {
                    translated.trimStart().substring(prefix.length).trimStart()
                } else {
                    translated.trimStart()
                }
                if (body.isNotEmpty()) "$prefix \u2067$body\u2069" else prefix
            } else {
                translated
            }
            if (!block.hasLeadingColonLabel || block.isBold) return display
            val colonIdx = display.indexOf(':')
            if (colonIdx !in 2..30) return display
            return SpannableString(display).apply {
                setSpan(
                    StyleSpan(Typeface.BOLD),
                    0,
                    (colonIdx + 1).coerceAtMost(display.length),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        private fun buildRtlLayout(
            text: CharSequence,
            paint: TextPaint,
            widthPx: Int,
            hAlign: LensHAlign = LensHAlign.LEFT,
            forceLtr: Boolean = false,
            lineSpacingMult: Float = 1.20f,
            targetPitchV: Float = 0f,
            naturalRtlParagraph: Boolean = false,
            maxLines: Int = Int.MAX_VALUE,
            ellipsize: TextUtils.TruncateAt? = null
        ): StaticLayout {
            val hasArabic = text.any { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' }
            // Explicitly use RTL BiDi heuristic whenever Arabic script is present (prevents leading numbers/brands/parens
            // like "50% خصم!" or "(مهم)..." from flipping punctuation to the wrong end in FIRSTSTRONG_RTL!).
            val heuristic = when {
                forceLtr -> TextDirectionHeuristics.LTR
                hasArabic -> TextDirectionHeuristics.RTL
                else -> TextDirectionHeuristics.FIRSTSTRONG_RTL
            }
            val rtl = heuristic.isRtl(text, 0, text.length)
            val alignment = when (hAlign) {
                LensHAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
                LensHAlign.LEFT -> if (naturalRtlParagraph && rtl) {
                    Layout.Alignment.ALIGN_NORMAL
                } else {
                    if (rtl) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL
                }
                LensHAlign.RIGHT -> if (rtl) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE
            }
            val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx)
                .setAlignment(alignment)
                .setTextDirection(heuristic)
                .setIncludePad(false)
            if (maxLines < Int.MAX_VALUE) {
                builder.setMaxLines(maxLines)
            }
            if (ellipsize != null) {
                builder.setEllipsize(ellipsize)
                builder.setEllipsizedWidth(widthPx)
            }
            val fm = paint.fontMetrics
            val naturalLineH = (fm.descent - fm.ascent).coerceAtLeast(1f)
            if (targetPitchV > 0f) {
                // Noto Naskh reserves ~1.55x*textSize for Quranic marks while unvocalized Arabic ink is ~1.05x*textSize;
                // allow compact negative spacingAdd down to minPitch = 1.22x*textSize so multi-line Arabic matches original pitch!
                val minSafePitch = max(paint.textSize * 1.22f, naturalLineH * 0.78f)
                val desiredPitch = max(targetPitchV, minSafePitch)
                val spacingAdd = (desiredPitch - naturalLineH).coerceIn(-naturalLineH * 0.22f, naturalLineH * 0.45f)
                builder.setLineSpacing(spacingAdd, 1.0f)
            } else if (hasArabic && naturalLineH > paint.textSize * 1.38f) {
                val compactPitch = max(paint.textSize * 1.26f, naturalLineH * 0.82f)
                builder.setLineSpacing(compactPitch - naturalLineH, 1.0f)
            } else {
                builder.setLineSpacing(0f, lineSpacingMult.coerceIn(1.0f, 1.22f))
            }
            return builder.build()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (width <= 0 || height <= 0 || capturedBitmap.isRecycled) return

            // 1. Page pixels 1:1 — when translated, the "cleaned" copy (original text removed, NO background boxes)
            val pageBmp = cleanedBitmap?.takeIf { showTranslatedBlocks && !it.isRecycled } ?: capturedBitmap
            val hasCleanPage = pageBmp !== capturedBitmap
            bitmapSrcRect.set(0, 0, pageBmp.width, pageBmp.height)
            bitmapDstRect.set(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawBitmap(pageBmp, bitmapSrcRect, bitmapDstRect, null)

            if (!showTranslatedBlocks || renderedBlocks.isEmpty()) return

            val anchor = selAnchor
            val focus = selFocus
            val selStart = if (anchor != null && focus != null && anchor != focus) minOf(anchor, focus) else null
            val selEnd = if (anchor != null && focus != null && anchor != focus) maxOf(anchor, focus) else null
            val softR = dpF(2f)
            val vertClipSlack = dpF(1.5f)

            // 2. Seamless 100% Opaque Native Arabic Replacement (exact system font, exact ink color, zero overlap!)
            for (idx in renderedBlocks.indices) {
                val rb = renderedBlocks[idx]
                if (!hasCleanPage) {
                    eraseBgPaint.color = rb.pureBgColor
                    canvas.drawRoundRect(rb.eraseRect, softR, softR, eraseBgPaint)
                }

                // Draw crisp native text-selection highlight behind selected words/characters
                if (selStart != null && selEnd != null && idx in selStart.blockIndex..selEnd.blockIndex) {
                    val sOff = if (idx == selStart.blockIndex) selStart.offset.coerceIn(0, rb.displayText.length) else 0
                    val eOff = if (idx == selEnd.blockIndex) selEnd.offset.coerceIn(sOff, rb.displayText.length) else rb.displayText.length
                    if (eOff > sOff) {
                        selectionPath.rewind()
                        rb.layout.getSelectionPath(sOff, eOff, selectionPath)
                        canvas.save()
                        canvas.translate(rb.textLeftX, rb.textTopY)
                        canvas.drawPath(selectionPath, selectionPaint)
                        canvas.restore()
                    }
                }

                // Clip strictly inside disjoint rb.eraseRect horizontally (internal textInsetH already gives punctuation room!)
                canvas.save()
                val bulletLeftSlack = if (rb.source.leadingPrefix.isNotBlank()) dpF(1f) else 0f
                canvas.clipRect(
                    (rb.eraseRect.left - bulletLeftSlack).coerceAtLeast(0f),
                    (rb.eraseRect.top - vertClipSlack).coerceAtLeast(0f),
                    rb.eraseRect.right.coerceAtMost(width.toFloat()),
                    (rb.eraseRect.bottom + vertClipSlack).coerceAtMost(height.toFloat())
                )
                canvas.translate(rb.textLeftX, rb.textTopY)
                rb.layout.draw(canvas)
                canvas.restore()
            }

            // 3. Draw draggable start & end selection handles when text is highlighted
            if (selStart != null && selEnd != null && startHandleX >= 0f && endHandleX >= 0f) {
                drawHandle(canvas, startHandleX, startHandleY)
                drawHandle(canvas, endHandleX, endHandleY)
            }
        }

        private fun drawHandle(canvas: Canvas, x: Float, bottomY: Float) {
            val r = dpF(7.5f)
            val cy = bottomY + r + dpF(1.5f)
            canvas.drawLine(x, bottomY - dpF(16f), x, bottomY + dpF(3f), handleStemPaint)
            canvas.drawCircle(x, cy, r, handlePaint)
            val innerDotPaint = eraseBgPaint.apply { color = Color.WHITE }
            canvas.drawCircle(x, cy, dpF(2.6f), innerDotPaint)
        }

        private fun recomputeSelectionOverlayAndBar() {
            val a = selAnchor
            val f = selFocus
            if (a == null || f == null || a == f || renderedBlocks.isEmpty()) {
                startHandleX = -1f
                endHandleX = -1f
                updateSelectionBarPosition(null)
                return
            }
            val start = minOf(a, f)
            val end = maxOf(a, f)

            // Light haptic tick whenever the marked range actually changes (tap, double-tap, drag, handles, select-all)
            val selKey = ((start.blockIndex.toLong() * 31L + start.offset) * 1_000_003L) +
                (end.blockIndex.toLong() * 31L + end.offset)
            if (selKey != lastSelectionKey) {
                lastSelectionKey = selKey
                lightTick()
            }

            val startRb = renderedBlocks[start.blockIndex.coerceIn(0, renderedBlocks.lastIndex)]
            val endRb = renderedBlocks[end.blockIndex.coerceIn(0, renderedBlocks.lastIndex)]

            val sOff = start.offset.coerceIn(0, startRb.displayText.length)
            val eOff = end.offset.coerceIn(0, endRb.displayText.length)

            val sLine = startRb.layout.getLineForOffset(sOff)
            val eLine = endRb.layout.getLineForOffset(eOff)

            startHandleX = startRb.textLeftX + startRb.layout.getPrimaryHorizontal(sOff)
            startHandleY = startRb.textTopY + startRb.layout.getLineBottom(sLine)

            endHandleX = endRb.textLeftX + endRb.layout.getPrimaryHorizontal(eOff)
            endHandleY = endRb.textTopY + endRb.layout.getLineBottom(eLine)

            val topY = startRb.textTopY + startRb.layout.getLineTop(sLine)
            val botY = endHandleY
            val minX = min(startHandleX, endHandleX).coerceAtLeast(startRb.eraseRect.left)
            val maxX = max(startHandleX, endHandleX).coerceAtMost(max(startRb.eraseRect.right, endRb.eraseRect.right))
            selectionUnionBounds.set(minX, topY, max(minX + dpF(40f), maxX), botY)
            updateSelectionBarPosition(selectionUnionBounds)
        }

        private fun hitTestPosition(x: Float, y: Float, allowNearest: Boolean): TextPos? {
            if (renderedBlocks.isEmpty()) return null
            // Direct hit inside any block's rect
            for (i in renderedBlocks.indices) {
                val rb = renderedBlocks[i]
                if (rb.eraseRect.contains(x, y)) {
                    val localY = (y - rb.textTopY).toInt().coerceIn(0, (rb.layout.height - 1).coerceAtLeast(0))
                    val line = rb.layout.getLineForVertical(localY)
                    val localX = (x - rb.textLeftX).coerceIn(0f, rb.layout.width.toFloat())
                    val off = rb.layout.getOffsetForHorizontal(line, localX).coerceIn(0, rb.displayText.length)
                    return TextPos(i, off)
                }
            }
            if (!allowNearest) return null

            // While dragging across lines/gaps between paragraphs, snap smoothly to nearest block & character
            var bestIdx = -1
            var bestDist = Float.MAX_VALUE
            for (i in renderedBlocks.indices) {
                val r = renderedBlocks[i].eraseRect
                val cx = x.coerceIn(r.left, r.right)
                val cy = y.coerceIn(r.top, r.bottom)
                val d = hypot((x - cx).toDouble(), (y - cy).toDouble()).toFloat()
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            if (bestIdx < 0) return null
            val rb = renderedBlocks[bestIdx]
            val localY = (y - rb.textTopY).toInt().coerceIn(0, (rb.layout.height - 1).coerceAtLeast(0))
            val line = rb.layout.getLineForVertical(localY)
            val localX = (x - rb.textLeftX).coerceIn(0f, rb.layout.width.toFloat())
            val off = rb.layout.getOffsetForHorizontal(line, localX).coerceIn(0, rb.displayText.length)
            return TextPos(bestIdx, off)
        }

        private fun wordBoundsAround(text: String, offset: Int): Pair<Int, Int> {
            if (text.isEmpty()) return 0 to 0
            val idx = offset.coerceIn(0, text.length - 1)
            var s = idx
            var e = idx
            fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '-' || c in '\u064B'..'\u065F'
            if (!isWordChar(text[idx])) {
                return idx to (idx + 1).coerceAtMost(text.length)
            }
            while (s > 0 && isWordChar(text[s - 1])) s--
            while (e < text.length && isWordChar(text[e])) e++
            return s to e
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!showTranslatedBlocks) {
                if (event.actionMasked == MotionEvent.ACTION_UP) toggleChromeVisibility()
                return true
            }

            val x = event.x
            val y = event.y
            val handleHitR = dpF(28f)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = x; downY = y
                    dragKind = DRAG_NONE
                    val anchor = selAnchor
                    val focus = selFocus
                    if (anchor != null && focus != null && anchor != focus) {
                        val dStart = hypot((x - startHandleX).toDouble(), (y - (startHandleY + dpF(8f))).toDouble()).toFloat()
                        val dEnd = hypot((x - endHandleX).toDouble(), (y - (endHandleY + dpF(8f))).toDouble()).toFloat()
                        if (dStart <= handleHitR && dStart <= dEnd) {
                            dragKind = DRAG_START_HANDLE
                            dragFixedPos = maxOf(anchor, focus)
                            return true
                        }
                        if (dEnd <= handleHitR) {
                            dragKind = DRAG_END_HANDLE
                            dragFixedPos = minOf(anchor, focus)
                            return true
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val moved = hypot((x - downX).toDouble(), (y - downY).toDouble()).toFloat()
                    if (dragKind == DRAG_NONE && moved > dpF(10f)) {
                        val startPos = hitTestPosition(downX, downY, allowNearest = false)
                        if (startPos != null) {
                            dragKind = DRAG_SWIPE_SELECT
                            selAnchor = startPos
                            selFocus = hitTestPosition(x, y, allowNearest = true) ?: startPos
                            recomputeSelectionOverlayAndBar()
                            invalidate()
                            return true
                        }
                    }
                    when (dragKind) {
                        DRAG_START_HANDLE, DRAG_END_HANDLE -> {
                            val pos = hitTestPosition(x, y - dpF(12f), allowNearest = true)
                            val fixed = dragFixedPos
                            if (pos != null && fixed != null) {
                                selAnchor = fixed
                                selFocus = pos
                                recomputeSelectionOverlayAndBar()
                                invalidate()
                            }
                            return true
                        }
                        DRAG_SWIPE_SELECT -> {
                            val pos = hitTestPosition(x, y, allowNearest = true)
                            if (pos != null) {
                                selFocus = pos
                                recomputeSelectionOverlayAndBar()
                                invalidate()
                            }
                            return true
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragKind != DRAG_NONE) {
                        dragKind = DRAG_NONE
                        dragFixedPos = null
                        recomputeSelectionOverlayAndBar()
                        invalidate()
                        return true
                    }
                    // Clean tap: select word (double-tap selects entire paragraph!) or toggle chrome on empty space
                    val hit = hitTestPosition(x, y, allowNearest = false)
                    if (hit != null) {
                        val now = System.currentTimeMillis()
                        val rb = renderedBlocks[hit.blockIndex]
                        if (hit.blockIndex == lastTapBlockIdx && (now - lastTapTime) < 360L) {
                            // Double-tap -> select full paragraph!
                            selAnchor = TextPos(hit.blockIndex, 0)
                            selFocus = TextPos(hit.blockIndex, rb.displayText.length)
                            lastTapTime = 0L
                        } else {
                            // Single tap -> mark that exact word!
                            val (ws, we) = wordBoundsAround(rb.displayText, hit.offset)
                            selAnchor = TextPos(hit.blockIndex, ws)
                            selFocus = TextPos(hit.blockIndex, we)
                            lastTapTime = now
                            lastTapBlockIdx = hit.blockIndex
                        }
                        recomputeSelectionOverlayAndBar()
                        invalidate()
                    } else {
                        when {
                            hasSelection() -> clearSelection()
                            isEntitiesPopoverOpen -> {
                                isEntitiesPopoverOpen = false
                                updateEntitiesPopoverVisibility()
                            }
                            else -> toggleChromeVisibility()
                        }
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}

private enum class LensHAlign { LEFT, CENTER, RIGHT }

private enum class LensIconKind {
    GRIP,
    CHEVRON_UP,
    CHEVRON_DOWN,
    COPY,
    LAYERS,
    CLOSE
}

/**
 * Razor-sharp vector icon view drawn directly on Canvas (zero blurry ASCII glyphs or font-dependent arrows).
 */
private class LensVectorIconView(
    context: Context,
    private val kind: LensIconKind,
    tintColor: Int
) : View(context) {

    private val density = resources.displayMetrics.density
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tintColor
        style = Paint.Style.STROKE
        strokeWidth = 1.85f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tintColor
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return

        when (kind) {
            LensIconKind.GRIP -> {
                val r = 1.35f * density
                val cx1 = w * 0.34f
                val cx2 = w * 0.68f
                val cy1 = h * 0.32f
                val cy2 = h * 0.50f
                val cy3 = h * 0.68f
                canvas.drawCircle(cx1, cy1, r, dotPaint)
                canvas.drawCircle(cx2, cy1, r, dotPaint)
                canvas.drawCircle(cx1, cy2, r, dotPaint)
                canvas.drawCircle(cx2, cy2, r, dotPaint)
                canvas.drawCircle(cx1, cy3, r, dotPaint)
                canvas.drawCircle(cx2, cy3, r, dotPaint)
            }
            LensIconKind.CHEVRON_UP -> {
                path.rewind()
                path.moveTo(w * 0.20f, h * 0.64f)
                path.lineTo(w * 0.50f, h * 0.32f)
                path.lineTo(w * 0.80f, h * 0.64f)
                canvas.drawPath(path, strokePaint)
            }
            LensIconKind.CHEVRON_DOWN -> {
                path.rewind()
                path.moveTo(w * 0.20f, h * 0.36f)
                path.lineTo(w * 0.50f, h * 0.68f)
                path.lineTo(w * 0.80f, h * 0.36f)
                canvas.drawPath(path, strokePaint)
            }
            LensIconKind.COPY -> {
                val r = 2.2f * density
                rect.set(w * 0.30f, h * 0.28f, w * 0.86f, h * 0.88f)
                canvas.drawRoundRect(rect, r, r, strokePaint)
                path.rewind()
                path.moveTo(w * 0.28f, h * 0.70f)
                path.lineTo(w * 0.16f, h * 0.70f)
                path.lineTo(w * 0.16f, h * 0.14f)
                path.lineTo(w * 0.70f, h * 0.14f)
                path.lineTo(w * 0.70f, h * 0.26f)
                canvas.drawPath(path, strokePaint)
            }
            LensIconKind.LAYERS -> {
                path.rewind()
                path.moveTo(w * 0.50f, h * 0.16f)
                path.lineTo(w * 0.88f, h * 0.38f)
                path.lineTo(w * 0.50f, h * 0.58f)
                path.lineTo(w * 0.12f, h * 0.38f)
                path.close()
                canvas.drawPath(path, strokePaint)
                path.rewind()
                path.moveTo(w * 0.16f, h * 0.62f)
                path.lineTo(w * 0.50f, h * 0.82f)
                path.lineTo(w * 0.84f, h * 0.62f)
                canvas.drawPath(path, strokePaint)
            }
            LensIconKind.CLOSE -> {
                val m = w * 0.22f
                canvas.drawLine(m, m, w - m, h - m, strokePaint)
                canvas.drawLine(w - m, m, m, h - m, strokePaint)
            }
        }
    }
}
