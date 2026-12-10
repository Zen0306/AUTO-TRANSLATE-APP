package com.mangalens.autotranslate.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.mangalens.autotranslate.R
import com.mangalens.autotranslate.databinding.ActivityRawStudioBinding
import com.mangalens.autotranslate.ocr.OcrEngine
import com.mangalens.autotranslate.prefs.SettingsRepository
import com.mangalens.autotranslate.raw.ProcessedRawPage
import com.mangalens.autotranslate.raw.RawChapterProcessor
import com.mangalens.autotranslate.raw.RawPageSource
import com.mangalens.autotranslate.redraw.EditableRedrawBubble
import com.mangalens.autotranslate.redraw.MangaPageRedrawer
import com.mangalens.autotranslate.translate.TranslationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Raw Manga Translator, Redrawer & Typesetter Studio:
 * Upload raw PNG/JPG/WebP pages, share a page directly from Mihon, or pick a .cbz/.zip chapter ->
 * full-resolution OCR -> clean/inpaint bubbles -> embed comic translations -> tap any bubble to fine-tune ->
 * export to Gallery or a ready-to-read translated .cbz chapter!
 */
class RawStudioActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRawStudioBinding
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var translationManager: TranslationManager
    private val ocrEngine = OcrEngine()

    private var pages: List<ProcessedRawPage> = emptyList()
    private var currentIndex = 0
    private var showingRawOriginal = false

    private var currentRawBitmap: Bitmap? = null
    private var currentRenderedBitmap: Bitmap? = null

    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            setBusyState(true, "Importing ${uris.size} raw page(s)…")
            val sources = RawChapterProcessor.importImageUris(this@RawStudioActivity, uris)
            processImportedSources(sources)
        }
    }

    private val pickCbzLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            setBusyState(true, "Extracting raw .cbz / .zip chapter…")
            val sources = RawChapterProcessor.importCbzArchive(this@RawStudioActivity, uri)
            processImportedSources(sources)
        }
    }

    private val createCbzLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-cbz")
    ) { uri ->
        if (uri == null || pages.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            setBusyState(true, "Rendering & exporting .cbz chapter…")
            val ok = RawChapterProcessor.exportChapterToCbz(
                context = this@RawStudioActivity,
                destUri = uri,
                pages = pages,
                settings = settingsRepo.current(),
                onProgress = { cur, total ->
                    runOnUiThread {
                        binding.textStudioStatus.text = "Exporting .cbz ($cur / $total)…"
                        binding.progressProcessing.max = total
                        binding.progressProcessing.progress = cur
                    }
                }
            )
            setBusyState(false, if (ok) "Exported ${pages.size} pages to .cbz!" else "CBZ export failed")
            Toast.makeText(
                this@RawStudioActivity,
                if (ok) "Translated .cbz exported! Open it in Mihon/Tachiyomi." else "Failed to export .cbz",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRawStudioBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settingsRepo = SettingsRepository(this)
        translationManager = TranslationManager(
            cacheFile = File(cacheDir, "mangalens_tx_cache.tsv")
        )

        setupButtons()
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(incoming: Intent?) {
        val action = incoming?.action ?: return
        val sharedUris: List<Uri> = when (action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    incoming.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    incoming.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                }
                list ?: emptyList()
            }
            else -> emptyList()
        }

        if (sharedUris.isNotEmpty()) {
            lifecycleScope.launch {
                setBusyState(true, "Translating shared manga page(s)…")
                val sources = RawChapterProcessor.importImageUris(this@RawStudioActivity, sharedUris)
                processImportedSources(sources)
            }
        }
    }

    private fun setupButtons() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnPickImages.setOnClickListener {
            pickImagesLauncher.launch(arrayOf("image/*"))
        }

        binding.btnPickCbz.setOnClickListener {
            pickCbzLauncher.launch(arrayOf("application/zip", "application/x-cbz", "application/octet-stream", "*/*"))
        }

        binding.btnCompareRaw.setOnClickListener {
            showingRawOriginal = !showingRawOriginal
            binding.btnCompareRaw.text = getString(
                if (showingRawOriginal) R.string.btn_show_redrawn else R.string.btn_show_raw
            )
            displayCurrentBitmap(preserveZoom = true)
        }

        binding.btnPrevPage.setOnClickListener {
            if (currentIndex > 0) {
                showPage(currentIndex - 1)
            }
        }

        binding.btnNextPage.setOnClickListener {
            if (currentIndex + 1 < pages.size) {
                showPage(currentIndex + 1)
            }
        }

        binding.btnSavePage.setOnClickListener {
            saveCurrentPageToGallery()
        }

        binding.btnSaveAll.setOnClickListener {
            saveAllPagesToGallery()
        }

        binding.btnExportCbz.setOnClickListener {
            if (pages.isEmpty()) return@setOnClickListener
            createCbzLauncher.launch("MangaLens_Translated.cbz")
        }

        binding.zoomableMangaView.onImageTapped = { bmpX, bmpY ->
            if (!showingRawOriginal && pages.isNotEmpty()) {
                handleBubbleTap(bmpX.toInt(), bmpY.toInt())
            }
        }
    }

    private suspend fun processImportedSources(sources: List<RawPageSource>) {
        if (sources.isEmpty()) {
            setBusyState(false, "No valid images found")
            Toast.makeText(this, "No PNG/JPG/WebP manga images found in selection.", Toast.LENGTH_LONG).show()
            return
        }

        val settings = settingsRepo.current()
        translationManager.clearContext()

        val processed = ArrayList<ProcessedRawPage>(sources.size)
        binding.progressProcessing.isIndeterminate = false
        binding.progressProcessing.max = sources.size

        for (i in sources.indices) {
            binding.progressProcessing.progress = i + 1
            binding.textStudioStatus.text = "Translating & cleaning page ${i + 1} / ${sources.size}…"
            val page = RawChapterProcessor.analyzeRawPage(
                source = sources[i],
                settings = settings,
                ocrEngine = ocrEngine,
                translationManager = translationManager
            )
            if (page != null) {
                processed.add(page)
            }
        }

        pages = processed
        setBusyState(false, "${processed.size} page(s) ready • Tap any bubble to edit")

        if (processed.isNotEmpty()) {
            binding.emptyStateContainer.visibility = View.GONE
            binding.bottomControlsBar.visibility = View.VISIBLE
            binding.btnCompareRaw.visibility = View.VISIBLE
            showingRawOriginal = false
            binding.btnCompareRaw.text = getString(R.string.btn_show_raw)
            showPage(0)
        }
    }

    private fun showPage(index: Int, preserveZoom: Boolean = false) {
        if (index !in pages.indices) return
        currentIndex = index
        val page = pages[index]
        val settings = settingsRepo.current()

        binding.textPageCounter.text = "Page ${index + 1} / ${pages.size} (${page.bubbles.count { !it.deleted }} bubbles)"
        binding.btnPrevPage.isEnabled = index > 0
        binding.btnNextPage.isEnabled = index + 1 < pages.size

        lifecycleScope.launch {
            val pair = withContext(Dispatchers.Default) {
                val raw = RawChapterProcessor.decodeSafeRawBitmap(page.source.file) ?: return@withContext null
                val redrawn = MangaPageRedrawer.renderRedrawnPage(
                    context = this@RawStudioActivity,
                    rawBitmap = raw,
                    bubbles = page.bubbles,
                    fontStyle = settings.mangaFontStyle,
                    allCaps = settings.allCapsMangaText,
                    globalFontScalePercent = settings.fontScalePercent
                )
                raw to redrawn
            } ?: return@launch

            val oldRaw = currentRawBitmap
            val oldRendered = currentRenderedBitmap
            currentRawBitmap = pair.first
            currentRenderedBitmap = pair.second

            displayCurrentBitmap(preserveZoom)

            if (oldRaw != null && !oldRaw.isRecycled && oldRaw != currentRawBitmap) oldRaw.recycle()
            if (oldRendered != null && !oldRendered.isRecycled && oldRendered != currentRenderedBitmap) oldRendered.recycle()
        }
    }

    private fun displayCurrentBitmap(preserveZoom: Boolean) {
        val target = if (showingRawOriginal) currentRawBitmap else currentRenderedBitmap
        binding.zoomableMangaView.setImageBitmap(target, preserveZoom = preserveZoom)
    }

    private fun handleBubbleTap(x: Int, y: Int) {
        val page = pages.getOrNull(currentIndex) ?: return
        val hit = page.bubbles.firstOrNull { b ->
            b.bubbleBounds.contains(x, y) || b.ocrRect.contains(x, y) || b.safeTextRect.contains(x, y)
        } ?: return

        showEditBubbleDialog(hit)
    }

    private fun showEditBubbleDialog(bubble: EditableRedrawBubble) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (18 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }

        val origLabel = TextView(this).apply {
            text = "Original OCR: ${bubble.originalText}"
            textSize = 12f
            alpha = 0.75f
        }
        val editTranslation = EditText(this).apply {
            setText(bubble.translatedText)
            hint = "Translated text"
        }

        val scaleLabel = TextView(this).apply {
            text = "Bubble text size: ${(bubble.fontScaleMultiplier * 100).toInt()}%"
            textSize = 12f
            setPadding(0, 16, 0, 4)
        }
        val scaleSeek = SeekBar(this).apply {
            max = 90 // 60% to 150%
            progress = ((bubble.fontScaleMultiplier * 100).toInt() - 60).coerceIn(0, 90)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    scaleLabel.text = "Bubble text size: ${progress + 60}%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }

        container.addView(origLabel)
        container.addView(editTranslation)
        container.addView(scaleLabel)
        container.addView(scaleSeek)

        val toggleDeleteLabel = if (bubble.deleted) "Restore Bubble" else "Remove Bubble"

        AlertDialog.Builder(this)
            .setTitle("Edit Speech Bubble")
            .setView(container)
            .setPositiveButton("Apply") { _, _ ->
                bubble.translatedText = editTranslation.text.toString().trim()
                bubble.fontScaleMultiplier = (scaleSeek.progress + 60) / 100f
                bubble.deleted = false
                showPage(currentIndex, preserveZoom = true)
            }
            .setNeutralButton(toggleDeleteLabel) { _, _ ->
                bubble.deleted = !bubble.deleted
                showPage(currentIndex, preserveZoom = true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveCurrentPageToGallery() {
        val page = pages.getOrNull(currentIndex) ?: return
        val rendered = currentRenderedBitmap ?: return
        lifecycleScope.launch {
            val baseName = "MangaLens_${page.source.displayName.substringBeforeLast('.')}"
            val ok = RawChapterProcessor.saveBitmapToGallery(this@RawStudioActivity, rendered, baseName)
            Toast.makeText(
                this@RawStudioActivity,
                if (ok) "Saved to Pictures/MangaLens!" else "Could not save image",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun saveAllPagesToGallery() {
        if (pages.isEmpty()) return
        val settings = settingsRepo.current()
        lifecycleScope.launch {
            setBusyState(true, "Saving all ${pages.size} redrawn pages…")
            var saved = 0
            pages.forEachIndexed { idx, page ->
                binding.progressProcessing.max = pages.size
                binding.progressProcessing.progress = idx + 1
                binding.textStudioStatus.text = "Saving page ${idx + 1} / ${pages.size}…"
                val raw = withContext(Dispatchers.IO) {
                    RawChapterProcessor.decodeSafeRawBitmap(page.source.file)
                } ?: return@forEachIndexed
                val rendered = withContext(Dispatchers.Default) {
                    try {
                        MangaPageRedrawer.renderRedrawnPage(
                            context = this@RawStudioActivity,
                            rawBitmap = raw,
                            bubbles = page.bubbles,
                            fontStyle = settings.mangaFontStyle,
                            allCaps = settings.allCapsMangaText,
                            globalFontScalePercent = settings.fontScalePercent
                        )
                    } finally {
                        raw.recycle()
                    }
                }
                try {
                    val name = String.format("MangaLens_%03d_%s", idx + 1, page.source.displayName.substringBeforeLast('.'))
                    if (RawChapterProcessor.saveBitmapToGallery(this@RawStudioActivity, rendered, name)) {
                        saved++
                    }
                } finally {
                    rendered.recycle()
                }
            }
            setBusyState(false, "Saved $saved / ${pages.size} pages to Pictures/MangaLens")
            Toast.makeText(this@RawStudioActivity, "Saved $saved page(s) to Gallery!", Toast.LENGTH_LONG).show()
        }
    }

    private fun setBusyState(busy: Boolean, status: String) {
        binding.textStudioStatus.text = status
        binding.progressProcessing.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnPickImages.isEnabled = !busy
        binding.btnPickCbz.isEnabled = !busy
        binding.btnSavePage.isEnabled = !busy
        binding.btnSaveAll.isEnabled = !busy
        binding.btnExportCbz.isEnabled = !busy
    }

    override fun onDestroy() {
        binding.zoomableMangaView.setImageBitmap(null)
        currentRawBitmap?.recycle()
        currentRenderedBitmap?.recycle()
        ocrEngine.close()
        translationManager.close()
        super.onDestroy()
    }
}
