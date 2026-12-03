# Keep WebView @JavascriptInterface methods
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface, *Annotation*, Signature, InnerClasses, EnclosingMethod

# Keep Android entrypoints & ContentProvider
-keep public class com.soundsticker.app.MainActivity { *; }
-keep public class com.soundsticker.app.StickerContentProvider { *; }
-keep public class com.soundsticker.app.WaPairKeepAliveService { *; }
-keep class com.soundsticker.app.StudioBridge { *; }

# Keep Wire generated protobuf messages & adapters
-keep class space.pitchstone.tether.proto.gen.** { *; }
-keep class com.squareup.wire.** { *; }

# Keep Signal Protocol & Curve25519 reflective crypto implementations
-keep class org.whispersystems.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.crypto.** { *; }

# Suppress benign warnings for optional JVM/Conscrypt/BouncyCastle platform classes on Android
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.**
-dontwarn javax.naming.**
-dontwarn java.lang.invoke.StringConcatFactory
-dontwarn org.codehaus.mojo.animal_sniffer.**
