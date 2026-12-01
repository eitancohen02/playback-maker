# Playback Maker

Turns a YouTube link into a no-vocal playback (instrumental). Three parts share one repo and one
GitHub release per `v*` tag:

| Part | Where | Separation model |
|---|---|---|
| Desktop CLI + Tkinter GUI | `playback.py`, `gui.py` (Python, uv) | audio-separator; presets fast (MDX-Net) / balanced, best (BS-RoFormer) |
| Windows app | PyInstaller build of the above (`playback_maker.spec`, `build_windows.ps1`) | same |
| Android app | `android/` (Kotlin, Jetpack Compose) | `UVR-MDX-NET-Inst_HQ_4.onnx` only (= desktop `-q fast`) |

## Desktop
- `playback.make_playback()` is the whole pipeline; the CLI (`main()`) and `gui.py` both call it. No args -> GUI.
- `uv run playback.py URL -q fast` is the quickest end-to-end check. Models cache in `playback.model_dir()`.
- Transpose (both apps): ffmpeg `rubberband=pitch=2^(n/12):pitchq=quality:channels=together`, range -6..+6.
  Every bundled ffmpeg has librubberband (static_ffmpeg, gyan.dev essentials, youtubedl-android). Files are named
  `Title (Playback) (-2).ext`; `split_key_suffix()`/`splitKeySuffix()` parse it, and re-transposing a file starts
  from its original-key sibling when present. A local file instead of a URL in the CLI = transpose only.
- When frozen (PyInstaller), `ensure_ffmpeg()` puts the bundled `_internal/bin` (ffmpeg, ffprobe, deno) on PATH.
  yt-dlp needs deno (a JS runtime) for YouTube.
- PyInstaller gotcha: torchvision's compiled ops (`_C_stable.so`) are missed by the stock hook, hence
  `collect_all("torchvision")` in the spec. The Windows app can't be built in WSL; CI builds it.

## Android (`android/`)
- `separator/`: pure-Kotlin JVM module, a port of audio-separator's `MDXSeparator` (non-denoise ONNX path):
  `Stft.kt` (matches torch.stft/istft, center=True, reflect pad, periodic Hann), `MdxSeparator.kt`
  (chunking, Hann overlap-add, normalization/`* peak` quirks kept for identical loudness),
  `OnnxSpectrogramModel.kt`. Model params: nFft 5120, hop 1024, dimF 2560, dimT 256, compensate 1.019.
- Parity tests: `./gradlew :separator:test` compares against reference data in
  `separator/src/test/resources/golden/`, produced by `uv run tools/make_mdx_golden.py`. Full demix matches at
  ~120 dB SNR. Model-dependent tests need the `.onnx` (default `~/.cache/playback-maker/models/`, or `MDX_MODEL`)
  and skip without it (as in CI). Gotcha: audio-separator windows each chunk's output in place, so
  the golden script must copy it before demix() continues.
- `app/`: `PlaybackWorker` (WorkManager foreground work + notification) runs model download (`ModelManager`,
  SHA-256 checked), yt-dlp download (`Downloader`, self-updates yt-dlp daily), ffmpeg decode/encode
  (`Audio.kt`, via `Tools.ffmpeg`), separation, and saving to `Music/Playback Maker` (`MediaSaver`).
  YouTube's Share menu targets `MainActivity`. The worker has a second mode (`KEY_SOURCE_URI`) that only
  transposes a library file. UI: Make / Library tabs; `Library.kt` lists `Music/Playback Maker` via MediaStore
  (own files need no permission; READ_MEDIA_AUDIO shows ones from before a reinstall), delete via createDeleteRequest.
- youtubedl-android 0.18.1 supplies Python 3.12, yt-dlp, ffmpeg and QuickJS. Its binaries run from
  nativeLibraryDir, so `jniLibs.useLegacyPackaging = true` is required. It is GPL-3.0, so the APK as a whole is GPL-3.0.
- onnxruntime runs with `setCPUArenaAllocator(false)` + `setMemoryPatternOptimization(false)`. Measured on a
  Galaxy A56: peak native memory 2.2 GB -> 0.9 GB for ~4% slower chunks (a full song came out slightly faster,
  less swapping). Speed: ~1.6-1.7x the song's length on the A56.
- Release builds use R8. `app/proguard-rules.pro` keeps onnxruntime, youtubedl-android/Jackson, and
  commons-compress. Without the last one, Python unpacking crashes with "class ... is not a concrete class".
  **Any new dependency that uses reflection needs a keep rule; test release builds on a phone, not just debug.**
- `app/src/debug/.../BenchmarkActivity.kt` (debug builds only) compares onnxruntime settings on a phone:
  `adb shell am start -n io.github.eitancohen02.playbackmaker/.BenchmarkActivity`, logcat tag `Benchmark`.
- Debug and release APKs have different signing keys: uninstall before switching between them on a device.

## Build / release
- Android: `cd android && ./gradlew :separator:test :app:assembleDebug` (or `:app:assembleRelease`).
  Needs JDK 17 + Android SDK (compileSdk 37). Release signing comes from `~/.android-keys/keystore.properties`
  locally, or `SIGNING_*` repo secrets in CI. Never commit the keystore.
- Release: bump `versionCode`/`versionName` in `android/app/build.gradle.kts`, then
  `git tag vX.Y.Z && git push --tags`. `.github/workflows/build-windows.yml` and `build-android.yml` attach
  `PlaybackMaker-windows.zip` and `PlaybackMaker-android.apk` to the release.
- Re-release periodically: the Windows build freezes its yt-dlp version (Android updates yt-dlp itself).

## Decisions so far
- Mobile = Android only, sideloaded APK from GitHub Releases. App stores reject YouTube downloaders, and
  iPhone sideloading (AltStore, 7-day re-signing) was judged too clunky.
- Phones run only the fast MDX-Net model. A BS-RoFormer "high quality" phone mode was considered
  (est. 20-40 min/song, 2-3 GB RAM) and deferred.
- Code is MIT; `THIRD_PARTY_LICENSES.txt` covers bundled components (ffmpeg GPL, diffq CC BY-NC, youtubedl-android GPL).
  Separation models are downloaded at runtime, not redistributed. README carries a personal-use/copyright note.
