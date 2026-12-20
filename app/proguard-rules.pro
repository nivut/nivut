# Proguard rules for Nivut

# Keep generic signatures and annotations
-keepattributes Signature,InnerClasses,EnclosingMethod,Deprecated,SourceFile,LineNumberTable,*Annotation*,Signature

# NOTE: we deliberately do NOT keep the whole org.nivut.app.** package. Letting R8
# obfuscate and shrink our code is a security measure (a release APK that keeps the
# entire package in the clear is trivial to reverse). Only the real entry points are
# kept below; everything else is obfuscated. Archive build/outputs/mapping/release/
# mapping.txt for every published release so stack traces can be de-obfuscated.
#
# Entry points NOT listed here but still kept automatically:
#   - All AndroidManifest.xml components (activities, services incl. the VPN /
#     accessibility / device-admin / tile services, receivers, providers): the Android
#     Gradle plugin generates keep rules for every android:name in the merged manifest.
#
# Entry points that DO need explicit rules:

# WorkManager instantiates Workers by reflection via their (Context, WorkerParameters)
# constructor and loads them by class name from its own database, so the name must not
# be renamed either. Covers WatchdogWorker and GitHubReleaseChecker.CheckWorker.
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Enums read back from strings via valueOf() (e.g. org.nivut.app.dns.RuleType in the
# profile import). This mirrors the default optimize rule; kept explicit for safety.
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Keep Room database implementations (crucial for WorkManager / androidx.work.impl.WorkDatabase)
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class androidx.room.** { *; }
-dontwarn androidx.room.**

# Keep WorkManager classes
-keep class androidx.work.** { *; }
-dontwarn androidx.work.**

# Keep AndroidX Startup classes
-keep class androidx.startup.** { *; }

# Keep your model classes and serialized objects if any (e.g. settings/presets)
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Keep BouncyCastle JCA provider mappings and SPI classes loaded dynamically via Class.forName
# by BouncyCastleProvider, bcpkix (X.509 self-signed cert) and bctls (TLS 1.3 ADB inalámbrico).
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.jcajce.provider.config.** { *; }
-keep class org.bouncycastle.jcajce.provider.util.** { *; }
-keep class org.bouncycastle.jcajce.provider.drbg.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.util.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.RSA$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.EC$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.ec.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.EdEC$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.DH$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.dh.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.DSA$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.dsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.X509$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.x509.** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.MD5$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA224$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA384$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.util.** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.AES$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.ChaCha$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.Poly1305$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.TLSKDF$* { *; }
-dontwarn org.bouncycastle.**

# Google Tink (via androidx.security.crypto / EncryptedSharedPreferences) references
# compile-only annotations that are not on the runtime classpath. They are safe to
# ignore; these are the rules R8 itself generates in missing_rules.txt.
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.CheckReturnValue
-dontwarn com.google.errorprone.annotations.Immutable
-dontwarn com.google.errorprone.annotations.RestrictedApi
-dontwarn javax.annotation.Nullable
-dontwarn javax.annotation.concurrent.GuardedBy
