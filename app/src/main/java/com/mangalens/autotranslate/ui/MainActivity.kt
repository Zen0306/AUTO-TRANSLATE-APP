package com.mangalens.autotranslate.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.mangalens.autotranslate.R
import com.mangalens.autotranslate.databinding.ActivityMainBinding
import com.mangalens.autotranslate.mihon.MihonStorageBridge
import com.mangalens.autotranslate.model.DialogueTonePreset
import com.mangalens.autotranslate.model.HonorificMode
import com.mangalens.autotranslate.model.MangaFontStyle
import com.mangalens.autotranslate.model.ReadingPreset
import com.mangalens.autotranslate.model.SfxMode
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TargetLanguage
import com.mangalens.autotranslate.model.TranslationEngineType
import com.mangalens.autotranslate.prefs.SettingsRepository
import com.mangalens.autotranslate.redraw.MangaFontProvider
import com.mangalens.autotranslate.service.AutoTranslateService
import com.mangalens.autotranslate.translate.GlossaryProcessor
import com.mangalens.autotranslate.translate.MlKitOnDeviceTranslator
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsRepo: SettingsRepository
    private val modelDownloader = MlKitOnDeviceTranslator()

    private var launchMihonAfterStart = false
    private var advancedExpanded = false

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updatePermissionStatusUi()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        updatePermissionStatusUi()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            AutoTranslateService.start(this, result.resultCode, result.data!!)
            if (launchMihonAfterStart && MihonStorageBridge.launchMihonApp(this)) {
                launchMihonAfterStart = false
            } else {
                launchMihonAfterStart = false
                moveTaskToBack(true)
            }
        } else {
            launchMihonAfterStart = false
            Toast.makeText(this, R.string.toast_capture_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private val importFontLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val ok = MangaFontProvider.importCustomFont(this, uri)
        if (ok) {
            settingsRepo.update { it.copy(mangaFontStyle = MangaFontStyle.CUSTOM) }
            binding.spinnerFontStyle.setSelection(MangaFontStyle.entries.indexOf(MangaFontStyle.CUSTOM))
            updateImportFontButtonText()
            Toast.makeText(this, "Custom comic font imported & active!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Invalid font file. Please pick a .ttf or .otf file.", Toast.LENGTH_LONG).show()
        }
    }

    private val exportGlossaryLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val payload = GlossaryProcessor.exportBackupJson(settingsRepo.current().glossaryText)
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
            }
            Toast.makeText(this, "Glossary exported to JSON!", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Could not export glossary JSON.", Toast.LENGTH_SHORT).show()
        }
    }

    private val importGlossaryLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: return@registerForActivityResult
            val imported = GlossaryProcessor.importBackupJson(raw)
            if (imported != null) {
                binding.editGlossary.setText(imported)
                settingsRepo.update { it.copy(glossaryText = imported) }
                Toast.makeText(this, "Glossary imported!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Unrecognized glossary JSON format.", Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Could not read glossary JSON.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settingsRepo = SettingsRepository(this)

        setupLanguageChipsAndSpinners()
        setupControls()
        observeState()
        updatePermissionStatusUi()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatusUi()
        updateMihonQuickLaunchVisibility()
    }

    override fun onDestroy() {
        modelDownloader.close()
        super.onDestroy()
    }

    private fun setupLanguageChipsAndSpinners() {
        val current = settingsRepo.current()

        // Quick 1-tap source language chips
        val initialChipId = when (current.sourceLanguage) {
            SourceLanguage.JAPANESE -> R.id.chipLangJp
            SourceLanguage.KOREAN -> R.id.chipLangKr
            SourceLanguage.CHINESE -> R.id.chipLangZh
            SourceLanguage.LATIN -> R.id.chipLangLatin
        }
        binding.chipGroupSourceLang.check(initialChipId)
        binding.chipGroupSourceLang.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val selected = when (id) {
                R.id.chipLangJp -> SourceLanguage.JAPANESE
                R.id.chipLangKr -> SourceLanguage.KOREAN
                R.id.chipLangZh -> SourceLanguage.CHINESE
                else -> SourceLanguage.LATIN
            }
            settingsRepo.update { prev ->
                val suggestedPreset = when (selected) {
                    SourceLanguage.JAPANESE, SourceLanguage.CHINESE -> ReadingPreset.MANGA_CLASSIC
                    SourceLanguage.KOREAN -> ReadingPreset.WEBTOON_MANHWA
                    SourceLanguage.LATIN -> ReadingPreset.GENERAL_SCREEN
                }
                prev.copy(sourceLanguage = selected, readingPreset = suggestedPreset)
            }
            binding.spinnerPreset.setSelection(ReadingPreset.entries.indexOf(settingsRepo.current().readingPreset))
        }

        // Target Language
        val targetEntries = TargetLanguage.entries
        binding.spinnerTargetLang.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            targetEntries.map { it.displayName }
        )
        binding.spinnerTargetLang.setSelection(targetEntries.indexOf(current.targetLanguage))
        binding.spinnerTargetLang.onItemSelectedListener = simpleSelectionListener { pos ->
            settingsRepo.update { it.copy(targetLanguage = targetEntries[pos]) }
        }

        // Reading Preset
        val presetEntries = ReadingPreset.entries
        binding.spinnerPreset.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            presetEntries.map { it.displayName }
        )
        binding.spinnerPreset.setSelection(presetEntries.indexOf(current.readingPreset))
        binding.spinnerPreset.onItemSelectedListener = simpleSelectionListener { pos ->
            val preset = presetEntries[pos]
            settingsRepo.update { it.copy(readingPreset = preset) }
            binding.textPresetDescription.text = preset.description
        }
        binding.textPresetDescription.text = current.readingPreset.description

        // Translation Engine
        val engineEntries = TranslationEngineType.entries
        binding.spinnerEngine.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            engineEntries.map { it.displayName }
        )
        binding.spinnerEngine.setSelection(engineEntries.indexOf(current.engineType))
        binding.spinnerEngine.onItemSelectedListener = simpleSelectionListener { pos ->
            val engine = engineEntries[pos]
            settingsRepo.update { it.copy(engineType = engine) }
            updateEngineFieldsVisibility(engine)
        }
        updateEngineFieldsVisibility(current.engineType)

        // SFX Mode
        val sfxEntries = SfxMode.entries
        binding.spinnerSfxMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            sfxEntries.map { it.displayName }
        )
        binding.spinnerSfxMode.setSelection(sfxEntries.indexOf(current.sfxMode))
        binding.spinnerSfxMode.onItemSelectedListener = simpleSelectionListener { pos ->
            val mode = sfxEntries[pos]
            settingsRepo.update { it.copy(sfxMode = mode, filterSfx = mode == SfxMode.SKIP) }
        }

        // Dialogue Tone Preset
        val toneEntries = DialogueTonePreset.entries
        binding.spinnerTonePreset.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            toneEntries.map { it.displayName }
        )
        binding.spinnerTonePreset.setSelection(toneEntries.indexOf(current.tonePreset))
        binding.spinnerTonePreset.onItemSelectedListener = simpleSelectionListener { pos ->
            settingsRepo.update { it.copy(tonePreset = toneEntries[pos]) }
        }

        // Honorific Mode
        val honorificEntries = HonorificMode.entries
        binding.spinnerHonorificMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            honorificEntries.map { it.displayName }
        )
        binding.spinnerHonorificMode.setSelection(honorificEntries.indexOf(current.honorificMode))
        binding.spinnerHonorificMode.onItemSelectedListener = simpleSelectionListener { pos ->
            settingsRepo.update { it.copy(honorificMode = honorificEntries[pos]) }
        }

        // Comic Font Style
        val fontEntries = MangaFontStyle.entries
        binding.spinnerFontStyle.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            fontEntries.map { it.displayName }
        )
        binding.spinnerFontStyle.setSelection(fontEntries.indexOf(current.mangaFontStyle))
        binding.spinnerFontStyle.onItemSelectedListener = simpleSelectionListener { pos ->
            settingsRepo.update { it.copy(mangaFontStyle = fontEntries[pos]) }
        }
    }

    private fun setupControls() {
        val current = settingsRepo.current()

        binding.btnStartStop.setOnClickListener {
            if (AutoTranslateService.isRunning.value) {
                AutoTranslateService.stop(this)
            } else {
                launchMihonAfterStart = false
                requestPermissionsAndStart()
            }
        }

        binding.btnStartAndOpenMihon.setOnClickListener {
            if (AutoTranslateService.isRunning.value) {
                MihonStorageBridge.launchMihonApp(this)
            } else {
                launchMihonAfterStart = true
                requestPermissionsAndStart()
            }
        }
        updateMihonQuickLaunchVisibility()

        binding.cardMihonBridge.setOnClickListener {
            startActivity(Intent(this, MihonBridgeActivity::class.java))
        }

        binding.cardRawStudio.setOnClickListener {
            startActivity(Intent(this, RawStudioActivity::class.java))
        }

        binding.btnToggleAdvanced.setOnClickListener {
            advancedExpanded = !advancedExpanded
            binding.layoutAdvancedSettings.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
            binding.btnToggleAdvanced.text = getString(
                if (advancedExpanded) R.string.section_advanced_expanded else R.string.section_advanced_collapsed
            )
        }

        binding.btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
        }

        binding.btnDownloadOfflinePack.setOnClickListener {
            downloadCurrentOfflinePack()
        }

        // 1-Tap Cloud & Local LAN Provider Presets
        binding.chipPresetOpenRouter.setOnClickListener {
            applyProviderPreset(
                engine = TranslationEngineType.OPENAI_COMPATIBLE,
                baseUrl = "https://openrouter.ai/api/v1",
                model = "google/gemini-2.0-flash-001",
                toast = "OpenRouter preset applied — paste your OpenRouter API key"
            )
        }
        binding.chipPresetGroq.setOnClickListener {
            applyProviderPreset(
                engine = TranslationEngineType.OPENAI_COMPATIBLE,
                baseUrl = "https://api.groq.com/openai/v1",
                model = "llama-3.3-70b-versatile",
                toast = "Groq preset applied — paste your Groq API key"
            )
        }
        binding.chipPresetDeepSeek.setOnClickListener {
            applyProviderPreset(
                engine = TranslationEngineType.OPENAI_COMPATIBLE,
                baseUrl = "https://api.deepseek.com/v1",
                model = "deepseek-chat",
                toast = "DeepSeek preset applied — paste your DeepSeek API key"
            )
        }
        binding.chipPresetOllama.setOnClickListener {
            applyProviderPreset(
                engine = TranslationEngineType.LOCAL_OLLAMA,
                baseUrl = "http://192.168.1.100:11434/v1",
                model = "qwen2.5:7b-instruct",
                toast = "Ollama LAN preset applied — edit PC IP if needed (no key needed)"
            )
        }
        binding.chipPresetLmStudio.setOnClickListener {
            applyProviderPreset(
                engine = TranslationEngineType.LOCAL_OLLAMA,
                baseUrl = "http://192.168.1.100:1234/v1",
                model = "local-model",
                toast = "LM Studio LAN preset applied — edit PC IP if needed (no key needed)"
            )
        }
        binding.chipPresetSugoi.setOnClickListener {
            applyProviderPreset(
                engine = TranslationEngineType.LOCAL_OLLAMA,
                baseUrl = "http://192.168.1.100:14366/v1",
                model = "sugoi-v4",
                toast = "Sugoi / Kotoba LAN preset applied (no key needed)"
            )
        }
        binding.chipPresetDeepLx.setOnClickListener {
            applyProviderPreset(
                engine = TranslationEngineType.DEEPL_API,
                baseUrl = "http://192.168.1.100:1188/translate",
                model = "",
                toast = "DeepLX LAN preset applied — leave API key blank for free local LAN"
            )
        }

        // Glossary JSON Export / Import
        binding.btnExportGlossary.setOnClickListener {
            exportGlossaryLauncher.launch("mangalens_glossary.json")
        }
        binding.btnImportGlossary.setOnClickListener {
            importGlossaryLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }

        // Custom Font Picker
        updateImportFontButtonText()
        binding.btnImportFont.setOnClickListener {
            importFontLauncher.launch(arrayOf("font/ttf", "font/otf", "application/octet-stream", "*/*"))
        }

        binding.switchAutoTranslate.isChecked = current.autoTranslateEnabled
        binding.switchAutoTranslate.setOnCheckedChangeListener { _, checked ->
            settingsRepo.update { it.copy(autoTranslateEnabled = checked) }
        }

        binding.switchAdaptiveColors.isChecked = current.adaptiveBubbleColors
        binding.switchAdaptiveColors.setOnCheckedChangeListener { _, checked ->
            settingsRepo.update { it.copy(adaptiveBubbleColors = checked) }
        }

        binding.switchFilterFurigana.isChecked = current.filterFurigana
        binding.switchFilterFurigana.setOnCheckedChangeListener { _, checked ->
            settingsRepo.update { it.copy(filterFurigana = checked) }
        }

        binding.switchFilterSfx.isChecked = current.filterSfx
        binding.switchFilterSfx.setOnCheckedChangeListener { _, checked ->
            settingsRepo.update { it.copy(filterSfx = checked) }
        }

        binding.switchSmallTextBoost.isChecked = current.smallTextBoost
        binding.switchSmallTextBoost.setOnCheckedChangeListener { _, checked ->
            settingsRepo.update { it.copy(smallTextBoost = checked) }
        }

        binding.switchAllCaps.isChecked = current.allCapsMangaText
        binding.switchAllCaps.setOnCheckedChangeListener { _, checked ->
            settingsRepo.update { it.copy(allCapsMangaText = checked) }
        }

        binding.switchOutlinedMode.isChecked = current.outlinedTextMode
        binding.switchOutlinedMode.setOnCheckedChangeListener { _, checked ->
            settingsRepo.update { it.copy(outlinedTextMode = checked) }
        }

        binding.switchVisionMode.isChecked = current.visionMode
        binding.switchVisionMode.setOnCheckedChangeListener { _, checked ->
            settingsRepo.update { it.copy(visionMode = checked) }
            binding.switchHybridVision.visibility = if (checked) View.VISIBLE else View.GONE
        }

        binding.switchHybridVision.isChecked = current.hybridVision
        binding.switchHybridVision.setOnCheckedChangeListener { _, checked ->
            settingsRepo.update { it.copy(hybridVision = checked) }
        }

        binding.switchWebpExport.isChecked = current.webpExport
        binding.switchWebpExport.setOnCheckedChangeListener { _, checked ->
            settingsRepo.update { it.copy(webpExport = checked) }
        }

        binding.sliderOpacity.value = current.overlayOpacityPercent.coerceIn(50, 100).toFloat()
        binding.textOpacityValue.text = "${current.overlayOpacityPercent}%"
        binding.sliderOpacity.addOnChangeListener { _, value, _ ->
            val pct = value.toInt()
            binding.textOpacityValue.text = "$pct%"
            settingsRepo.update { it.copy(overlayOpacityPercent = pct) }
        }

        binding.sliderFontScale.value = current.fontScalePercent.coerceIn(80, 140).toFloat()
        binding.textFontScaleValue.text = "${current.fontScalePercent}%"
        binding.sliderFontScale.addOnChangeListener { _, value, _ ->
            val pct = value.toInt()
            binding.textFontScaleValue.text = "$pct%"
            settingsRepo.update { it.copy(fontScalePercent = pct) }
        }

        binding.editApiKey.setText(current.apiKey)
        binding.editApiKey.doAfterTextChanged { editable ->
            settingsRepo.update { it.copy(apiKey = editable?.toString()?.trim().orEmpty()) }
        }

        binding.editApiModel.setText(current.apiModel)
        binding.editApiModel.doAfterTextChanged { editable ->
            settingsRepo.update { it.copy(apiModel = editable?.toString()?.trim().orEmpty()) }
        }

        binding.editApiBaseUrl.setText(current.apiBaseUrl)
        binding.editApiBaseUrl.doAfterTextChanged { editable ->
            settingsRepo.update { it.copy(apiBaseUrl = editable?.toString()?.trim().orEmpty()) }
        }

        binding.editGlossary.setText(current.glossaryText)
        binding.editGlossary.doAfterTextChanged { editable ->
            settingsRepo.update { it.copy(glossaryText = editable?.toString()?.trim().orEmpty()) }
        }
    }

    private fun applyProviderPreset(
        engine: TranslationEngineType,
        baseUrl: String,
        model: String,
        toast: String
    ) {
        binding.spinnerEngine.setSelection(TranslationEngineType.entries.indexOf(engine))
        binding.editApiBaseUrl.setText(baseUrl)
        binding.editApiModel.setText(model)
        settingsRepo.update {
            it.copy(
                engineType = engine,
                apiBaseUrl = baseUrl,
                apiModel = model
            )
        }
        updateEngineFieldsVisibility(engine)
        Toast.makeText(this, toast, Toast.LENGTH_SHORT).show()
    }

    private fun updateImportFontButtonText() {
        binding.btnImportFont.text = if (MangaFontProvider.hasCustomFont(this)) {
            "Replace Custom Font (.ttf / .otf ✓)"
        } else {
            getString(R.string.btn_import_font)
        }
    }

    private fun updateMihonQuickLaunchVisibility() {
        val hasMihon = MihonStorageBridge.findInstalledMihonPackage(this) != null
        binding.btnStartAndOpenMihon.visibility = if (hasMihon) View.VISIBLE else View.GONE
    }

    private fun observeState() {
        lifecycleScope.launch {
            AutoTranslateService.isRunning.collectLatest { running ->
                binding.btnStartStop.text = getString(
                    if (running) R.string.btn_stop_translate else R.string.btn_start_translate
                )
                binding.textStatusBadge.text = getString(
                    if (running) R.string.status_running else R.string.status_ready
                )
                binding.textStatusBadge.setBackgroundResource(
                    if (running) R.drawable.bg_badge_active else R.drawable.bg_badge_idle
                )
            }
        }
    }

    private fun updateEngineFieldsVisibility(engine: TranslationEngineType) {
        binding.textEngineSummary.text = engine.summary
        val showApiPanel = engine != TranslationEngineType.ON_DEVICE_MLKIT &&
            engine != TranslationEngineType.FREE_ONLINE_GOOGLE
        binding.layoutApiSettings.visibility = if (showApiPanel) View.VISIBLE else View.GONE

        binding.layoutApiKeyInput.visibility =
            if (engine == TranslationEngineType.LOCAL_OLLAMA) View.GONE else View.VISIBLE

        binding.layoutBaseUrl.visibility =
            if (engine == TranslationEngineType.OPENAI_COMPATIBLE ||
                engine == TranslationEngineType.LOCAL_OLLAMA ||
                engine == TranslationEngineType.DEEPL_API
            ) {
                View.VISIBLE
            } else {
                View.GONE
            }

        binding.layoutModelName.visibility =
            if (engine == TranslationEngineType.GEMINI_API ||
                engine == TranslationEngineType.OPENAI_COMPATIBLE ||
                engine == TranslationEngineType.LOCAL_OLLAMA
            ) {
                View.VISIBLE
            } else {
                View.GONE
            }

        binding.switchVisionMode.visibility = if (engine.supportsVision) View.VISIBLE else View.GONE
        binding.switchHybridVision.visibility =
            if (engine.supportsVision && settingsRepo.current().visionMode) View.VISIBLE else View.GONE
    }

    private fun updatePermissionStatusUi() {
        val hasOverlay = Settings.canDrawOverlays(this)
        binding.cardOverlayPermission.visibility = if (hasOverlay) View.GONE else View.VISIBLE
    }

    private fun requestPermissionsAndStart() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.toast_grant_overlay_first, Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun downloadCurrentOfflinePack() {
        val s = settingsRepo.current()
        binding.btnDownloadOfflinePack.isEnabled = false
        binding.btnDownloadOfflinePack.text = getString(R.string.btn_downloading_pack)

        lifecycleScope.launch {
            try {
                modelDownloader.ensureModelReady(s.sourceLanguage, s.targetLanguage, requireWifi = false)
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_pack_ready, s.sourceLanguage.shortBadge, s.targetLanguage.shortBadge),
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_pack_failed, e.localizedMessage ?: "Network error"),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                binding.btnDownloadOfflinePack.isEnabled = true
                binding.btnDownloadOfflinePack.text = getString(R.string.btn_download_offline_pack)
            }
        }
    }

    private fun simpleSelectionListener(onSelect: (Int) -> Unit) =
        object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                onSelect(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
}
