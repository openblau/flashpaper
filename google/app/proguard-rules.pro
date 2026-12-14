# Flashpaper Android ProGuard / R8 Rules
# Retain line numbers & source file names for crash diagnostics
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*
-renamesourcefileattribute SourceFile

# ---------------------------------------------------------------------------
# Kotlinx Serialization
# (kotlinx-serialization-core/json ship their own consumer rules; retain only
# generated first-party serializers looked up reflectively via serializer<T>())
# ---------------------------------------------------------------------------
-dontnote kotlinx.serialization.AnnotationsKt
-keep,includedescriptorclasses class com.joeblau.flashpaper.**$$serializer { *; }
-keepclassmembers class com.joeblau.flashpaper.** {
    *** Companion;
}
-keepclasseswithmembers class com.joeblau.flashpaper.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ---------------------------------------------------------------------------
# Targeted Reflection Rules (@Keep, Parcelable, Custom Views, Firestore @PropertyName)
# ---------------------------------------------------------------------------
-keep,allowobfuscation @androidx.annotation.Keep class *
-keepclassmembers class * {
    @androidx.annotation.Keep <fields>;
    @androidx.annotation.Keep <methods>;
}
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keepclassmembers class * {
    @com.google.firebase.firestore.PropertyName <fields>;
    @com.google.firebase.firestore.PropertyName <methods>;
}

# ---------------------------------------------------------------------------
# Third-Party Warning Suppressions
# (Firebase, Media3, Maps, Nearby, UWB, Credentials, Play Billing, CameraX, and
# kotlinx-serialization ship their own consumer ProGuard rules; BouncyCastle
# lightweight primitives are traced directly by R8 without JCE reflection.)
# ---------------------------------------------------------------------------
-dontwarn org.bouncycastle.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
