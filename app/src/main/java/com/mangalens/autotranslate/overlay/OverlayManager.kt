package com.mangalens.autotranslate.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.mangalens.autotranslate.model.MangaFontStyle
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TranslatedOverlayItem

/**
 * Manages the WindowManager lifecycle for both the full-screen TranslationOverlayView
 * and the draggable edge-snapping FloatingControllerView.
 */
class OverlayManager(
    private val context: Context,
    private val callbacks: FloatingControllerView.Callbacks
) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var overlayView: TranslationOverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var controllerView: FloatingControllerView? = null
    private var controllerParams: WindowManager.LayoutParams? = null
    private var isAttached = false

    fun attach() {
        if (isAttached) return

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val ovParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val screenHeight = context.resources.displayMetrics.heightPixels
        val ctrlParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = (screenHeight * 0.28f).toInt()
        }

        overlayView = TranslationOverlayView(context)
        overlayParams = ovParams
        controllerView = FloatingControllerView(context, object : FloatingControllerView.Callbacks {
            override fun onTranslateNowClicked() = callbacks.onTranslateNowClicked()
            override fun onToggleAutoMode() = callbacks.onToggleAutoMode()
            override fun onToggleVisibility() = callbacks.onToggleVisibility()
            override fun onToggleInspectMode() = callbacks.onToggleInspectMode()
            override fun onStartRegionSnip() = callbacks.onStartRegionSnip()
            override fun onCycleSourceLanguage() = callbacks.onCycleSourceLanguage()
            override fun onStopClicked() = callbacks.onStopClicked()
            override fun onDragMoved(deltaX: Int, deltaY: Int) = moveController(deltaX, deltaY)
            override fun onDragReleased() = snapControllerToEdge()
            override fun onScreenTouchedOutside() = callbacks.onScreenTouchedOutside()
        })
        controllerParams = ctrlParams

        windowManager.addView(overlayView, ovParams)
        windowManager.addView(controllerView, ctrlParams)
        isAttached = true
    }

    fun detach() {
        if (!isAttached) return
        try {
            overlayView?.let { windowManager.removeView(it) }
        } catch (_: Exception) {
        }
        try {
            controllerView?.let { windowManager.removeView(it) }
        } catch (_: Exception) {
        }
        overlayView = null
        overlayParams = null
        controllerView = null
        controllerParams = null
        isAttached = false
    }

    fun updateTranslations(
        items: List<TranslatedOverlayItem>,
        fontScalePercent: Int,
        outlinedTextMode: Boolean,
        fontStyle: MangaFontStyle,
        allCaps: Boolean
    ) {
        overlayView?.updateTranslations(items, fontScalePercent, outlinedTextMode, fontStyle, allCaps)
    }

    fun clearOverlays() {
        overlayView?.clearOverlays()
    }

    fun setOverlayCanvasTemporarilyHidden(hidden: Boolean) {
        overlayView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    fun toggleUserOverlayVisibility(): Boolean {
        val view = overlayView ?: return true
        val next = !view.isBubblesVisible()
        view.setBubblesVisible(next)
        return next
    }

    fun isUserOverlayVisible(): Boolean = overlayView?.isBubblesVisible() ?: true

    fun toggleInspectMode(): Boolean {
        val view = overlayView ?: return false
        val params = overlayParams ?: return false
        val next = !view.isInspectMode()

        setOverlayTouchable(view, params, next)

        view.setInspectMode(next) { item ->
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("MangaLens Original", item.originalText))
            Toast.makeText(
                context,
                "${item.originalText}\n→ ${item.translatedText}\n(Original copied)",
                Toast.LENGTH_LONG
            ).show()
        }

        if (next) {
            Toast.makeText(context, "Inspect ON: tap any bubble to view & copy original text", Toast.LENGTH_SHORT).show()
        }
        return next
    }

    fun isInspectMode(): Boolean = overlayView?.isInspectMode() ?: false

    fun isSnipMode(): Boolean = overlayView?.isSnipMode() ?: false

    /**
     * Activates one-shot Region-Snip mode: user drags a box around any tiny corner note or
     * hard-to-read speech bubble, touch pass-through restores immediately, and onSnipped fires.
     */
    fun startRegionSnip(onSnipped: (Rect) -> Unit) {
        val view = overlayView ?: return
        val params = overlayParams ?: return

        setOverlayTouchable(view, params, touchable = true)
        Toast.makeText(context, "Drag a box over tiny text to zoom-translate", Toast.LENGTH_SHORT).show()

        view.setSnipMode(true) { selectedRect ->
            setOverlayTouchable(view, params, touchable = false)
            if (!selectedRect.isEmpty) {
                onSnipped(selectedRect)
            }
        }
    }

    private fun setOverlayTouchable(
        view: TranslationOverlayView,
        params: WindowManager.LayoutParams,
        touchable: Boolean
    ) {
        if (touchable) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    fun getNormalizedOverlayRects(): List<RectF> = overlayView?.getNormalizedOverlayRects() ?: emptyList()

    fun updateControllerState(
        autoEnabled: Boolean,
        isBusy: Boolean,
        overlaysVisible: Boolean,
        inspectMode: Boolean,
        sourceLanguage: SourceLanguage
    ) {
        controllerView?.updateState(autoEnabled, isBusy, overlaysVisible, inspectMode, sourceLanguage)
    }

    private fun moveController(dx: Int, dy: Int) {
        val params = controllerParams ?: return
        val view = controllerView ?: return
        val dm = context.resources.displayMetrics
        params.x = (params.x + dx).coerceIn(0, (dm.widthPixels - view.width).coerceAtLeast(0))
        params.y = (params.y + dy).coerceIn(48, (dm.heightPixels - view.height - 48).coerceAtLeast(48))
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    private fun snapControllerToEdge() {
        val params = controllerParams ?: return
        val view = controllerView ?: return
        val dm = context.resources.displayMetrics
        val centerX = params.x + view.width / 2
        params.x = if (centerX < dm.widthPixels / 2) 0 else (dm.widthPixels - view.width).coerceAtLeast(0)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }
}
