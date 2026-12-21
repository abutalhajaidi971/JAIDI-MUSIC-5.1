-keepattributes *Annotation*
-keepclassmembers class com.jaidimusic.app.MainActivity$JaidiBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn org.jaudiotagger.**
