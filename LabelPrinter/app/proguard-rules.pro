# Keep JavascriptInterface methods for AndroidBT bridge
-keepclassmembers class com.labelprinter.app.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
