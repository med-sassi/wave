WAVE 2.0 IMPLEMENTATION MAP

Existing project: Kotlin Activity + WebView UI, package com.wave.music, minSdk 26, targetSdk 34.
No dependency-injection framework or backend is present. This update keeps the current stack.

NEW FILES (apply in this order)
1. app/src/main/java/com/wave/music/DownloadMetadata.kt
   Data model for title, artist and thumbnail.
2. app/src/main/java/com/wave/music/AudioDownloadService.kt
   Stable interface between UI and downloader implementation.
3. app/src/main/java/com/wave/music/DownloadFeatureFlag.kt
   Local feature switch, enabled by default.
4. app/src/main/java/com/wave/music/DownloadNotification.kt
   Notification channel and progress notification builder.
5. app/src/main/java/com/wave/music/YtDlpAudioDownloadService.kt
   Reuses the existing yt-dlp and FFmpeg libraries, reads info JSON, converts to MP3 and saves via MediaStore.
6. app/src/main/java/com/wave/music/DownloadForegroundService.kt
   Owns the background download, broadcasts progress and uses a partial wake lock.
7. app/proguard-rules.pro
   Keep rules for yt-dlp and FFmpeg if release minification is enabled in a future build.

EXISTING FILES MODIFIED
- app/src/main/java/com/wave/music/MainActivity.kt
  Removes Activity-owned downloader thread; adds the existing WebView bridge methods, notification permission request, and progress receiver. Existing playback service is not changed.
- app/src/main/assets/index.html
  Removes Find an artist UI and handlers; adds metadata display and restores background download state.
- app/src/main/AndroidManifest.xml
  Adds FOREGROUND_SERVICE_DATA_SYNC, WAKE_LOCK and DownloadForegroundService.
- app/build.gradle.kts
  Sets versionName 2.0/versionCode 20 and registers the ProGuard file. No new dependency was added.

FEATURE FLAG
Use DownloadFeatureFlag.setEnabled(context, false) to disable future downloads. The current job checks the flag before conversion and before saving; the underlying yt-dlp operation itself is not guaranteed to abort mid-network request.

ANDROID BEHAVIOR
- MediaStore.Audio with RELATIVE_PATH Music/Wave on Android 10+.
- Legacy WRITE_EXTERNAL_STORAGE is retained only for Android 9 and earlier, matching the existing manifest.
- POST_NOTIFICATIONS is requested on Android 13+; denial does not prevent starting the foreground service.
- Foreground service type is dataSync. A partial wake lock is held for up to three hours.
- No FileProvider is needed because saved MP3s are published through MediaStore.

VALIDATION
- HTML JavaScript syntax was checked with Node.js.
- AndroidManifest.xml was parsed successfully.
- Gradle assembleDebug was attempted but could not start because services.gradle.org was unreachable in this environment. This is not a successful Android build; compile and device testing remain required.
