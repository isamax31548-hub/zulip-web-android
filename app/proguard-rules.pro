-keepclassmembers class com.zulip.webview.MainActivity$WebAppJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.zulip.webview.background.ZulipPollWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * extends androidx.room.RoomDatabase {
    public <init>();
}
-keep class kotlinx.coroutines.android.** { *; }
