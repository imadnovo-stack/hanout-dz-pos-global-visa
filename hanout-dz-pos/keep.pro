-keepattributes *Annotation*
-keep class com.imadamara.pos.** { *; }
-keepclassmembers class com.imadamara.pos.MainActivity$AppBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.imadamara.pos.MainActivity$PrinterBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
-dontwarn **
