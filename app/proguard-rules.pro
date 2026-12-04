# Wave uses reflection/native loading inside the yt-dlp Android and FFmpegKit libraries.
# Release minification is currently disabled; retain these rules if R8 is enabled later.
-keep class dev.ffmpegkit_maintained.ytdlp.** { *; }
-keep class com.arthenica.ffmpegkit.** { *; }
-dontwarn dev.ffmpegkit_maintained.ytdlp.**
-dontwarn com.arthenica.ffmpegkit.**
