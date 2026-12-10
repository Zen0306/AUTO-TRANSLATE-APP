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
import com.mangalens.autotranslate.model.MangaFontStyle
import com.mangalens.autotranslate.model.ReadingPreset
import com.mangalens.autotranslate.model.SourceLanguage
import com.mangalens.autotranslate.model.TargetLanguage
import com.mangalens.autotranslate.model.TranslationEngineType
import com.mangalens.autotranslate.prefs.SettingsRepository
import com.mangalens.autotranslate.service.AutoTranslateService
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
        val needsApi = engine != TranslationEngineType.ON_DEVICE_MLKIT &&
            engine != TranslationEngineType.FREE_ONLINE_GOOGLE
        binding.layoutApiSettings.visibility = if (needsApi) View.VISIBLE else View.GONE
        binding.layoutBaseUrl.visibility =
            if (engine == TranslationEngineType.OPENAI_COMPATIBLE || engine == TranslationEngineType.DEEPL_API) {
                View.VISIBLE
            } else {
                View.GONE
            }
        binding.layoutModelName.visibility =
            if (engine == TranslationEngineType.GEMINI_API || engine == TranslationEngineType.OPENAI_COMPATIBLE) {
                View.VISIBLE
            } else {
                View.GONE
            }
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
