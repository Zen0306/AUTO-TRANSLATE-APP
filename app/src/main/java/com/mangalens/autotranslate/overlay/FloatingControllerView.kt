package com.mangalens.autotranslate.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.mangalens.autotranslate.R
import com.mangalens.autotranslate.model.SourceLanguage
import kotlin.math.abs

/**
 * Compact, edge-snapping floating control pill designed to stay out of the way
 * while reading manga on phones and tablets.
 */
@SuppressLint("ViewConstructor")
class FloatingControllerView(
    context: Context,
    private val callbacks: Callbacks
) : FrameLayout(context) {

    interface Callbacks {
        fun onTranslateNowClicked()
        fun onToggleAutoMode()
        fun onToggleVisibility()
        fun onToggleInspectMode()
        fun onStartRegionSnip()
        fun onCycleSourceLanguage()
        fun onStopClicked()
        fun onDragMoved(deltaX: Int, deltaY: Int)
        fun onDragReleased()
        fun onScreenTouchedOutside()
    }

    private val collapsedPill: LinearLayout
    private val expandedBar: LinearLayout
    private val statusDot: View
    private val collapsedLangText: TextView
    private val btnAuto: TextView
    private val btnScan: ImageButton
    private val btnToggleVisibility: ImageButton
    private val btnSnip: ImageButton
    private val btnInspect: ImageButton
    private val btnLang: TextView
    private val btnStop: ImageButton
    private val btnCollapse: ImageButton

    private var isExpanded = false
    private var initialRawX = 0f
    private var initialRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var isDragging = false

    private val autoDimRunnable = Runnable {
        if (!isExpanded && !isDragging) {
            animate().alpha(0.36f).setDuration(250L).start()
        }
    }

    init {
        LayoutInflater.from(context).inflate(R.layout.view_floating_controller, this, true)

        collapsedPill = findViewById(R.id.collapsedPill)
        expandedBar = findViewById(R.id.expandedBar)
        statusDot = findViewById(R.id.statusDot)
        collapsedLangText = findViewById(R.id.collapsedLangText)
        btnAuto = findViewById(R.id.btnAutoMode)
        btnScan = findViewById(R.id.btnScanNow)
        btnToggleVisibility = findViewById(R.id.btnToggleVisibility)
        btnSnip = findViewById(R.id.btnRegionSnip)
        btnInspect = findViewById(R.id.btnInspectMode)
        btnLang = findViewById(R.id.btnQuickLang)
        btnStop = findViewById(R.id.btnStopService)
        btnCollapse = findViewById(R.id.btnCollapse)

        setupDragAndTap(collapsedPill)

        btnAuto.setOnClickListener { callbacks.onToggleAutoMode() }
        btnScan.setOnClickListener { callbacks.onTranslateNowClicked() }
        btnToggleVisibility.setOnClickListener { callbacks.onToggleVisibility() }
        btnSnip.setOnClickListener {
            setExpanded(false)
            callbacks.onStartRegionSnip()
        }
        btnInspect.setOnClickListener { callbacks.onToggleInspectMode() }
        btnLang.setOnClickListener { callbacks.onCycleSourceLanguage() }
        btnStop.setOnClickListener { callbacks.onStopClicked() }
        btnCollapse.setOnClickListener { setExpanded(false) }

        setExpanded(false)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            // User touched/swiped/zoomed the manga app underneath: wake fast change detector
            callbacks.onScreenTouchedOutside()
            return false
        }
        return super.onTouchEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragAndTap(handle: View) {
        val touchSlopPx = (10 * resources.displayMetrics.density).toInt()
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    removeCallbacks(autoDimRunnable)
                    animate().cancel()
                    initialRawX = event.rawX
                    initialRawY = event.rawY
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    isDragging = false
                    alpha = 1.0f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val totalDx = abs(event.rawX - initialRawX)
                    val totalDy = abs(event.rawY - initialRawY)
                    if (!isDragging && (totalDx > touchSlopPx || totalDy > touchSlopPx)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val dx = (event.rawX - lastRawX).toInt()
                        val dy = (event.rawY - lastRawY).toInt()
                        lastRawX = event.rawX
                        lastRawY = event.rawY
                        callbacks.onDragMoved(dx, dy)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isDragging) {
                        callbacks.onDragReleased()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        setExpanded(!isExpanded)
                    }
                    updateIdleAlpha()
                    true
                }
                else -> false
            }
        }
    }

    fun setExpanded(expanded: Boolean) {
        isExpanded = expanded
        collapsedPill.visibility = if (expanded) View.GONE else View.VISIBLE
        expandedBar.visibility = if (expanded) View.VISIBLE else View.GONE
        updateIdleAlpha()
    }

    fun updateState(
        autoEnabled: Boolean,
        isBusy: Boolean,
        overlaysVisible: Boolean,
        inspectMode: Boolean,
        sourceLanguage: SourceLanguage
    ) {
        collapsedLangText.text = sourceLanguage.shortBadge
        btnLang.text = sourceLanguage.shortBadge
        btnAuto.text = if (autoEnabled) "AUTO" else "TAP"
        btnAuto.isSelected = autoEnabled
        btnInspect.isSelected = inspectMode

        statusDot.setBackgroundResource(
            when {
                isBusy -> R.drawable.bg_status_dot_busy
                autoEnabled -> R.drawable.bg_status_dot_active
                else -> R.drawable.bg_status_dot_idle
            }
        )

        btnToggleVisibility.alpha = if (overlaysVisible) 1.0f else 0.45f
    }

    private fun updateIdleAlpha() {
        removeCallbacks(autoDimRunnable)
        animate().cancel()
        if (isExpanded) {
            alpha = 0.96f
        } else {
            alpha = 0.72f
            postDelayed(autoDimRunnable, 3000L)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(autoDimRunnable)
        super.onDetachedFromWindow()
    }
}
