package com.mangalens.autotranslate.raw

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.mangalens.autotranslate.model.AppSettings
import com.mangalens.autotranslate.ocr.MangaBubbleMerger
import com.mangalens.autotranslate.ocr.OcrEngine
import com.mangalens.autotranslate.redraw.EditableRedrawBubble
import com.mangalens.autotranslate.redraw.MangaPageRedrawer
import com.mangalens.autotranslate.redraw.SpeechBubbleLocator
import com.mangalens.autotranslate.translate.TranslationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.max

data class RawPageSource(
    val displayName: String,
    val file: File
)

data class ProcessedRawPage(
    val source: RawPageSource,
    val width: Int,
    val height: Int,
    val bubbles: MutableList<EditableRedrawBubble>
)

/**
 * Handles loading raw manga images & .cbz/.zip chapters, running full-resolution OCR +
 * bubble contour detection + batch translation, and exporting redrawn pages to Gallery or .cbz.
 */
object RawChapterProcessor {

    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
    private val NATURAL_TOKEN_REGEX = Regex("(\\d+|\\D+)")

    /**
     * Natural filename comparator so page_2.png comes before page_10.png.
     */
    fun naturalCompare(a: String, b: String): Int {
        val tokensA = NATURAL_TOKEN_REGEX.findAll(a.lowercase()).map { it.value }.toList()
        val tokensB = NATURAL_TOKEN_REGEX.findAll(b.lowercase()).map { it.value }.toList()
        val count = minOf(tokensA.size, tokensB.size)
        for (i in 0 until count) {
            val ta = tokensA[i]
            val tb = tokensB[i]
            val na = ta.toLongOrNull()
            val nb = tb.toLongOrNull()
            val cmp = if (na != null && nb != null) {
                na.compareTo(nb)
            } else {
                ta.compareTo(tb)
            }
            if (cmp != 0) return cmp
        }
        return tokensA.size.compareTo(tokensB.size)
    }

    suspend fun importImageUris(context: Context, uris: List<Uri>): List<RawPageSource> =
        withContext(Dispatchers.IO) {
            val dir = prepareWorkDir(context)
            val result = ArrayList<RawPageSource>(uris.size)
            uris.forEachIndexed { idx, uri ->
                val name = queryFileName(context, uri) ?: "page_${idx + 1}.png"
                val outFile = File(dir, String.format("raw_%04d_%s", idx + 1, sanitizeName(name)))
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(outFile).use { output -> input.copyTo(output) }
                }
                if (outFile.exists() && outFile.length() > 0L) {
                    result.add(RawPageSource(displayName = name, file = outFile))
                }
            }
            result.sortedWith { x, y -> naturalCompare(x.displayName, y.displayName) }
        }

    suspend fun importCbzArchive(context: Context, cbzUri: Uri): List<RawPageSource> =
        withContext(Dispatchers.IO) {
            val dir = prepareWorkDir(context)
            val extracted = ArrayList<RawPageSource>()
            var index = 0

            context.contentResolver.openInputStream(cbzUri)?.use { rawStream ->
                ZipInputStream(rawStream).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val baseName = entry.name.substringAfterLast('/')
                            val ext = baseName.substringAfterLast('.', "").lowercase()
                            if (ext in IMAGE_EXTENSIONS && !baseName.startsWith("._")) {
                                index++
                                val outFile = File(dir, String.format("cbz_%04d_%s", index, sanitizeName(baseName)))
                                FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                                if (outFile.length() > 0L) {
                                    extracted.add(RawPageSource(displayName = baseName, file = outFile))
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }

            extracted.sortedWith { x, y -> naturalCompare(x.displayName, y.displayName) }
        }

    /**
     * Safely decodes a raw manga page at high clarity (up to 2400px longest edge) without OOM.
     */
    fun decodeSafeRawBitmap(file: File, maxDimension: Int = 2400, mutable: Boolean = false): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        val longest = max(bounds.outWidth, bounds.outHeight)
        while (longest / (sampleSize * 2) >= maxDimension) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = mutable
        }
        return BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
    }

    /**
     * Full-resolution OCR -> Bubble Merger -> Stage-2 Small-Text Boost ->
     * Flood-fill Bubble Contour Locator -> Context-Aware Batch Translation.
     */
    suspend fun analyzeRawPage(
        source: RawPageSource,
        settings: AppSettings,
        ocrEngine: OcrEngine,
        translationManager: TranslationManager
    ): ProcessedRawPage? = withContext(Dispatchers.Default) {
        val bitmap = decodeSafeRawBitmap(source.file) ?: return@withContext null
        try {
            val ocrElements = ocrEngine.recognize(bitmap, settings.sourceLanguage)
            var bubbles = MangaBubbleMerger.merge(
                rawElements = ocrElements,
                sourceLanguage = settings.sourceLanguage,
                preset = settings.readingPreset,
                imageWidth = bitmap.width,
                imageHeight = bitmap.height,
                filterFurigana = settings.filterFurigana,
                filterSfx = settings.filterSfx,
                applyScreenMarginFilter = false,
                sfxMode = settings.sfxMode
            )

            if (settings.smallTextBoost && bubbles.isNotEmpty()) {
                bubbles = ocrEngine.refineSmallBubbles(
                    bitmap = bitmap,
                    bubbles = bubbles,
                    language = settings.sourceLanguage,
                    preset = settings.readingPreset,
                    filterFurigana = settings.filterFurigana
                )
            }

            if (bubbles.isEmpty()) {
                return@withContext ProcessedRawPage(
                    source = source,
                    width = bitmap.width,
                    height = bitmap.height,
                    bubbles = mutableListOf()
                )
            }

            val locations = bubbles.map { b ->
                SpeechBubbleLocator.locate(
                    bitmap = bitmap,
                    ocrRect = Rect(b.left, b.top, b.right, b.bottom),
                    highPrecision = true
                )
            }

            val translations = translationManager.translateAll(
                texts = bubbles.map { it.text },
                settings = settings,
                pageBitmap = bitmap
            )

            val editable = bubbles.mapIndexed { idx, b ->
                val loc = locations[idx]
                EditableRedrawBubble(
                    id = "${b.left}_${b.top}_$idx",
                    ocrRect = Rect(b.left, b.top, b.right, b.bottom),
                    bubbleBounds = loc.bubbleBounds,
                    safeTextRect = loc.safeTextRect,
                    isEnclosedBubble = loc.isEnclosedBubble,
                    fillColor = loc.fillColor,
                    textColor = loc.textColor,
                    isDarkBubble = loc.isDarkBubble,
                    originalText = b.text,
                    translatedText = translations.getOrElse(idx) { b.text },
                    isOpenBubble = loc.isOpenBubble,
                    isSfx = b.isSfx
                )
            }.toMutableList()

            ProcessedRawPage(
                source = source,
                width = bitmap.width,
                height = bitmap.height,
                bubbles = editable
            )
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    suspend fun saveBitmapToGallery(
        context: Context,
        bitmap: Bitmap,
        fileNameNoExt: String
    ): Boolean = withContext(Dispatchers.IO) {
        val safeName = sanitizeName(fileNameNoExt).ifEmpty { "mangalens_page" } + ".png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/MangaLens")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return@withContext false

        return@withContext try {
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            true
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }

    suspend fun exportChapterToCbz(
        context: Context,
        destUri: Uri,
        pages: List<ProcessedRawPage>,
        settings: AppSettings,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): Boolean = withContext(Dispatchers.IO) {
        val useWebp = settings.webpExport && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        return@withContext try {
            context.contentResolver.openOutputStream(destUri)?.use { out ->
                ZipOutputStream(out).use { zos ->
                    pages.forEachIndexed { idx, page ->
                        onProgress(idx + 1, pages.size)
                        val raw = decodeSafeRawBitmap(page.source.file, mutable = true) ?: return@forEachIndexed
                        val rendered = MangaPageRedrawer.renderRedrawnPage(
                            context = context,
                            rawBitmap = raw,
                            bubbles = page.bubbles,
                            fontStyle = settings.mangaFontStyle,
                            allCaps = settings.allCapsMangaText,
                            globalFontScalePercent = settings.fontScalePercent,
                            inPlace = true
                        )
                        if (rendered !== raw && !raw.isRecycled) raw.recycle()

                        try {
                            val ext = if (useWebp) "webp" else "jpg"
                            val entryName = String.format("%03d_%s.%s", idx + 1, page.source.displayName.substringBeforeLast('.'), ext)
                            zos.putNextEntry(ZipEntry(sanitizeName(entryName)))
                            if (useWebp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                rendered.compress(Bitmap.CompressFormat.WEBP_LOSSY, 88, zos)
                            } else {
                                rendered.compress(Bitmap.CompressFormat.JPEG, 92, zos)
                            }
                            zos.closeEntry()
                        } finally {
                            if (!rendered.isRecycled) rendered.recycle()
                        }
                    }
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun prepareWorkDir(context: Context): File {
        val dir = File(context.cacheDir, "raw_studio")
        if (dir.exists()) {
            dir.listFiles()?.forEach { it.delete() }
        } else {
            dir.mkdirs()
        }
        return dir
    }

    private fun queryFileName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeName(name: String): String =
        name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
}
