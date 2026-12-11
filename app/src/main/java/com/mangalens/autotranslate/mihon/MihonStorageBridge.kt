package com.mangalens.autotranslate.mihon

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.mangalens.autotranslate.model.AppSettings
import com.mangalens.autotranslate.ocr.OcrEngine
import com.mangalens.autotranslate.raw.RawChapterProcessor
import com.mangalens.autotranslate.raw.RawPageSource
import com.mangalens.autotranslate.redraw.MangaPageRedrawer
import com.mangalens.autotranslate.translate.TranslationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class MihonDownloadedChapter(
    val sourceName: String,
    val mangaTitle: String,
    val chapterName: String,
    val chapterUri: Uri,
    val isCbzFile: Boolean,
    val coverUri: Uri?,
    val alreadyInLocal: Boolean
)

/**
 * Scoped-Storage bridge between MangaLens and Mihon (and Tachiyomi forks).
 * Reads raw chapters from <Mihon>/downloads/<Source>/<Manga>/<Chapter>,
 * cleans/redraws/translates them at full resolution, and writes ready-to-read .cbz chapters
 * straight into <Mihon>/local/<Manga>/ (with cover art preserved!) so they appear natively
 * in Mihon -> Browse -> Local Source with full native zoom, pan, and tracking.
 */
object MihonStorageBridge {

    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

    private val MIHON_PACKAGES = listOf(
        "app.mihon.mangalens",
        "app.mihon",
        "app.mihon.debug",
        "eu.kanade.tachiyomi.sy",
        "eu.kanade.tachiyomi.j2k",
        "eu.kanade.tachiyomi.az",
        "eu.kanade.tachiyomi"
    )

    fun findInstalledMihonPackage(context: Context): String? {
        val pm = context.packageManager
        for (pkg in MIHON_PACKAGES) {
            if (pm.getLaunchIntentForPackage(pkg) != null) return pkg
        }
        return null
    }

    fun launchMihonApp(context: Context): Boolean {
        val pkg = findInstalledMihonPackage(context) ?: return false
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return true
    }

    fun hasValidMihonTree(context: Context, uriString: String): Boolean {
        if (uriString.isBlank()) return false
        return try {
            val uri = Uri.parse(uriString)
            val root = DocumentFile.fromTreeUri(context, uri)
            root != null && root.exists() && root.isDirectory && root.canWrite()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Scans <Mihon>/downloads/<Source>/<Manga>/<Chapter> (both folder chapters and .cbz chapters).
     */
    suspend fun scanDownloadedChapters(
        context: Context,
        mihonTreeUri: Uri,
        targetLangBadge: String
    ): List<MihonDownloadedChapter> = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, mihonTreeUri) ?: return@withContext emptyList()
        val downloadsDir = findChildDirIgnoreCase(root, "downloads") ?: return@withContext emptyList()
        val localDir = findChildDirIgnoreCase(root, "local")

        val results = ArrayList<MihonDownloadedChapter>()

        for (sourceDir in downloadsDir.listFiles()) {
            if (!sourceDir.isDirectory) continue
            val sourceName = sourceDir.name ?: continue
            if (sourceName.startsWith(".")) continue

            for (mangaDir in sourceDir.listFiles()) {
                if (!mangaDir.isDirectory) continue
                val mangaTitle = mangaDir.name ?: continue
                if (mangaTitle.startsWith(".")) continue

                val children = mangaDir.listFiles()
                val coverFile = children.firstOrNull { f ->
                    f.isFile && (f.name?.lowercase()?.startsWith("cover.") == true)
                }

                // Check existing translated .cbz files in <Mihon>/local/<MangaTitle>
                val localMangaDir = localDir?.let { findChildDirIgnoreCase(it, mangaTitle) }
                val existingLocalNames = localMangaDir?.listFiles()
                    ?.mapNotNull { it.name?.lowercase() }
                    ?.toSet()
                    ?: emptySet()

                for (chapterEntry in children) {
                    val rawName = chapterEntry.name ?: continue
                    if (rawName.startsWith(".") || rawName.endsWith("_tmp")) continue

                    val isCbz = chapterEntry.isFile && rawName.lowercase().endsWith(".cbz")
                    val isFolder = chapterEntry.isDirectory
                    if (!isCbz && !isFolder) continue

                    val cleanChapterName = if (isCbz) rawName.substringBeforeLast('.') else rawName
                    val expectedLocalFile = buildLocalCbzFileName(cleanChapterName, targetLangBadge).lowercase()

                    results.add(
                        MihonDownloadedChapter(
                            sourceName = sourceName,
                            mangaTitle = mangaTitle,
                            chapterName = cleanChapterName,
                            chapterUri = chapterEntry.uri,
                            isCbzFile = isCbz,
                            coverUri = coverFile?.uri,
                            alreadyInLocal = expectedLocalFile in existingLocalNames
                        )
                    )
                }
            }
        }

        results.sortedWith(
            compareBy<MihonDownloadedChapter> { it.mangaTitle.lowercase() }
                .thenComparator { a, b -> RawChapterProcessor.naturalCompare(a.chapterName, b.chapterName) }
        )
    }

    /**
     * Translates, cleans/redraws, and embeds comic lettering for a downloaded Mihon chapter,
     * saving the finished .cbz straight into <Mihon>/local/<MangaTitle>/ so Mihon reads it natively!
     */
    suspend fun translateChapterToMihonLocal(
        context: Context,
        mihonTreeUri: Uri,
        chapter: MihonDownloadedChapter,
        settings: AppSettings,
        ocrEngine: OcrEngine,
        translationManager: TranslationManager,
        onProgress: (stage: String, current: Int, total: Int) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, mihonTreeUri) ?: return@withContext false

        onProgress("Loading raw pages…", 0, 1)
        val rawPages = if (chapter.isCbzFile) {
            RawChapterProcessor.importCbzArchive(context, chapter.chapterUri)
        } else {
            importDocumentFolderImages(context, chapter.chapterUri)
        }
        if (rawPages.isEmpty()) return@withContext false

        // Prepare <Mihon>/local/<MangaTitle>/
        val localDir = findOrCreateChildDir(root, "local") ?: return@withContext false
        val mangaLocalDir = findOrCreateChildDir(localDir, sanitizeDirName(chapter.mangaTitle))
            ?: return@withContext false

        // Copy cover.jpg so Mihon Local Source shows the manga's cover art automatically
        if (chapter.coverUri != null && findChildFileIgnoreCase(mangaLocalDir, "cover.jpg") == null) {
            copyDocumentFile(context, chapter.coverUri, mangaLocalDir, "cover.jpg", "image/jpeg")
        }

        val outFileName = buildLocalCbzFileName(chapter.chapterName, settings.targetLanguage.shortBadge)
        findChildFileIgnoreCase(mangaLocalDir, outFileName)?.delete()
        val outDoc = mangaLocalDir.createFile("application/x-cbz", outFileName) ?: return@withContext false

        translationManager.clearContext()
        val useWebp = settings.webpExport && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R

        return@withContext try {
            context.contentResolver.openOutputStream(outDoc.uri)?.use { outStream ->
                ZipOutputStream(outStream).use { zos ->
                    rawPages.forEachIndexed { idx, rawSource ->
                        onProgress(
                            "Translating & redrawing page ${idx + 1}/${rawPages.size}…",
                            idx + 1,
                            rawPages.size
                        )
                        val processed = RawChapterProcessor.analyzeRawPage(
                            source = rawSource,
                            settings = settings,
                            ocrEngine = ocrEngine,
                            translationManager = translationManager
                        )
                        val rawBmp = RawChapterProcessor.decodeSafeRawBitmap(rawSource.file, mutable = true)
                            ?: return@forEachIndexed

                        val finalBmp = if (processed != null && processed.bubbles.isNotEmpty()) {
                            MangaPageRedrawer.renderRedrawnPage(
                                context = context,
                                rawBitmap = rawBmp,
                                bubbles = processed.bubbles,
                                fontStyle = settings.mangaFontStyle,
                                allCaps = settings.allCapsMangaText,
                                globalFontScalePercent = settings.fontScalePercent,
                                inPlace = true
                            )
                        } else {
                            rawBmp
                        }
                        if (finalBmp !== rawBmp && !rawBmp.isRecycled) rawBmp.recycle()

                        try {
                            val pageEntry = String.format("%03d.%s", idx + 1, if (useWebp) "webp" else "jpg")
                            zos.putNextEntry(ZipEntry(pageEntry))
                            if (useWebp && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                                finalBmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 88, zos)
                            } else {
                                finalBmp.compress(Bitmap.CompressFormat.JPEG, 92, zos)
                            }
                            zos.closeEntry()
                        } finally {
                            if (!finalBmp.isRecycled) finalBmp.recycle()
                        }
                    }
                }
            }
            true
        } catch (_: Exception) {
            outDoc.delete()
            false
        }
    }

    private fun importDocumentFolderImages(context: Context, folderUri: Uri): List<RawPageSource> {
        val folder = DocumentFile.fromTreeUri(context, folderUri)
            ?: DocumentFile.fromSingleUri(context, folderUri)
            ?: return emptyList()
        if (!folder.isDirectory) return emptyList()

        val workDir = File(context.cacheDir, "mihon_bridge").apply {
            if (exists()) listFiles()?.forEach { it.delete() } else mkdirs()
        }

        val imageDocs = folder.listFiles()
            .filter { f ->
                val name = f.name ?: return@filter false
                val ext = name.substringAfterLast('.', "").lowercase()
                f.isFile && ext in IMAGE_EXTENSIONS && !name.startsWith("._")
            }
            .sortedWith { a, b -> RawChapterProcessor.naturalCompare(a.name ?: "", b.name ?: "") }

        val pages = ArrayList<RawPageSource>(imageDocs.size)
        imageDocs.forEachIndexed { idx, doc ->
            val name = doc.name ?: "page_${idx + 1}.jpg"
            val dest = File(workDir, String.format("p_%04d_%s", idx + 1, name.replace(Regex("[^a-zA-Z0-9._-]"), "_")))
            context.contentResolver.openInputStream(doc.uri)?.use { input ->
                FileOutputStream(dest).use { output -> input.copyTo(output) }
            }
            if (dest.exists() && dest.length() > 0L) {
                pages.add(RawPageSource(displayName = name, file = dest))
            }
        }
        return pages
    }

    private fun copyDocumentFile(
        context: Context,
        srcUri: Uri,
        destDir: DocumentFile,
        destName: String,
        mime: String
    ) {
        try {
            val dest = destDir.createFile(mime, destName) ?: return
            context.contentResolver.openInputStream(srcUri)?.use { input ->
                context.contentResolver.openOutputStream(dest.uri)?.use { output ->
                    input.copyTo(output)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun findChildDirIgnoreCase(parent: DocumentFile, name: String): DocumentFile? =
        parent.listFiles().firstOrNull { it.isDirectory && it.name.equals(name, ignoreCase = true) }

    private fun findChildFileIgnoreCase(parent: DocumentFile, name: String): DocumentFile? =
        parent.listFiles().firstOrNull { it.isFile && it.name.equals(name, ignoreCase = true) }

    private fun findOrCreateChildDir(parent: DocumentFile, name: String): DocumentFile? =
        findChildDirIgnoreCase(parent, name) ?: parent.createDirectory(name)

    fun buildLocalCbzFileName(chapterName: String, targetLangBadge: String): String {
        val clean = chapterName.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return "$clean [$targetLangBadge].cbz"
    }

    private fun sanitizeDirName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "MangaLens_Translated" }
}
