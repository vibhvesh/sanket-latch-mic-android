# Keep Socket.IO / OkHttp classes if minification is ever enabled
-keep class io.socket.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
