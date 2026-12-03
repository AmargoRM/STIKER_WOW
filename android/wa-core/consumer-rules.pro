# Consumer R8/ProGuard rules for :wa-core
-keep class space.pitchstone.tether.proto.gen.** { *; }
-keep class com.squareup.wire.** { *; }
-keep class org.whispersystems.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
