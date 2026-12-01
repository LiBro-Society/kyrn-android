# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
-keep class com.bitchat.android.protocol.** { *; }
-keep class com.bitchat.android.crypto.** { *; }
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.** { *; }

# Keep SecureIdentityStateManager from being obfuscated to prevent reflection issues
-keep class com.bitchat.android.identity.SecureIdentityStateManager {
    private android.content.SharedPreferences prefs;
    *;
}

# Keep all classes that might use reflection
-keep class com.bitchat.android.favorites.** { *; }
-keep class com.bitchat.android.nostr.** { *; }
-keep class com.bitchat.android.identity.** { *; }

# Gson R8 full-mode rules: preserve generic signatures (TypeToken & List<T> fields),
# inner-class metadata, and @SerializedName annotations.
-keepattributes Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations, AnnotationDefault
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.TypeAdapter { *; }
-keep class * implements com.google.gson.TypeAdapterFactory { *; }
-keep class * implements com.google.gson.JsonSerializer { *; }
-keep class * implements com.google.gson.JsonDeserializer { *; }
-keepclasseswithmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Keep Kaspa money-code DTOs, UtxoMath.RestUtxoGuard, and wallet models/enums
-keep class com.bitchat.android.kaspa.core.** { *; }
-keep class com.bitchat.android.kaspa.** { *; }

# Keep Gson DTOs and reflection targets across shell, feed, gateway, circles, services, and geohash
-keep class com.bitchat.android.shell.ChatPaymentEntry { *; }
-keep class com.bitchat.android.feed.media.PendingPhotoPost { *; }
-keep class com.bitchat.android.feed.media.PendingPhotoPost$* { *; }
-keep class com.bitchat.android.feed.FeedPost { *; }
-keep class com.bitchat.android.feed.ProfileData { *; }
-keep class com.bitchat.android.feed.ProfileEdits { *; }
-keep class com.bitchat.android.feed.PortableBackup$* { *; }
-keep class com.bitchat.android.gateway.** { *; }
-keep class com.bitchat.android.circles.** { *; }
-keep class com.bitchat.android.services.SeenMessageStore$* { *; }
-keep class com.bitchat.android.geohash.LocationChannelManager$PersistedChannel { *; }
-keep class com.bitchat.android.geohash.OpenStreetMapGeocoderProvider$* { *; }

# Room loads generated database implementations by name and invokes their no-argument
# constructors reflectively. R8 full-mode can otherwise optimize away WorkDatabase_Impl's
# constructor, causing AndroidX Startup to crash before Application.onCreate.
-keepclassmembers class * extends androidx.room.RoomDatabase {
    <init>();
}

# ML Kit discovers Firebase component registrars from manifest metadata and calls
# their no-argument constructors reflectively. Keeping the class alone does not
# retain that constructor in R8 full mode, leaving BarcodeScanning without its
# registered components and crashing when the verification scanner opens.
-keepclassmembers class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}

# Keep Tor implementation (always included)
-keep class com.bitchat.android.net.RealTorProvider { *; }

# Arti (Custom Tor implementation in Rust) ProGuard rules
-keep class info.guardianproject.arti.** { *; }
-keep class org.torproject.arti.** { *; }
-keepnames class org.torproject.arti.**
-dontwarn info.guardianproject.arti.**
-dontwarn org.torproject.arti.**

# Fix for AbstractMethodError on API < 29 where LocationListener methods are abstract
-keepclassmembers class * implements android.location.LocationListener {
    public <methods>;
}
