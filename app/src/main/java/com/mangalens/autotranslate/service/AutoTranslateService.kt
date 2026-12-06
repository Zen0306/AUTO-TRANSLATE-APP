package com.mangalens.autotranslate.service

import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.mangalens.autotranslate.MangaLensApp
import com.mangalens.autotranslate.R
import com.mangalens.autotranslate.capture.FrameChangeDetector
import com.mangalens.autotranslate.capture.ScreenCaptureManager
import com.mangalens.autotranslate.model.MergedBubble
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TranslatedOverlayItem
import com.mangalens.autotranslate.ocr.BubbleColorSampler
import com.mangalens.autotranslate.ocr.MangaBubbleMerger
import com.mangalens.autotranslate.ocr.OcrEngine
import com.mangalens.autotranslate.overlay.FloatingControllerView
import com.mangalens.autotranslate.overlay.OverlayManager
import com.mangalens.autotranslate.prefs.SettingsRepository
import com.mangalens.autotranslate.translate.TranslationManager
import com.mangalens.autotranslate.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.roundToInt

/**
 * Ultra-fast foreground MediaProjection service:
 * - Instant touch-outside wakeup so panning, pinch-to-zoom, and page turns feel native
 * - Zero-allocation RGBA buffer probing for page-turn & scroll detection
 * - Rapid settle detection + smooth fade-out/fade-in overlay transitions
 * - Concurrent color sampling + progressive cache-first bubble rendering
 */
class AutoTranslateService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val translateMutex = Mutex()
    private val touchWakeChannel = Channel<Unit>(Channel.CONFLATED)

    private lateinit var settingsRepo: SettingsRepository
    private lateinit var translationManager: TranslationManager
    private var captureManager: ScreenCaptureManager? = null
    private var overlayManager: OverlayManager? = null
    private val changeDetector = FrameChangeDetector()
    private val ocrEngine = OcrEngine()

    private var monitorJob: Job? = null
    private var lastTranslatedSignature: FrameChangeDetector.FrameSignature? = null
    @Volatile
    private var recentTouchUntilMs: Long = 0L
    private var isBusy = false

    override fun onCreate() {
        super.onCreate()
        settingsRepo = SettingsRepository(this)
        translationManager = TranslationManager(
            cacheFile = File(cacheDir, "mangalens_tx_cache.tsv")
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForegroundWithProjectionType()
                initializeSession(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithProjectionType() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun initializeSession(resultCode: Int, resultData: Intent) {
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            stopSelf()
            return
        }

        captureManager?.stop()
        captureManager = ScreenCaptureManager(
            context = this,
            mediaProjection = projection,
            onProjectionStopped = { stopSelf() }
        )

        if (overlayManager == null) {
            overlayManager = OverlayManager(this, controllerCallbacks)
            overlayManager?.attach()
        }

        _isRunning.value = true
        syncControllerUi()

        serviceScope.launch {
            val s = settingsRepo.current()
            try {
                translationManager.warmUpOfflineModel(s.sourceLanguage, s.targetLanguage)
            } catch (_: Exception) {
            }
        }

        startMonitorLoop()

        if (settingsRepo.current().autoTranslateEnabled) {
            serviceScope.launch {
                delay(240)
                translateCurrentScreen(hideOverlayFirst = false)
            }
        }
    }

    private val controllerCallbacks = object : FloatingControllerView.Callbacks {
        override fun onTranslateNowClicked() {
            serviceScope.launch {
                translateCurrentScreen(hideOverlayFirst = true)
            }
        }

        override fun onToggleAutoMode() {
            val next = !settingsRepo.current().autoTranslateEnabled
            settingsRepo.update { it.copy(autoTranslateEnabled = next) }
            syncControllerUi()
            if (next) {
                lastTranslatedSignature = null
                serviceScope.launch { translateCurrentScreen(hideOverlayFirst = true) }
            }
        }

        override fun onToggleVisibility() {
            overlayManager?.toggleUserOverlayVisibility()
            syncControllerUi()
        }

        override fun onToggleInspectMode() {
            overlayManager?.toggleInspectMode()
            syncControllerUi()
        }

        override fun onCycleSourceLanguage() {
            val languages = listOf(
                SourceLanguage.JAPANESE,
                SourceLanguage.KOREAN,
                SourceLanguage.CHINESE,
                SourceLanguage.LATIN
            )
            val current = settingsRepo.current().sourceLanguage
            val next = languages[(languages.indexOf(current) + 1) % languages.size]
            settingsRepo.update { it.copy(sourceLanguage = next) }
            lastTranslatedSignature = null
            syncControllerUi()
            serviceScope.launch {
                try {
                    translationManager.warmUpOfflineModel(next, settingsRepo.current().targetLanguage)
                } catch (_: Exception) {
                }
                translateCurrentScreen(hideOverlayFirst = true)
            }
        }

        override fun onStopClicked() {
            stopSelf()
        }

        override fun onDragMoved(deltaX: Int, deltaY: Int) = Unit
        override fun onDragReleased() = Unit

        override fun onScreenTouchedOutside() {
            // User touched/swiped/zoomed the manga app: wake monitor loop immediately
            recentTouchUntilMs = System.currentTimeMillis() + 1600L
            touchWakeChannel.trySend(Unit)
        }
    }

    /**
     * Zero-allocation polling loop with instant touch-outside wakeup:
     * - Idle while reading: low-frequency check (saves battery)
     * - Active touch/pan/zoom/page-turn: switches to 80ms burst probing so old bubbles fade out
     *   immediately as you move/zoom, and new bubbles fade in as soon as you release.
     */
    private fun startMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                val settings = settingsRepo.current()
                val inTouchBurst = System.currentTimeMillis() < recentTouchUntilMs
                val waitMs = if (inTouchBurst) 80L else settings.scanIntervalMs.coerceIn(220L, 1500L)

                // Sleep until either the poll interval elapses OR the user touches the manga screen
                withTimeoutOrNull(waitMs) {
                    touchWakeChannel.receive()
                }

                if (!settings.autoTranslateEnabled || isBusy) continue
                if (overlayManager?.isInspectMode() == true) continue
                val capture = captureManager ?: continue

                if (capture.reconfigureIfDisplayChanged()) {
                    withContext(Dispatchers.Main) { overlayManager?.clearOverlays() }
                    lastTranslatedSignature = null
                    delay(180)
                    continue
                }

                val excluded = withContext(Dispatchers.Main) {
                    overlayManager?.getNormalizedOverlayRects() ?: emptyList()
                }
                val probeSig = capture.probeLatestFrameSignature(changeDetector, excluded) ?: continue

                val diff = changeDetector.computeDifference(lastTranslatedSignature, probeSig)
                val activeThreshold = if (System.currentTimeMillis() < recentTouchUntilMs) {
                    0.018f // Sensitive during active pan/zoom so bubbles fade out immediately
                } else {
                    FrameChangeDetector.PAGE_CHANGE_THRESHOLD
                }

                if (diff < activeThreshold) {
                    continue
                }

                // Screen is panning, zooming, or flipping page: smoothly fade out old overlays
                withContext(Dispatchers.Main) { overlayManager?.clearOverlays() }

                // Wait for pan/zoom/page-turn motion to finish settling
                var prevSig = probeSig
                val settleStep = settings.settleDelayMs.coerceIn(90L, 600L)
                for (attempt in 0 until 16) {
                    delay(settleStep)
                    if (!settingsRepo.current().autoTranslateEnabled) break
                    val nextSig = capture.probeLatestFrameSignature(changeDetector) ?: continue
                    val motion = changeDetector.computeDifference(prevSig, nextSig)
                    prevSig = nextSig
                    if (motion < FrameChangeDetector.SETTLED_THRESHOLD) {
                        break
                    }
                }

                if (settingsRepo.current().autoTranslateEnabled) {
                    translateCurrentScreen(hideOverlayFirst = false)
                }
            }
        }
    }

    private suspend fun translateCurrentScreen(hideOverlayFirst: Boolean) {
        if (!translateMutex.tryLock()) return
        try {
            val capture = captureManager ?: return
            val settings = settingsRepo.current()

            isBusy = true
            syncControllerUi()

            if (hideOverlayFirst) {
                withContext(Dispatchers.Main) {
                    overlayManager?.setOverlayCanvasTemporarilyHidden(true)
                }
                // Wait ~2 vsyncs for SurfaceFlinger to composite the raw manga page
                delay(55)
            }

            val frame = capture.acquireLatestFrame()
            if (hideOverlayFirst) {
                withContext(Dispatchers.Main) {
                    overlayManager?.setOverlayCanvasTemporarilyHidden(false)
                }
            }

            if (frame == null) return

            val rawSignature = changeDetector.computeSignature(frame.bitmap)

            // 1. Fast on-device OCR (1080px downscaled)
            val ocrElements = ocrEngine.recognize(frame.bitmap, settings.sourceLanguage)
            if (ocrElements.isEmpty()) {
                lastTranslatedSignature = rawSignature
                withContext(Dispatchers.Main) { overlayManager?.clearOverlays() }
                return
            }

            // 2. Manga speech-bubble grouping (furigana strip, SFX filter, double-page spine aware)
            val bubbles = MangaBubbleMerger.merge(
                rawElements = ocrElements,
                sourceLanguage = settings.sourceLanguage,
                preset = settings.readingPreset,
                imageWidth = frame.bitmap.width,
                imageHeight = frame.bitmap.height,
                filterFurigana = settings.filterFurigana,
                filterSfx = settings.filterSfx
            )
            if (bubbles.isEmpty()) {
                lastTranslatedSignature = rawSignature
                withContext(Dispatchers.Main) { overlayManager?.clearOverlays() }
                return
            }

            // 3. Sample adaptive bubble colors in parallel with translation
            val palettesDeferred = serviceScope.async(Dispatchers.Default) {
                bubbles.map { bubble ->
                    BubbleColorSampler.sample(
                        bitmap = frame.bitmap,
                        rect = Rect(bubble.left, bubble.top, bubble.right, bubble.bottom),
                        opacityPercent = settings.overlayOpacityPercent,
                        adaptive = settings.adaptiveBubbleColors
                    )
                }
            }

            // 4. Batch translate with progressive cache-first rendering
            val translations = translationManager.translateAll(
                texts = bubbles.map { it.text },
                settings = settings,
                onCachedPartial = { partial ->
                    val palettes = palettesDeferred.await()
                    val partialItems = buildOverlayItems(
                        bubbles = bubbles,
                        translations = partial,
                        palettes = palettes,
                        scaleX = frame.scaleToScreenX,
                        scaleY = frame.scaleToScreenY
                    )
                    if (partialItems.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            overlayManager?.updateTranslations(
                                partialItems,
                                settings.fontScalePercent,
                                settings.outlinedTextMode
                            )
                        }
                    }
                }
            )

            val palettes = palettesDeferred.await()
            val finalItems = buildOverlayItems(
                bubbles = bubbles,
                translations = translations,
                palettes = palettes,
                scaleX = frame.scaleToScreenX,
                scaleY = frame.scaleToScreenY
            )

            lastTranslatedSignature = rawSignature

            withContext(Dispatchers.Main) {
                overlayManager?.updateTranslations(
                    finalItems,
                    settings.fontScalePercent,
                    settings.outlinedTextMode
                )
            }
        } catch (_: Exception) {
            // Keep service resilient; never crash while reading
        } finally {
            isBusy = false
            syncControllerUi()
            translateMutex.unlock()
        }
    }

    private fun buildOverlayItems(
        bubbles: List<MergedBubble>,
        translations: List<String?>,
        palettes: List<BubbleColorSampler.BubblePalette>,
        scaleX: Float,
        scaleY: Float
    ): List<TranslatedOverlayItem> {
        val result = ArrayList<TranslatedOverlayItem>(bubbles.size)
        for (idx in bubbles.indices) {
            val translated = translations.getOrNull(idx) ?: continue
            val bubble = bubbles[idx]
            val palette = palettes[idx]
            val screenRect = Rect(
                (bubble.left * scaleX).roundToInt(),
                (bubble.top * scaleY).roundToInt(),
                (bubble.right * scaleX).roundToInt(),
                (bubble.bottom * scaleY).roundToInt()
            )
            result.add(
                TranslatedOverlayItem(
                    id = "${bubble.left}_${bubble.top}_$idx",
                    bounds = screenRect,
                    originalText = bubble.text,
                    translatedText = translated,
                    backgroundColor = palette.backgroundColor,
                    textColor = palette.textColor,
                    isDarkBubble = palette.isDark
                )
            )
        }
        return result
    }

    private fun syncControllerUi() {
        val settings = settingsRepo.current()
        serviceScope.launch(Dispatchers.Main) {
            overlayManager?.updateControllerState(
                autoEnabled = settings.autoTranslateEnabled,
                isBusy = isBusy,
                overlaysVisible = overlayManager?.isUserOverlayVisible() ?: true,
                inspectMode = overlayManager?.isInspectMode() ?: false,
                sourceLanguage = settings.sourceLanguage
            )
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AutoTranslateService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, MangaLensApp.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(R.drawable.ic_tile_translate)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .addAction(0, getString(R.string.action_stop), stopIntent)
            .build()
    }

    override fun onDestroy() {
        _isRunning.value = false
        monitorJob?.cancel()
        captureManager?.stop()
        captureManager = null
        overlayManager?.detach()
        overlayManager = null
        ocrEngine.close()
        translationManager.close()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.mangalens.autotranslate.action.START"
        const val ACTION_STOP = "com.mangalens.autotranslate.action.STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val NOTIFICATION_ID = 4201

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, AutoTranslateService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AutoTranslateService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
