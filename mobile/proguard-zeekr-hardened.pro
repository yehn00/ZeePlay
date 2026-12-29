# ZeePlay Zeekr hardened R8 obfuscation rules.
# Activated only when building Zeekr with -Pzeekr.obfuscate=true.

# Aggressive obfuscation and flattening.
-repackageclasses 'l'
-allowaccessmodification
-obfuscationdictionary obfuscation-dict.txt
-classobfuscationdictionary obfuscation-dict.txt
-packageobfuscationdictionary obfuscation-dict.txt
-overloadaggressively

# Hide original source file names while preserving line mapping for retrace.
-renamesourcefileattribute ""
-keepattributes SourceFile,LineNumberTable,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault,Signature,InnerClasses,EnclosingMethod,Exceptions

# Keep class names checked by scripts/verify_edition_apk.py; allow member
# obfuscation and optimization on non-component classes.
# (StandaloneHudDemoActivity is intentionally not kept.)
-keep,allowoptimization class com.shilapi.xcertplay.ZeekrMediaSource
-keep,allowoptimization class com.shilapi.xcertplay.ZeekrVehicleData
-keep class com.shilapi.xcertplay.ZeekrVehicleState {
    public static final com.shilapi.xcertplay.ZeekrVehicleState$Companion Companion;
}
-keep class com.shilapi.xcertplay.ZeekrVehicleState$Companion {
    public boolean supported(java.lang.String, java.lang.String);
    public boolean supported(java.lang.String, java.lang.String, java.lang.String);
}
-keep,allowoptimization class com.shilapi.xcertplay.ReflectiveZeekrSensorClient
-keep,allowoptimization class com.shilapi.xcertplay.network.VehicleHotspotStart

# Keep Android components declared in manifests (includes ZeekrMediaIntentService
# and ZeekrArtworkProvider).
-keep public class * extends android.app.Activity { public <init>(); }
-keep public class * extends android.app.Application { public <init>(); }
-keep public class * extends android.app.Service { public <init>(); }
-keep public class * extends android.content.BroadcastReceiver { public <init>(); }
-keep public class * extends android.content.ContentProvider { public <init>(); }

# Keep public entry point invoked via reflection from HudSelfTest.kt.
-keep class com.shilapi.xcertplay.ZeekrEcarxDiagnostics {
    public static final com.shilapi.xcertplay.ZeekrEcarxDiagnostics INSTANCE;
    public java.lang.String metadataSummary(java.lang.ClassLoader);
}

# Keep native HAB probe entry point invoked by HudSelfTest.kt.
-keep class com.shilapi.xcertplay.hud.zeekr.HabProbe {
    public static final com.shilapi.xcertplay.hud.zeekr.HabProbe INSTANCE;
    public java.lang.String probe();
    public int checkDimNaviService();
    private static native java.lang.String nativeProbe();
}

# Keep Zeekr / ECARX / Android Automotive / Aptiv / Geely reflected interfaces
# and system HMI JNI callbacks (e.g., com.zeekrlife.systemhmi.adapter.FDbus).
-keep class com.ecarx.** { *; }
-keep class android.car.** { *; }
-keep class com.aptiv.wifi.** { *; }
-keep class com.zeekr.** { *; }
-keep class com.zeekrlife.** { *; }
-keep class com.geely.lib.oneosapi.input.** { *; }
-dontwarn com.ecarx.**
-dontwarn android.car.**
-dontwarn com.aptiv.wifi.**
-dontwarn com.zeekr.**
-dontwarn com.zeekrlife.**
-dontwarn com.geely.**

# Keep JNI native methods and their descriptor/owner classes intact.
-keepclasseswithmembers,includedescriptorclasses class * {
    native <methods>;
}

# Keep Kotlin metadata, Parcelable creators, and enum lookup methods.
-keep class kotlin.Metadata { *; }

-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Preserve AndroidX reflective constructors and @Keep annotations.
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep <methods>;
    @androidx.annotation.Keep <fields>;
}
-keepclassmembers class androidx.** {
    public <init>(...);
}
-dontwarn androidx.**

# Suppress warnings from optional/desktop-only references in transitive deps.
-dontwarn org.bouncycastle.**
-dontwarn com.google.zxing.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn org.jmdns.**
