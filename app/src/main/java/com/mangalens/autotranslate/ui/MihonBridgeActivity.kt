package com.mangalens.autotranslate.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.mangalens.autotranslate.R
import com.mangalens.autotranslate.databinding.ActivityMihonBridgeBinding
import com.mangalens.autotranslate.mihon.MihonDownloadedChapter
import com.mangalens.autotranslate.mihon.MihonStorageBridge
import com.mangalens.autotranslate.ocr.OcrEngine
import com.mangalens.autotranslate.prefs.SettingsRepository
import com.mangalens.autotranslate.translate.TranslationManager
import kotlinx.coroutines.launch
import java.io.File

/**
 * Direct Mihon Companion Bridge:
 * Link your Mihon storage folder once -> browse downloaded raw chapters ->
 * tap any chapter to clean, redraw, translate, and place directly into Mihon's Local Source!
 */
class MihonBridgeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMihonBridgeBinding
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var translationManager: TranslationManager
    private val ocrEngine = OcrEngine()

    private var chapters: List<MihonDownloadedChapter> = emptyList()
    private var isProcessing = false
    private lateinit var adapter: ChapterAdapter

    private val pickMihonFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        settingsRepo.update { it.copy(mihonTreeUri = uri.toString()) }
        refreshChapters()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMihonBridgeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settingsRepo = SettingsRepository(this)
        translationManager = TranslationManager(
            cacheFile = File(cacheDir, "mangalens_tx_cache.tsv")
        )

        adapter = ChapterAdapter { chapter -> translateAndSend(chapter) }
        binding.recyclerChapters.layoutManager = LinearLayoutManager(this)
        binding.recyclerChapters.adapter = adapter

        binding.btnBack.setOnClickListener { finish() }
        binding.btnPickMihonFolder.setOnClickListener {
            pickMihonFolderLauncher.launch(null)
        }

        val hasMihonApp = MihonStorageBridge.findInstalledMihonPackage(this) != null
        binding.btnOpenMihon.visibility = if (hasMihonApp) View.VISIBLE else View.GONE
        binding.btnOpenMihon.setOnClickListener {
            if (!MihonStorageBridge.launchMihonApp(this)) {
                Toast.makeText(this, "Mihon is not installed on this device.", Toast.LENGTH_SHORT).show()
            }
        }

        refreshChapters()
    }

    private fun refreshChapters() {
        val uriString = settingsRepo.current().mihonTreeUri
        val linked = MihonStorageBridge.hasValidMihonTree(this, uriString)

        if (!linked) {
            binding.textFolderState.text = getString(R.string.mihon_folder_not_linked)
            binding.btnPickMihonFolder.text = getString(R.string.btn_link_folder)
            binding.textEmptyChapters.visibility = View.VISIBLE
            adapter.submitList(emptyList())
            return
        }

        binding.textFolderState.text = getString(R.string.mihon_folder_linked)
        binding.btnPickMihonFolder.text = getString(R.string.btn_change_folder)
        binding.progressBridge.isIndeterminate = true
        binding.progressBridge.visibility = View.VISIBLE
        binding.textBridgeStatus.text = "Scanning Mihon downloads…"

        lifecycleScope.launch {
            val found = MihonStorageBridge.scanDownloadedChapters(
                context = this@MihonBridgeActivity,
                mihonTreeUri = Uri.parse(uriString),
                targetLangBadge = settingsRepo.current().targetLanguage.shortBadge
            )
            chapters = found
            adapter.submitList(found)
            binding.progressBridge.visibility = View.GONE
            binding.textEmptyChapters.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
            binding.textBridgeStatus.text = if (found.isEmpty()) {
                "No downloaded chapters found in Mihon/downloads/"
            } else {
                "${found.size} downloaded chapter(s) ready"
            }
        }
    }

    private fun translateAndSend(chapter: MihonDownloadedChapter) {
        if (isProcessing) return
        val uriString = settingsRepo.current().mihonTreeUri
        if (uriString.isBlank()) return

        isProcessing = true
        binding.progressBridge.isIndeterminate = false
        binding.progressBridge.visibility = View.VISIBLE
        binding.btnPickMihonFolder.isEnabled = false
        adapter.setEnabled(false)

        lifecycleScope.launch {
            val ok = MihonStorageBridge.translateChapterToMihonLocal(
                context = this@MihonBridgeActivity,
                mihonTreeUri = Uri.parse(uriString),
                chapter = chapter,
                settings = settingsRepo.current(),
                ocrEngine = ocrEngine,
                translationManager = translationManager,
                onProgress = { stage, cur, total ->
                    runOnUiThread {
                        binding.textBridgeStatus.text = "${chapter.chapterName}: $stage"
                        binding.progressBridge.max = total.coerceAtLeast(1)
                        binding.progressBridge.progress = cur
                    }
                }
            )
            isProcessing = false
            binding.progressBridge.visibility = View.GONE
            binding.btnPickMihonFolder.isEnabled = true
            adapter.setEnabled(true)

            if (ok) {
                Toast.makeText(
                    this@MihonBridgeActivity,
                    "Done! Open Mihon → Browse → Local Source → ${chapter.mangaTitle}",
                    Toast.LENGTH_LONG
                ).show()
                refreshChapters()
            } else {
                binding.textBridgeStatus.text = "Failed to process ${chapter.chapterName}"
                Toast.makeText(this@MihonBridgeActivity, "Could not translate chapter.", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onDestroy() {
        ocrEngine.close()
        translationManager.close()
        super.onDestroy()
    }

    private class ChapterAdapter(
        private val onClick: (MihonDownloadedChapter) -> Unit
    ) : RecyclerView.Adapter<ChapterAdapter.Holder>() {

        private var items: List<MihonDownloadedChapter> = emptyList()
        private var buttonsEnabled = true

        fun submitList(newItems: List<MihonDownloadedChapter>) {
            items = newItems
            notifyDataSetChanged()
        }

        fun setEnabled(enabled: Boolean) {
            buttonsEnabled = enabled
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_mihon_chapter, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.title.text = item.mangaTitle
            holder.chapter.text = item.chapterName
            holder.source.text = buildString {
                append(item.sourceName)
                if (item.alreadyInLocal) append("  •  ✓ In Mihon Local")
            }
            holder.button.isEnabled = buttonsEnabled
            holder.button.text = if (item.alreadyInLocal) "Re-Translate" else "To Mihon"
            holder.button.setOnClickListener { onClick(item) }
        }

        class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.textMangaTitle)
            val chapter: TextView = v.findViewById(R.id.textChapterName)
            val source: TextView = v.findViewById(R.id.textSourceBadge)
            val button: MaterialButton = v.findViewById(R.id.btnTranslateChapter)
        }
    }
}
