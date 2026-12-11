package com.example.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import com.example.R
import com.example.model.PipelineStatus
import com.example.model.SubtitleAppearance
import kotlin.math.abs
import kotlin.math.hypot

private const val TAG = "FloatingOverlay"

class FloatingOverlayController(
    private val context: Context,
    private val onStopServiceRequested: () -> Unit,
    private val onOpenSettingsRequested: () -> Unit,
    private val onToggleCaptureRequested: () -> Unit,
    private val onCollapsedChanged: (collapsed: Boolean) -> Unit,
    private val onGeometryChanged: (x: Int, y: Int, widthDp: Int, heightDp: Int) -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    private var rootContainer: FrameLayout? = null
    private var expandedLayout: LinearLayout? = null
    private var collapsedBubble: FrameLayout? = null
    private var bubbleRingBg: GradientDrawable? = null
    private var bubbleDotView: View? = null

    private var dismissTargetContainer: LinearLayout? = null
    private var dismissCircleView: FrameLayout? = null
    private var dismissCircleBg: GradientDrawable? = null
    private var dismissLabelView: TextView? = null
    private var isDismissTargetVisible = false
    private var isOverDismissTarget = false

    private var statusDotView: View? = null
    private var modeBadgeView: TextView? = null
    private var statusFooterView: TextView? = null
    private var captureToggleBtn: TextView? = null
    private var captureToggleBg: GradientDrawable? = null
    private var englishTextView: TextView? = null
    private var persianTextView: TextView? = null
    private var cardBackgroundDrawable: GradientDrawable? = null

    private var layoutParams: WindowManager.LayoutParams? = null
    private var currentAppearance = SubtitleAppearance()
    private var isShowing = false
    private var isCollapsed = false

    private var lastSavedExpandedX = 24
    private var lastSavedExpandedY = 220

    private val vazirTypeface: Typeface? by lazy {
        runCatching { ResourcesCompat.getFont(context, R.font.vazirmatn) }.getOrNull()
    }
    private val groteskTypeface: Typeface? by lazy {
        runCatching { ResourcesCompat.getFont(context, R.font.space_grotesk) }.getOrNull()
    }

    fun show(appearance: SubtitleAppearance) {
        mainHandler.post {
            currentAppearance = appearance
            lastSavedExpandedX = appearance.overlayX
            lastSavedExpandedY = appearance.overlayY
            if (isShowing) {
                if (isCollapsed) {
                    toggleCollapsed(false)
                }
                applyAppearanceInternal(appearance)
                return@post
            }
            try {
                buildAndAttachWindow(appearance)
                isShowing = true
                onCollapsedChanged(false)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to show overlay window", e)
            }
        }
    }

    fun updateAppearance(appearance: SubtitleAppearance) {
        mainHandler.post {
            currentAppearance = appearance
            if (isShowing) {
                applyAppearanceInternal(appearance)
            }
        }
    }

    fun updateContent(
        status: PipelineStatus,
        english: String,
        persian: String,
        warning: String? = null,
        modeBadge: String = "آفلاین",
        isCapturePaused: Boolean = false,
        isInternalAudioMode: Boolean = true
    ) {
        mainHandler.post {
            if (!isShowing) return@post

            modeBadgeView?.text = modeBadge
            statusFooterView?.text = when {
                isCapturePaused -> "ضبط موقتاً متوقف است"
                else -> status.titleFa
            }

            // Update capture toggle button appearance and text
            captureToggleBtn?.let { btn ->
                val activeCapture = isInternalAudioMode && !isCapturePaused
                btn.text = when {
                    isInternalAudioMode && !isCapturePaused -> "ضبط صفحه: روشن"
                    isInternalAudioMode && isCapturePaused -> "ضبط صفحه: خاموش"
                    !isInternalAudioMode && !isCapturePaused -> "میکروفون: روشن"
                    else -> "میکروفون: خاموش"
                }
                btn.setTextColor(
                    when {
                        activeCapture -> Color.parseColor("#6EE7B7")
                        isCapturePaused -> Color.parseColor("#FDA4AF")
                        else -> Color.parseColor("#FDE68A")
                    }
                )
                captureToggleBg?.setColor(
                    when {
                        activeCapture -> Color.parseColor("#3310B981")
                        isCapturePaused -> Color.parseColor("#33F43F5E")
                        else -> Color.parseColor("#33F59E0B")
                    }
                )
            }

            val dotColor = when {
                isCapturePaused -> Color.parseColor("#94A3B8")
                status.isError -> Color.parseColor("#F43F5E")
                status == PipelineStatus.SHOWING_SUBTITLE -> Color.parseColor("#10B981")
                status == PipelineStatus.TRANSLATING -> Color.parseColor("#F59E0B")
                else -> Color.parseColor("#14B8A6")
            }
            (statusDotView?.background as? GradientDrawable)?.setColor(dotColor)
            (bubbleDotView?.background as? GradientDrawable)?.setColor(dotColor)

            if (currentAppearance.showEnglishSource && english.isNotBlank()) {
                englishTextView?.visibility = View.VISIBLE
                englishTextView?.text = english.trim()
            } else {
                englishTextView?.visibility = View.GONE
            }

            val displayPersian = when {
                isCapturePaused -> if (isInternalAudioMode) {
                    "ضبط صفحه موقتاً متوقف شد؛ برای ادامه «ضبط صفحه» را روشن کنید."
                } else {
                    "ضبط میکروفون موقتاً متوقف شد؛ برای ادامه «میکروفون» را روشن کنید."
                }
                persian.isNotBlank() -> persian.trim()
                !warning.isNullOrBlank() -> warning.trim()
                else -> "در انتظار شنیدن گفتار..."
            }
            persianTextView?.apply {
                maxLines = currentAppearance.maxLines.coerceIn(1, 4)
                setTextSize(
                    TypedValue.COMPLEX_UNIT_SP,
                    if (status.isError) currentAppearance.fontSizeSp.coerceAtMost(14f) else currentAppearance.fontSizeSp
                )
                text = displayPersian
            }
        }
    }

    fun hide() {
        mainHandler.post {
            removeWindowInternal()
        }
    }

    fun release() {
        mainHandler.post {
            removeWindowInternal()
        }
    }

    private fun removeWindowInternal() {
        hideDismissTarget()
        dismissTargetContainer?.let { view ->
            runCatching { windowManager.removeViewImmediate(view) }
        }
        dismissTargetContainer = null
        dismissCircleView = null
        dismissCircleBg = null
        dismissLabelView = null

        rootContainer?.let { view ->
            runCatching { windowManager.removeViewImmediate(view) }
        }
        rootContainer = null
        expandedLayout = null
        collapsedBubble = null
        bubbleRingBg = null
        bubbleDotView = null
        statusDotView = null
        modeBadgeView = null
        statusFooterView = null
        captureToggleBtn = null
        captureToggleBg = null
        persianTextView = null
        englishTextView = null
        layoutParams = null
        isShowing = false
        isCollapsed = false
        onCollapsedChanged(false)
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildAndAttachWindow(appearance: SubtitleAppearance) {
        val windowType = overlayWindowType()
        val widthPx = dpToPx(appearance.overlayWidthDp)
        val heightPx = dpToPx(appearance.overlayHeightDp)

        val params = WindowManager.LayoutParams(
            widthPx,
            heightPx,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = appearance.overlayX
            y = appearance.overlayY
        }
        layoutParams = params

        val root = FrameLayout(context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        val bgDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(16).toFloat()
            setColor(applyAlpha(appearance.bgColorArgb, appearance.bgOpacity))
            setStroke(dpToPx(1), Color.parseColor("#5514B8A6"))
        }
        cardBackgroundDrawable = bgDrawable

        val expanded = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bgDrawable
            setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(5))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Top drag & control bar with Corner Engine/Mode Badge + Capture Toggle + Settings + Minimize-to-icon (×)
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#14B8A6"))
        }
        val dot = View(context).apply {
            background = dotBg
            layoutParams = LinearLayout.LayoutParams(dpToPx(8), dpToPx(8)).apply {
                marginEnd = dpToPx(5)
            }
        }
        statusDotView = dot

        // Corner status pill showing active mode & key state
        val badgeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(8).toFloat()
            setColor(Color.parseColor("#2A0F766E"))
            setStroke(1, Color.parseColor("#4D2DD4BF"))
        }
        val badgeTv = TextView(context).apply {
            text = "آفلاین"
            background = badgeBg
            setTextColor(Color.parseColor("#99F6E4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = vazirTypeface
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dpToPx(6), dpToPx(2), dpToPx(6), dpToPx(2))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpToPx(4)
            }
        }
        modeBadgeView = badgeTv

        // Screen Capture On/Off Toggle Chip
        val capBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(8).toFloat()
            setColor(Color.parseColor("#3310B981"))
        }
        captureToggleBg = capBg
        val capBtn = TextView(context).apply {
            text = "ضبط صفحه: روشن"
            setTextColor(Color.parseColor("#6EE7B7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = vazirTypeface
            background = capBg
            maxLines = 1
            setPadding(dpToPx(6), dpToPx(3), dpToPx(6), dpToPx(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(3)
            }
            setOnClickListener { onToggleCaptureRequested() }
        }
        captureToggleBtn = capBtn

        val settingsBtn = createActionChip("تنظیمات") {
            onOpenSettingsRequested()
        }

        // Pressing × minimizes to the draggable corner App-Icon bubble (Messenger-style)!
        val collapseXBtn = createActionChip("×", isDanger = false) {
            toggleCollapsed(true)
        }.apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            setPadding(dpToPx(8), dpToPx(3), dpToPx(8), dpToPx(3))
        }

        topBar.addView(dot)
        topBar.addView(badgeTv)
        topBar.addView(capBtn)
        topBar.addView(settingsBtn)
        topBar.addView(collapseXBtn)

        attachExpandedDragTouchListener(topBar)

        // Compact English source sentence
        val enTv = TextView(context).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.START
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, (appearance.fontSizeSp * 0.68f).coerceIn(10.5f, 15f))
            typeface = groteskTypeface
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(3)
            }
        }
        englishTextView = enTv

        // Persian subtitle body
        val faTv = TextView(context).apply {
            textDirection = View.TEXT_DIRECTION_RTL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(appearance.textColorArgb)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, appearance.fontSizeSp)
            setLineSpacing(0f, 1.15f)
            typeface = vazirTypeface
            maxLines = appearance.maxLines.coerceIn(1, 4)
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(4f, 0f, 1.5f, Color.BLACK)
            text = "در انتظار شنیدن گفتار..."
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dpToPx(2)
            }
        }
        persianTextView = faTv

        // Bottom status + resize row
        val bottomRow = LinearLayout(context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val footerStatus = TextView(context).apply {
            text = "آماده به کار"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = vazirTypeface
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusFooterView = footerStatus

        val resizeGrip = TextView(context).apply {
            text = "⤢ تغییر اندازه"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = vazirTypeface
            setPadding(dpToPx(6), dpToPx(1), dpToPx(2), dpToPx(1))
        }
        attachResizeTouchListener(resizeGrip)
        bottomRow.addView(footerStatus)
        bottomRow.addView(resizeGrip)

        expanded.addView(topBar)
        expanded.addView(enTv)
        expanded.addView(faTv)
        expanded.addView(bottomRow)

        // ==================== FLOATING APP-ICON BUBBLE (COLLAPSED STATE) ====================
        val bubbleSizePx = dpToPx(58)
        val iconSizePx = dpToPx(48)

        val ringBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#E60F172A"))
            setStroke(dpToPx(2), Color.parseColor("#14B8A6"))
        }
        bubbleRingBg = ringBg

        val bubble = FrameLayout(context).apply {
            background = ringBg
            visibility = View.GONE
            elevation = dpToPx(8).toFloat()
            layoutParams = FrameLayout.LayoutParams(bubbleSizePx, bubbleSizePx)
        }

        val iconImg = ImageView(context).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            layoutParams = FrameLayout.LayoutParams(iconSizePx, iconSizePx, Gravity.CENTER)
        }

        val bubbleDotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#10B981"))
            setStroke(dpToPx(2), Color.parseColor("#0F172A"))
        }
        val bDot = View(context).apply {
            background = bubbleDotBg
            layoutParams = FrameLayout.LayoutParams(dpToPx(13), dpToPx(13), Gravity.TOP or Gravity.END).apply {
                topMargin = dpToPx(2)
                marginEnd = dpToPx(2)
            }
        }
        bubbleDotView = bDot

        bubble.addView(iconImg)
        bubble.addView(bDot)
        attachBubbleDragAndDismissListener(bubble)

        expandedLayout = expanded
        collapsedBubble = bubble

        root.addView(expanded)
        root.addView(bubble)
        rootContainer = root

        windowManager.addView(root, params)
    }

    private fun ensureDismissTargetOverlay(): LinearLayout {
        dismissTargetContainer?.let { return it }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        val circleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#CC1E293B"))
            setStroke(dpToPx(2), Color.parseColor("#F43F5E"))
        }
        dismissCircleBg = circleBg

        val circle = FrameLayout(context).apply {
            background = circleBg
            layoutParams = LinearLayout.LayoutParams(dpToPx(64), dpToPx(64)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }

        val xTv = TextView(context).apply {
            text = "×"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        circle.addView(xTv)
        dismissCircleView = circle

        val hintBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(12).toFloat()
            setColor(Color.parseColor("#CC0F172A"))
        }
        val hintTv = TextView(context).apply {
            text = "برای بستن کامل اینجا رها کنید"
            background = hintBg
            setTextColor(Color.parseColor("#FDA4AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = vazirTypeface
            setPadding(dpToPx(10), dpToPx(4), dpToPx(10), dpToPx(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(6)
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        dismissLabelView = hintTv

        container.addView(circle)
        container.addView(hintTv)

        val targetParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dpToPx(54)
        }

        runCatching { windowManager.addView(container, targetParams) }
        dismissTargetContainer = container
        return container
    }

    private fun showDismissTarget() {
        if (isDismissTargetVisible) return
        val target = ensureDismissTargetOverlay()
        isOverDismissTarget = false
        updateDismissTargetVisual(hovered = false)
        target.visibility = View.VISIBLE
        target.alpha = 0f
        target.animate().alpha(1f).setDuration(140L).start()
        isDismissTargetVisible = true
    }

    private fun hideDismissTarget() {
        if (!isDismissTargetVisible) return
        dismissTargetContainer?.visibility = View.GONE
        isDismissTargetVisible = false
        isOverDismissTarget = false
    }

    private fun updateDismissTargetVisual(hovered: Boolean) {
        val circle = dismissCircleView ?: return
        val bg = dismissCircleBg ?: return
        if (hovered) {
            bg.setColor(Color.parseColor("#EEEF4444"))
            bg.setStroke(dpToPx(3), Color.WHITE)
            circle.animate().scaleX(1.22f).scaleY(1.22f).setDuration(100L).start()
            dismissLabelView?.text = "رها کنید تا بسته شود"
        } else {
            bg.setColor(Color.parseColor("#CC1E293B"))
            bg.setStroke(dpToPx(2), Color.parseColor("#F43F5E"))
            circle.animate().scaleX(1.0f).scaleY(1.0f).setDuration(100L).start()
            dismissLabelView?.text = "برای بستن کامل اینجا رها کنید"
        }
    }

    private fun checkBubbleOverDismissTarget(): Boolean {
        val circle = dismissCircleView ?: return false
        val bubble = collapsedBubble ?: return false
        if (!isDismissTargetVisible || circle.visibility != View.VISIBLE) return false

        val circleLoc = IntArray(2)
        val bubbleLoc = IntArray(2)
        circle.getLocationOnScreen(circleLoc)
        bubble.getLocationOnScreen(bubbleLoc)

        val circleCenterX = circleLoc[0] + circle.width / 2f
        val circleCenterY = circleLoc[1] + circle.height / 2f
        val bubbleCenterX = bubbleLoc[0] + bubble.width / 2f
        val bubbleCenterY = bubbleLoc[1] + bubble.height / 2f

        val dist = hypot(
            (bubbleCenterX - circleCenterX).toDouble(),
            (bubbleCenterY - circleCenterY).toDouble()
        )
        return dist <= dpToPx(84).toDouble()
    }

    private fun toggleCollapsed(collapse: Boolean) {
        val params = layoutParams ?: return
        val root = rootContainer ?: return
        val screenWidth = context.resources.displayMetrics.widthPixels
        val screenHeight = context.resources.displayMetrics.heightPixels

        isCollapsed = collapse
        onCollapsedChanged(collapse)

        if (collapse) {
            lastSavedExpandedX = params.x
            lastSavedExpandedY = params.y
            expandedLayout?.visibility = View.GONE
            collapsedBubble?.visibility = View.VISIBLE

            val bubbleSize = dpToPx(58)
            params.width = bubbleSize
            params.height = bubbleSize
            // Snap to nearest horizontal corner
            val centerX = params.x + dpToPx(currentAppearance.overlayWidthDp) / 2
            params.x = if (centerX < screenWidth / 2) dpToPx(10) else (screenWidth - bubbleSize - dpToPx(10)).coerceAtLeast(0)
            params.y = params.y.coerceIn(dpToPx(36), (screenHeight - bubbleSize - dpToPx(48)).coerceAtLeast(dpToPx(36)))
        } else {
            hideDismissTarget()
            collapsedBubble?.visibility = View.GONE
            expandedLayout?.visibility = View.VISIBLE

            val wPx = dpToPx(currentAppearance.overlayWidthDp)
            val hPx = dpToPx(currentAppearance.overlayHeightDp)
            params.width = wPx
            params.height = hPx
            params.x = lastSavedExpandedX.coerceIn(0, (screenWidth - wPx).coerceAtLeast(0))
            params.y = lastSavedExpandedY.coerceIn(dpToPx(24), (screenHeight - hPx - dpToPx(24)).coerceAtLeast(dpToPx(24)))
        }
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun applyAppearanceInternal(appearance: SubtitleAppearance) {
        cardBackgroundDrawable?.setColor(applyAlpha(appearance.bgColorArgb, appearance.bgOpacity))
        persianTextView?.apply {
            setTextColor(appearance.textColorArgb)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, appearance.fontSizeSp)
            maxLines = appearance.maxLines.coerceIn(1, 4)
        }
        englishTextView?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, (appearance.fontSizeSp * 0.68f).coerceIn(10.5f, 15f))
            visibility = if (appearance.showEnglishSource && text.isNotBlank()) View.VISIBLE else View.GONE
        }
        if (!isCollapsed) {
            val params = layoutParams ?: return
            val root = rootContainer ?: return
            params.width = dpToPx(appearance.overlayWidthDp)
            params.height = dpToPx(appearance.overlayHeightDp)
            params.x = appearance.overlayX
            params.y = appearance.overlayY
            runCatching { windowManager.updateViewLayout(root, params) }
        }
    }

    private fun createActionChip(label: String, isDanger: Boolean = false, onClick: () -> Unit): TextView {
        val chipBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(8).toFloat()
            setColor(if (isDanger) Color.parseColor("#33F43F5E") else Color.parseColor("#2694A3B8"))
        }
        return TextView(context).apply {
            text = label
            setTextColor(if (isDanger) Color.parseColor("#FDA4AF") else Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = vazirTypeface
            background = chipBg
            setPadding(dpToPx(7), dpToPx(3), dpToPx(7), dpToPx(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(3)
            }
            setOnClickListener { onClick() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachExpandedDragTouchListener(view: View) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            val params = layoutParams ?: return@setOnTouchListener false
            val root = rootContainer ?: return@setOnTouchListener false
            val screenWidth = context.resources.displayMetrics.widthPixels
            val screenHeight = context.resources.displayMetrics.heightPixels

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) moved = true
                    params.x = (initialX + dx).coerceIn(0, (screenWidth - params.width).coerceAtLeast(0))
                    params.y = (initialY + dy).coerceIn(0, (screenHeight - params.height).coerceAtLeast(0))
                    runCatching { windowManager.updateViewLayout(root, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        lastSavedExpandedX = params.x
                        lastSavedExpandedY = params.y
                        onGeometryChanged(
                            params.x,
                            params.y,
                            currentAppearance.overlayWidthDp,
                            currentAppearance.overlayHeightDp
                        )
                    }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachBubbleDragAndDismissListener(bubbleView: View) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        bubbleView.setOnTouchListener { v, event ->
            val params = layoutParams ?: return@setOnTouchListener false
            val root = rootContainer ?: return@setOnTouchListener false
            val screenWidth = context.resources.displayMetrics.widthPixels
            val screenHeight = context.resources.displayMetrics.heightPixels

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!moved && (abs(dx) > 10 || abs(dy) > 10)) {
                        moved = true
                        showDismissTarget()
                    }
                    params.x = (initialX + dx).coerceIn(0, (screenWidth - params.width).coerceAtLeast(0))
                    params.y = (initialY + dy).coerceIn(0, (screenHeight - params.height).coerceAtLeast(0))
                    runCatching { windowManager.updateViewLayout(root, params) }

                    if (moved) {
                        val nowOver = checkBubbleOverDismissTarget()
                        if (nowOver != isOverDismissTarget) {
                            isOverDismissTarget = nowOver
                            updateDismissTargetVisual(nowOver)
                            if (nowOver) {
                                runCatching { v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val shouldDismiss = moved && isOverDismissTarget
                    hideDismissTarget()
                    if (!moved && event.action == MotionEvent.ACTION_UP) {
                        toggleCollapsed(false)
                    } else if (shouldDismiss) {
                        onStopServiceRequested()
                    } else if (moved) {
                        // Snap cleanly back to closest screen corner
                        val bubbleCenterX = params.x + params.width / 2
                        params.x = if (bubbleCenterX < screenWidth / 2) {
                            dpToPx(10)
                        } else {
                            (screenWidth - params.width - dpToPx(10)).coerceAtLeast(0)
                        }
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachResizeTouchListener(handle: View) {
        var initialW = 0
        var initialH = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        handle.setOnTouchListener { _, event ->
            val params = layoutParams ?: return@setOnTouchListener false
            val root = rootContainer ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialW = params.width
                    initialH = params.height
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val screenWidth = context.resources.displayMetrics.widthPixels
                    val screenHeight = context.resources.displayMetrics.heightPixels
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    val newW = (initialW + dx).coerceIn(dpToPx(220), screenWidth - dpToPx(16))
                    val newH = (initialH + dy).coerceIn(dpToPx(100), (screenHeight * 0.42f).toInt())
                    params.width = newW
                    params.height = newH
                    runCatching { windowManager.updateViewLayout(root, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val widthDp = (params.width / density).toInt()
                    val heightDp = (params.height / density).toInt()
                    onGeometryChanged(params.x, params.y, widthDp, heightDp)
                    true
                }
                else -> false
            }
        }
    }

    private fun applyAlpha(colorArgb: Int, opacity: Float): Int {
        val alpha = (opacity.coerceIn(0f, 1f) * 255).toInt()
        return ColorUtils.setAlphaComponent(colorArgb, alpha)
    }

    private fun dpToPx(dp: Int): Int = (dp * density).toInt().coerceAtLeast(1)
}
