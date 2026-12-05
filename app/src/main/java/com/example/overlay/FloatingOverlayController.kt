package com.example.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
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
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import com.example.R
import com.example.model.OverlayCloseBehavior
import com.example.model.PipelineStatus
import com.example.model.SubtitleAppearance

private const val TAG = "FloatingOverlay"

class FloatingOverlayController(
    private val context: Context,
    private val onHideRequested: () -> Unit,
    private val onStopServiceRequested: () -> Unit,
    private val onOpenSettingsRequested: () -> Unit,
    private val onGeometryChanged: (x: Int, y: Int, widthDp: Int, heightDp: Int) -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    private var rootContainer: FrameLayout? = null
    private var expandedLayout: LinearLayout? = null
    private var collapsedPill: LinearLayout? = null
    private var closeChoiceBar: LinearLayout? = null

    private var statusDotView: View? = null
    private var statusLabelView: TextView? = null
    private var englishTextView: TextView? = null
    private var persianTextView: TextView? = null
    private var cardBackgroundDrawable: GradientDrawable? = null

    private var layoutParams: WindowManager.LayoutParams? = null
    private var currentAppearance = SubtitleAppearance()
    private var isShowing = false
    private var isCollapsed = false

    private val vazirTypeface: Typeface? by lazy {
        runCatching { ResourcesCompat.getFont(context, R.font.vazirmatn) }.getOrNull()
    }
    private val groteskTypeface: Typeface? by lazy {
        runCatching { ResourcesCompat.getFont(context, R.font.space_grotesk) }.getOrNull()
    }

    fun show(appearance: SubtitleAppearance) {
        mainHandler.post {
            currentAppearance = appearance
            if (isShowing) {
                applyAppearanceInternal(appearance)
                return@post
            }
            try {
                buildAndAttachWindow(appearance)
                isShowing = true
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
        privacyBadge: String = "آفلاین"
    ) {
        mainHandler.post {
            if (!isShowing) return@post
            statusLabelView?.text = "FarsiSub ($privacyBadge) • ${status.titleFa}"
            val dotColor = when {
                status.isError -> Color.parseColor("#F43F5E")
                status == PipelineStatus.SHOWING_SUBTITLE -> Color.parseColor("#10B981")
                status == PipelineStatus.TRANSLATING -> Color.parseColor("#F59E0B")
                else -> Color.parseColor("#14B8A6")
            }
            (statusDotView?.background as? GradientDrawable)?.setColor(dotColor)

            if (currentAppearance.showEnglishSource && english.isNotBlank()) {
                englishTextView?.visibility = View.VISIBLE
                englishTextView?.text = english.trim()
            } else {
                englishTextView?.visibility = View.GONE
            }

            val displayPersian = when {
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
        rootContainer?.let { view ->
            runCatching { windowManager.removeViewImmediate(view) }
        }
        rootContainer = null
        expandedLayout = null
        collapsedPill = null
        closeChoiceBar = null
        persianTextView = null
        englishTextView = null
        layoutParams = null
        isShowing = false
        isCollapsed = false
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildAndAttachWindow(appearance: SubtitleAppearance) {
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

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
            setStroke(dpToPx(1), Color.parseColor("#4014B8A6"))
        }
        cardBackgroundDrawable = bgDrawable

        val expanded = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bgDrawable
            setPadding(dpToPx(12), dpToPx(6), dpToPx(12), dpToPx(4))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Top drag & control bar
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
                marginEnd = dpToPx(6)
            }
        }
        statusDotView = dot

        val statusTv = TextView(context).apply {
            text = "FarsiSub • آماده به کار"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = vazirTypeface
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusLabelView = statusTv

        val settingsBtn = createActionChip("تنظیمات") {
            onOpenSettingsRequested()
        }
        val minimizeBtn = createActionChip("مخفی") {
            toggleCollapsed(true)
        }
        val closeBtn = createActionChip("×", isDanger = true) {
            handleCloseClicked()
        }

        topBar.addView(dot)
        topBar.addView(statusTv)
        topBar.addView(settingsBtn)
        topBar.addView(minimizeBtn)
        topBar.addView(closeBtn)

        attachDragTouchListener(topBar)

        // Close confirmation inline bar
        val choiceBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dpToPx(4), 0, dpToPx(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val hideOnlyBtn = createActionChip("فقط پنجره") {
            choiceBar.visibility = View.GONE
            onHideRequested()
        }
        val stopSvcBtn = createActionChip("توقف سرویس", isDanger = true) {
            choiceBar.visibility = View.GONE
            onStopServiceRequested()
        }
        val cancelBtn = createActionChip("لغو") {
            choiceBar.visibility = View.GONE
        }
        choiceBar.addView(hideOnlyBtn)
        choiceBar.addView(stopSvcBtn)
        choiceBar.addView(cancelBtn)
        closeChoiceBar = choiceBar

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

        // Bounded Persian sentence view: displays the latest complete sentence cleanly without overflowing the box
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

        // Bottom resize row explicitly LTR so grip sits at bottom-right and dx > 0 widens naturally
        val bottomRow = LinearLayout(context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val resizeGrip = TextView(context).apply {
            text = "⤢ تغییر اندازه"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = vazirTypeface
            setPadding(dpToPx(6), dpToPx(1), dpToPx(4), dpToPx(1))
        }
        attachResizeTouchListener(resizeGrip)
        bottomRow.addView(resizeGrip)

        expanded.addView(topBar)
        expanded.addView(choiceBar)
        expanded.addView(enTv)
        expanded.addView(faTv)
        expanded.addView(bottomRow)

        // Collapsed pill view
        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(24).toFloat()
            setColor(Color.parseColor("#E60F172A"))
            setStroke(dpToPx(1), Color.parseColor("#8014B8A6"))
        }
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            visibility = View.GONE
            setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val pillText = TextView(context).apply {
            text = "نمایش زیرنویس FarsiSub"
            setTextColor(Color.parseColor("#5EEAD4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = vazirTypeface
        }
        pill.addView(pillText)
        attachDragTouchListener(pill, onTap = { toggleCollapsed(false) })

        expandedLayout = expanded
        collapsedPill = pill

        root.addView(expanded)
        root.addView(pill)
        rootContainer = root

        windowManager.addView(root, params)
    }

    private fun handleCloseClicked() {
        when (currentAppearance.closeBehavior) {
            OverlayCloseBehavior.ASK_ON_OVERLAY -> {
                closeChoiceBar?.let { bar ->
                    bar.visibility = if (bar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
            }
            OverlayCloseBehavior.HIDE_OVERLAY_ONLY -> onHideRequested()
            OverlayCloseBehavior.STOP_SERVICE -> onStopServiceRequested()
        }
    }

    private fun toggleCollapsed(collapse: Boolean) {
        val params = layoutParams ?: return
        val root = rootContainer ?: return
        isCollapsed = collapse
        if (collapse) {
            expandedLayout?.visibility = View.GONE
            collapsedPill?.visibility = View.VISIBLE
            params.width = WindowManager.LayoutParams.WRAP_CONTENT
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
        } else {
            collapsedPill?.visibility = View.GONE
            expandedLayout?.visibility = View.VISIBLE
            params.width = dpToPx(currentAppearance.overlayWidthDp)
            params.height = dpToPx(currentAppearance.overlayHeightDp)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = vazirTypeface
            background = chipBg
            setPadding(dpToPx(7), dpToPx(3), dpToPx(7), dpToPx(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(4)
            }
            setOnClickListener { onClick() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragTouchListener(view: View, onTap: (() -> Unit)? = null) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            val params = layoutParams ?: return@setOnTouchListener false
            val root = rootContainer ?: return@setOnTouchListener false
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
                    if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) {
                        moved = true
                    }
                    params.x = (initialX + dx).coerceAtLeast(0)
                    params.y = (initialY + dy).coerceAtLeast(0)
                    runCatching { windowManager.updateViewLayout(root, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && onTap != null) {
                        onTap()
                    } else if (moved) {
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
                    val newW = (initialW + dx).coerceIn(dpToPx(200), screenWidth - dpToPx(16))
                    val newH = (initialH + dy).coerceIn(dpToPx(96), (screenHeight * 0.40f).toInt())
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
