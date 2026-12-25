-keep class app.kyrn.protocol.** { *; }
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.** { *; }

-keep class app.kyrn.nostr.** { *; }
-keep class app.kyrn.identity.** { *; }
-keep class app.kyrn.link.** { *; }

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

-keep class app.kyrn.kaspa.core.** { *; }
-keep class app.kyrn.kaspa.** { *; }

-keep class app.kyrn.shell.ChatPaymentEntry { *; }
-keep class app.kyrn.shell.BaseChatPaymentEntry { *; }
-keep class app.kyrn.feed.media.PendingPhotoPost { *; }
-keep class app.kyrn.feed.media.PendingPhotoPost$* { *; }
-keep class app.kyrn.feed.FeedPost { *; }
-keep class app.kyrn.feed.ProfileData { *; }
-keep class app.kyrn.feed.ProfileEdits { *; }
-keep class app.kyrn.feed.CategoryPacks$CategoryPack { *; }
-keep class app.kyrn.feed.PortableBackup$* { *; }
-keep class app.kyrn.gateway.** { *; }
-keep class app.kyrn.circles.** { *; }

-keep class app.kyrn.net.KyrnArtiBridge { *; }
-keepclasseswithmembernames class app.kyrn.net.KyrnArtiBridge {
    native <methods>;
}

-keep class fr.acinq.secp256k1.** { *; }
-keepclasseswithmembernames class fr.acinq.secp256k1.** {
    native <methods>;
}

-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
}
