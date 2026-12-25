# AGENTS.md

## Project

- Single-module Android app (`:app`): Kotlin + Jetpack Compose + Material 3 (Coroutines/Flow, one ViewModel per screen). Package/applicationId: `io.github.danivi.yanistickers`.
- **Core goal & constraints:** Personal, sideloaded Android app (no Play Store, no iOS, no web) to create, store, export/import, and add static and animated sticker packs (including optional sound stickers, now officially supported by WhatsApp) to WhatsApp. Core functionality must work 100% offline with no backend server, no Room/SQLite, and no `ffmpeg-kit` (network is only used optionally for in-app self-updates via GitHub Releases). Never commit or delete `.personal/` (gitignored personal notes/assets).
- **Conventions:**
  - Keep code simple: no unnecessary dependencies.
  - Write code comments, UI copy, and commit messages in Spanish (code identifiers/symbols remain in English).
  - Never use angular quotes (`«` and `»`) in UI copy: the `Vanilla Caramel` font does not support them; always use double quotes (`"..."`) instead. They can be used anywhere else (code comments, commit messages, etc.).
  - Declare all dependencies/plugins in `gradle/libs.versions.toml` and reference them via `alias(...)`/`libs.*`. Repository declarations are locked in `settings.gradle.kts` (`FAIL_ON_PROJECT_REPOS`); do not add `repositories {}` to module build files.

## Current State

- **Status:** App funcional con soporte de stickers estáticos, animados y con sonido opcional (`.opus`), subida a GitHub (`https://github.com/D4nivi/YaniStickers`). `.\gradlew.bat assembleDebug test lint assembleRelease` pasa sin errores ni warnings.
- **Implemented modules:**
  - `data/`: organizado en 5 subpaquetes por responsabilidad:
    - `data/pack/`: `PackModels` (`StickerItem.name`, `StickerItem.soundFile`, `StickerPack.usesDefaultTray`), `PackJsonParser` (parse/serialize JSON, safe IDs/filenames/sound `.opus` names, grapheme emoji splitting & emoji-only validation), `LocalPackStore` (atomic `pack.json` CRUD, `imageDataVersion` bump on every edit, `addSticker` with optional `.opus` sound and auto-tray replacement on first sticker when `usesDefaultTray = true`, `replaceSticker` preserving existing sound in edit mode, `updateTrayIcon`, `installImportedPack` for backup conflicts, orphan `.webp`/`.opus` cleanup, canonical path checks), `SeedPackInstaller`, `DefaultTrayGenerator`.
    - `data/backup/`: `BackupModels` & `PackBackupManager` (`.zip` export/import with `manifest.json`, `.webp` + `.opus` assets, zip-slip guard, staging & `REPLACE`/`DUPLICATE_NEW_ID`/`SKIP`).
    - `data/image/`: `StaticStickerEncoder` (`ImageDecoder` + `512×512`/`96×96` transparent framing + `WEBP_LOSSLESS`/`WEBP_LOSSY`), `StickerFramingSnap`.
    - `data/animated/`: `AnimatedFrameExtractor` (with `hasAudioTrack` probe on videos), `AnimatedStickerEncoder` (`minimizeSize = true` in both search and final profiles, 4-stage adaptive fitting with soft `384`/`320` internal band-limiting before low FPS or last-resort proportional duration trim, final-pass quality budget recovery, plus `AnimatedPreparedSession` and fixed-schedule manual FPS/quality/resolution re-encoding up to `24` FPS), `FrameSamplingPlanner` (fractional target-timestamp FPS subsampling), `GifMetadataParser`, `HardwareVideoFrameExtractor`, `NativeWebpCodec` (tuned `libwebp` `sns_strength`/`filter_strength`/`autofilter`/`preprocessing`/`alpha_filtering`, `kmin`/`kmax = 0`, and native `WebPPictureRescale` band-limiting).
    - `data/audio/`: `AudioTrackExtractor` (`MediaExtractor` + `MediaCodec` decoder with dynamic HE-AAC sample-rate handling), `PcmAudioProcessor` (mono downmix, proportional speed resampling to 48 kHz, trim, fade-out, loudness normalization), `StickerAudioEncoder` (passthrough for valid `.opus` + adaptive bitrate fallback `≤ 256 KB`), `NativeOpusEncoder`.
  - `update/`: `AppVersionComparator`, `GitHubUpdateClient` (queries `D4nivi/YaniStickers` `/releases/latest` via `HttpURLConnection`, streams `.apk` to `cacheDir/updates/` with ZIP header verification), and `ApkInstaller` (`canRequestPackageInstalls()` + `FileProvider` install intent).
  - `cpp/`: `CMakeLists.txt`, `animated_webp_jni.cpp`, `opus_ogg_jni.cpp` (self-contained RFC 7845 Ogg page writer + CRC-32), and vendored `third_party/` (`libwebp` `WebPAnimEncoder`/`WebPAnimDecoder` and slimmed `libopus 1.5.2` without `dnn/`/`tests/`/`doc/`, compiled statically for `arm64-v8a` with `-O3`).
  - `whatsapp/`: `WhatsAppContract` (includes `sticker_sound_file_name`), `StickerContentProvider` (serves `metadata`, `metadata/*`, `stickers/*`, `stickers_asset/*/*` with `audio/ogg` for `.opus` from `filesDir/packs/`), and `WhatsAppBridge` (`ENABLE_STICKER_PACK` + `WhitelistCheck` for `com.whatsapp` and `com.whatsapp.w4b`).
  - `validation/`: `ImageContainerInspector` (pure-Kotlin RIFF/WebP + PNG header parser), `OggOpusInspector` (pure-Kotlin Ogg Opus parser checking `OggS`/`OpusHead`, CRC-32, gap-free `granule_position` and exact 48 kHz duration), and `PackValidator` / `ValidationModels` (enforces verified WhatsApp limits including all-or-nothing sound validation).
  - `ui/`:
    - `PackListScreen` / `PackListViewModel` / `AboutUpdateDialog`: pack sorting (name/createdAt asc/desc), 5-sticker preview strip per card, 3-dot menu (Editar, Duplicar, Exportar `.zip`, Borrar), `AddToWhatsAppButton`, empty state & `gatitas.jpg` footer (with `miau.mp3`), header `AboutHeaderButton` with red update badge, "Acerca de" dialog with GitHub repo link and in-app updater.
    - `PackEditorScreen` / `PackEditorViewModel`: metadata editing, custom tray launcher, list / 3-column grid toggle, optimistic scroll-safe reordering, sound badge indicator on stickers with audio, grid detail dialog (`StickerDetailDialog`) with audio playback preview, "Usar como icono" / "Poner como icono del pack", sticker framing & metadata edit entry points.
    - `StaticStickerCreatorScreen` / `StaticStickerCreatorViewModel`: Photo Picker, `FIT`/`CROP`/pan/zoom/90°-rotate canvas with snap guide lines, collapsible "Audio" card above "Avanzado" (creation mode only), collapsible "Avanzado" (in-app name, emoji-only picker, accessibility), edit mode & custom tray mode.
    - `AnimatedStickerCreatorScreen` / `AnimatedStickerCreatorViewModel`: two-step flow (`SOURCE_EDIT` → `OUTPUT_ADJUSTMENT`). Step 1: Video Picker & Document Picker (`.webp`/`.gif`/`.mp4`), live framing preview (`TextureView`/`MediaPlayer` for video, muted by default unless video audio is enabled, with trim `RangeSlider` & speed control; Coil for GIF/WebP), collapsible "Audio" card above "Avanzado" (creation mode only: toggle video audio or pick external audio file with trim warnings), passthrough without recompression for already-valid animated WebPs & `.opus`, edit mode. Step 2 ("Ajustar salida"): live preview of the encoded WebP result with size/FPS/resolution/duration readout, manual FPS (up to `24` FPS), quality, and internal resolution (`AUTO`/`512`/`384`/`320`) controls plus "Restablecer automático", adaptive fitting (`≤ 500 KB`, `≤ 10 s`) with Snackbar notice if duration trimming was unavoidable.
    - `BackupScreen` / `BackupViewModel`: SAF export all/single `.zip` (`ACTION_CREATE_DOCUMENT`), SAF import (`ACTION_OPEN_DOCUMENT`) with conflict resolution UI.
    - `WhatsAppActionHelper`, `StickerCreatorSharedUi` (includes `StickerAudioCard`), `AppScreen`, `ui/theme/` (forced light theme on `#FFFFFF`, medium blue `#2B76D2` buttons, WhatsApp green `#20B858` button with left-aligned logo, vibrant red `#E52432` destructive actions, `Vanilla Caramel` font in `res/font/vanilla_caramel.otf` with `•` metadata separator).
  - **Unit tests (`app/src/test/java/...`):** `data/animated/` (`AnimatedStickerEncoderTest`, `FrameSamplingPlannerTest`, `GifMetadataParserTest`), `data/audio/` (`PcmAudioProcessorTest`, `StickerAudioEncoderTest`), `data/backup/` (`PackBackupManagerTest`), `data/image/` (`StaticStickerEncoderTest`, `StickerFramingSnapTest`), `data/pack/` (`LocalPackStoreTest`), `update/` (`AppVersionComparatorTest`, `GitHubUpdateClientTest`), `validation/` (`ImageContainerInspectorTest`, `OggOpusInspectorTest`, `PackValidatorTest`, `TestOpusBuilders`), `whatsapp/` (`WhatsAppContractTest`).
- **UI/UX conventions:**
  - Validation is **transparent**: no "Válido" badges or dedicated Validation screen; only show concise inline error(s) when invalid and keep "Añadir a WhatsApp" disabled.
  - Adding the first sticker to a pack with the default letter icon (`usesDefaultTray = true`) automatically promotes that sticker (frame 0 if animated) to the `96×96` tray icon.

## Architecture & Data Model

- **Storage layout** under `filesDir/packs/<packId>/`:
  - `pack.json`: `{ schemaVersion: 1, identifier, name, publisher, animated, imageDataVersion, trayImageFile, usesDefaultTray, stickers: [{ file, emojis, accessibilityText?, name?, soundFile? }], createdAt, updatedAt, avoidCache? }`
  - `tray.webp` (or `.png`): static tray icon (`96×96` recommended; WhatsApp accepts `24..512` px, `≤ 50 KB`)
  - `stickers/<stickerId>.webp` and optional `stickers/<soundId>.opus`: sticker and sound files (filenames without spaces or special characters)
- **Pack rules & verified `WhatsApp/stickers` contract (`StickerPackValidator.java`):**
  - `identifier` is permanent/stable (`^[A-Za-z0-9._-]+$`, no `..`, `≤ 128` chars).
  - Increment `imageDataVersion` on every pack edit so WhatsApp refreshes its cache.
  - A pack is **either all static or all animated** (`animated` boolean); never mix in the same pack. A pack can mix stickers with and without sound.
  - Exact validated limits: `3–30` stickers/pack, `1–3` emojis/sticker, `name`/`publisher`/`identifier` `1–128` chars, `accessibilityText` `≤ 125` (static) or `≤ 255` (animated) chars, `512×512` WebP, static `≤ 100 KB` (`1` frame), animated `≤ 500 KB` (`> 1` frame, `≤ 10000 ms`, `≥ 8 ms`/frame), optional `.opus` sound `≤ 256 KB` (`OggS`/`OpusHead`, `> 0 ms` and `≤ 10000 ms`, gap-free Ogg `granule_position`, all-or-nothing validation).
- **WhatsApp Integration:**
  - `ContentProvider` with authority `${applicationId}.stickercontentprovider`, `android:exported="true"`, `android:readPermission="com.whatsapp.sticker.READ"`.
  - Serves `metadata`, `metadata/<packId>`, `stickers/<packId>` (including optional `sticker_sound_file_name`), and `stickers_asset/<packId>/<file>` (`image/webp`, `image/png`, `audio/ogg`) via `openAssetFile`; Manifest `<queries>` and `ENABLE_STICKER_PACK` target `com.whatsapp` and `com.whatsapp.w4b`.

## Toolchain & Commands

- Windows project. Use the wrapper: `.\gradlew.bat ...` (Gradle 9.6.0). JDK 21 installed; Java source/target 11.
- AGP 9.4.1 with built-in Kotlin 2.2.10 (`kotlin-compose` only; do not add `org.jetbrains.kotlin.android`).
- `compileSdk`/`targetSdk` 37, `minSdk` 30, Compose BOM 2026.02.01, NDK/CMake (`arm64-v8a`), Coil 3 (`coil-compose`, `coil-gif`), `org-json` (`testImplementation` only).
- Build debug APK: `.\gradlew.bat assembleDebug`
- All unit tests: `.\gradlew.bat test`
- Single unit test: `.\gradlew.bat :app:testDebugUnitTest --tests "io.github.danivi.yanistickers.validation.PackValidatorTest"`
- Instrumented tests: `.\gradlew.bat connectedAndroidTest`
- Lint: `.\gradlew.bat lint`
- Install on connected device: `.\gradlew.bat installDebug`
- No formatter/linter plugins (ktlint, detekt) configured. CI release workflow lives at `.github/workflows/release.yml` (triggers on `v*` tags or `workflow_dispatch`).

## Release / Signing

- `app/build.gradle.kts` configures release signing from env vars (`SIGNING_KEYSTORE_PATH`, `SIGNING_KEYSTORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`) and allows overriding `versionName`/`versionCode` via `appVersionName`/`appVersionCode` Gradle properties or `APP_VERSION_NAME`/`APP_VERSION_CODE` env vars (defaults: `1.0.4` / `10004`). Without signing env vars, `assembleRelease` produces an unsigned APK.
- GitHub Actions uses secrets `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`.
- R8 optimization and resource shrinking are enabled for release in `app/build.gradle.kts`.
- Keep rules belong in `app/src/main/keepRules/*.keep` (AGP 9 layout), not `proguard-rules.pro`.
- Keystores are gitignored; keep one stable signing key forever so in-app updates do not lose local data.

## Layout

- App code: `app/src/main/java/io/github/danivi/yanistickers/` (`data/{pack,backup,image,animated,audio}/`, `update/`, `validation/`, `whatsapp/`, `ui/`)
- Native code: `app/src/main/cpp/` (`CMakeLists.txt`, `animated_webp_jni.cpp`, `opus_ogg_jni.cpp`, `third_party/{libwebp,libopus}/`)
- CI workflows: `.github/workflows/ci.yml`, `.github/workflows/release.yml`
- Unit tests: `app/src/test/java/...`; instrumented tests: `app/src/androidTest/java/...`
