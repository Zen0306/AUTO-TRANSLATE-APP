# MangaLens Auto-Translate (Android) — v1.5.0

A lightweight, fast, and accurate **Android screen auto-translation, Mihon Companion Bridge, and raw manga redraw/typesetting app** purpose-built for reading **manga, manhwa, and manhua** on **phones and tablets**.

## What's New in v1.5.0
- **Direct Mihon Chapters Bridge (`MihonBridgeActivity`)**: Link your Mihon storage folder once → browse all raw chapters downloaded inside Mihon → tap **To Mihon** to run full-resolution OCR, speech-bubble cleaning/inpainting, and comic typesetting, and drop the finished `.cbz` (with cover art!) straight into **`Mihon/local/<Manga Title>/`** for native Mihon Local Source reading!
- **Mihon Share-to-Translate**: Tap **Share** on any page inside Mihon's reader → select **MangaLens: Redraw & Translate** for instant full-resolution cleaning, redrawing & translation.
- **Reader-First UX Overhaul**: Replaced the cluttered settings wall with quick 1-tap language chips (`JP Manga` / `KR Manhwa` / `ZH Manhua`), a 1-tap **Start & Open Mihon** button, clear cards for **Mihon Chapters Bridge** and **Raw Redraw Studio**, collapsible **Customize & Advanced Settings**, and crisp vector icons on the floating pill.

## Earlier in v1.4.0
- **Raw Manga Upload, Redraw & Embed Studio**: Upload single/batch raw images (`PNG`/`JPG`/`WebP`) or a full **`.cbz`/`.zip` chapter** -> full-resolution OCR -> automatic **speech-bubble flood-fill cleaning** (preserving crisp comic outlines & tails) + **edge-propagating artwork inpainting** for floating text -> permanent comic typesetting -> pinch-to-zoom preview with **Raw vs Redrawn** toggle & **tap-any-bubble editor** -> export to Gallery (`Pictures/MangaLens/`) or a ready-to-read translated **`.cbz`**!
- **Real Speech-Bubble Contour Detection (`SpeechBubbleLocator`)**: Live overlays now locate the actual interior of white and dark speech bubbles so text sits dead-center inside bubbles without overflowing onto borders or artwork, plus **collision avoidance** so adjacent tiny bubbles never overlap.
- **2× Small-Text Kanji Boost + 3-Tile Ultra-Tall Scanning + Region-Snip (`BOX`)**: Automatically re-scans tiny bubbles at 2× zoom with boosted ink contrast, splits ultra-tall phones/webtoons into 3 overlapping tiles, and adds a **`BOX`** drag-to-snip button on the floating pill for 2.4× zoomed translation of any tiny corner note.
- **Manga Lettering Upgrades**: Multiple comic fonts (**Balsamiq Comic**, **Comic Neue Bold**, **Clean Rounded Sans**), optional **ALL-CAPS classic manga lettering**, balanced diamond line-wrapping (`BREAK_STRATEGY_BALANCED`), and **`MangaTextCleaner`** to fix vertical Japanese katakana vowel OCR quirks (`|`/`I`/`1` → `ー`) before translating.

## Earlier in v1.3.0
- **2× Sharper Small-Text Manga OCR**: Added 2-tile overlapping high-resolution scanning in `OcrEngine` so ML Kit's internal detector sees ~2× higher pixel density on small Japanese/Korean manga text and double-page tablet spreads.
- **Pixel-Perfect Bubble Alignment**: Fixed status-bar / camera-cutout / OEM overlay drift using `getLocationOnScreen()` coordinate normalization, plus strict anti-drift cluster bounding & font-size compatibility checks so bubbles stay tightly anchored directly over the original speech bubble.
- **Hand-Lettered Comic Font**: Replaced the corporate sans-serif with bundled **Balsamiq Sans Bold** (`res/font/manga_comic.ttf`, SIL OFL) for a natural manga-lettering look.

## Earlier in v1.2.0
- **Fixed Auto-Translate Triggering Automatically**: Replaced polling with an event-driven `ImageReader.OnImageAvailableListener` + retained frame snapshot, fixing the bug where static pages returned `null` after scroll/page-turn settle. Now auto-translates reliably on every page turn, scroll, pan, and zoom without touching the pill!
- **Razor-Sharp Small Japanese Kanji**: Fixed capture resolution scaling (`1152px` shortest edge / `2400px` longest edge) so 1080p phones capture at full crisp width instead of blurry downscaled images.
- **Much Better Japanese Vertical Writing (`tategaki`)**: Fixed right-to-left column clustering (eliminating bucket-boundary word scrambling), short 1–2 char vertical columns, and right-side-only furigana stripping.
- **Much More Natural Translations Out of the Box**: Added **Fast Online (Free, No API Key)** batched Google Translate as the default engine (with automatic offline ML Kit fallback when offline).

## Earlier in v1.1.0
- **Seamless Pan, Zoom & Page-Turn Experience**: Instant outside-touch wakeup (`FLAG_WATCH_OUTSIDE_TOUCH`), `80 ms` zero-allocation burst detection, smooth `90 ms` fade-out while moving/zooming, `140 ms` fade-in when settled, and 3-second auto-dimming edge pill.
- **Faster Translation Pipeline**: Zero-allocation RGBA `ByteBuffer` probing, reusable `Bitmap` pool, 1080 px OCR downscaling, concurrent color sampling + translation, progressive cache-first rendering, persistent disk LRU cache, and `thinkingBudget = 0` on Gemini 2.5 Flash.
- **Higher Manga Accuracy & UX**: Japanese furigana stripping, stylized SFX filter, tablet landscape double-page spread spine separation, rolling chapter context + character glossary, comic lettering + transparent outlined text mode, and `TXT` tap-to-inspect & copy original text.
- **Lightweight Per-ABI APKs**: Switched to thin Google Play Services ML Kit OCR clients + ABI splits (`arm64-v8a` / `armeabi-v7a`).

---

## Why MangaLens?

- **Automatic Page-Turn & Scroll Detection**: Uses an ultra-fast `16×24` luminance-grid diff (< 0.2 ms per check) that ignores its own overlay bubbles. When you flip a manga page or scroll a webtoon, stale bubbles disappear immediately and new translations appear as soon as the page settles.
- **Manga-First OCR & Speech-Bubble Merger**:
  - Powered by on-device **Google ML Kit Text Recognition v2** (Japanese vertical & horizontal, Korean, Chinese, and Latin).
  - **`MangaBubbleMerger`** clusters adjacent vertical Japanese/Chinese columns (right-to-left) or stacked Korean/Latin lines into unified speech bubbles while filtering stray punctuation and edge page numbers.
- **Seamless Adaptive Speech-Bubble Overlays**:
  - **`BubbleColorSampler`** inspects the perimeter of each bubble to match white manga bubbles and dark narration boxes automatically.
  - **`TranslationOverlayView`** auto-fits translated text with a binary-search `StaticLayout` pass and gently widens ultra-narrow vertical bubbles so horizontal translations stay crisp and readable.
  - Full-screen touch pass-through: swipes, taps, and pinch-to-zoom go straight to your manga reader app (Mihon/Tachiyomi, Webtoon, Kindle, browser, etc.).
- **Built for Phones & Tablets**:
  - Responsive tablet two-column settings dashboard (`layout-sw600dp`).
  - Automatic `MediaProjection` reconfiguration on screen rotation (e.g. landscape double-page spreads on tablets).
  - Unobtrusive, draggable, edge-snapping floating pill + Android **Quick Settings Tile** for 1-tap toggle from inside any reader app.
- **Lightweight & Fast, Yet Accurate**:
  - Pure Kotlin + Android Views + Coroutines (no bloated frameworks), R8 minification & resource shrinking in release builds.
  - Downscales high-DPI/4K screens to OCR-optimal resolution (max 1280px longest edge) and recycles every frame immediately to keep RAM low.
  - **LRU Translation Cache** prevents re-translating when flipping back a page or scrolling slightly.
  - **Hybrid Translation Engines**:
    - **On-Device ML Kit (Default)**: ~30 ms offline translation, zero API keys, free forever (~30 MB per language pack).
    - **Optional Context-Aware API Mode**: Plug in your own **Gemini Flash**, **OpenAI-compatible**, or **DeepL** API key for full-page context-aware manga dialogue translation — with automatic offline fallback if you lose signal.

---

## Architecture Overview

```text
app/src/main/java/com/mangalens/autotranslate/
├── capture/
│   ├── ScreenCaptureManager.kt      # MediaProjection + downscaled ImageReader + rotation handling
│   └── FrameChangeDetector.kt       # 16×24 luminance-grid diff with overlay-rect masking
├── ocr/
│   ├── OcrEngine.kt                 # Single-instance lazy ML Kit Text Recognition v2
│   └── MangaBubbleMerger.kt         # Vertical/horizontal bubble clustering + BubbleColorSampler
├── translate/
│   ├── TranslationCache.kt          # Thread-safe LRU cache with whitespace normalization
│   ├── MlKitOnDeviceTranslator.kt   # Fast offline ML Kit translation & model downloader
│   ├── ApiTranslator.kt             # Zero-dependency batch HTTP client (Gemini / OpenAI / DeepL)
│   └── TranslationManager.kt        # Cache-first orchestrator with offline fallback
├── overlay/
│   ├── TranslationOverlayView.kt    # Adaptive speech-bubble canvas with StaticLayout auto-fit
│   ├── FloatingControllerView.kt    # Edge-snapping translucent manga control pill
│   └── OverlayManager.kt            # WindowManager overlay lifecycle
├── service/
│   ├── AutoTranslateService.kt      # MediaProjection foreground service + settle-debounced loop
│   └── QuickToggleTileService.kt    # Quick Settings Tile for 1-tap launch/stop
└── ui/
    ├── MainActivity.kt              # Phone & tablet Material 3 dashboard
    └── ScreenCapturePermissionActivity.kt
```

---

## Building & Testing

### Requirements
- Android Studio Ladybug+ or CLI with JDK 17+ and Android SDK 35 (`compileSdk = 35`, `minSdk = 26`).

### Build Debug APK & Run Unit Tests
```bash
./gradlew testDebugUnitTest assembleDebug
```
The APK will be generated at:
`app/build/outputs/apk/debug/app-debug.apk`

### Build Shrunk Release APK
```bash
./gradlew assembleRelease
```

---

## Quick Start on Your Phone or Tablet

1. Install the APK and open **MangaLens Auto-Translate**.
2. Tap **Grant Permission** to allow *Display over other apps*.
3. Choose your **Manga / Screen Language** (e.g. `Japanese (Manga)` or `Korean (Manhwa)`) and **Target Language**.
4. *(Recommended)* Tap **Pre-Download Offline Language Pack** so translations work instantly offline.
5. Tap **Start Screen Translation**, approve screen capture, and open your favorite manga reader!
6. Tap the small floating edge pill (`JP` / `KR`) anytime to toggle **AUTO / TAP** mode, scan manually, hide overlays to peek at original art, switch language, or stop.
