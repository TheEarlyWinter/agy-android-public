# Keep the kotlinx.serialization generated serializers (protocol models are
# mapped 1:1 from the Go shared protocol; stripping them breaks parsing).
-keepattributes Signature, InnerClasses, EnclosingMethod
-keep,allowobfuscation @interface kotlinx.serialization.Serializable
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}
-keepclassmembers,allowobfuscation class *$$serializer {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class * implements kotlinx.serialization.KSerializer {
    kotlinx.serialization.KSerializer serializer(...);
}
# The bridge protocol models keep their field names through the serializer;
# obfuscation of the model classes themselves is fine because serialization
# goes through the generated serializers above.
-dontwarn kotlinx.serialization.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
# ZXing is pure Java; keep its service-free entry points reachable.
-keep class com.google.zxing.qrcode.QRCodeReader { *; }
-keep class com.google.zxing.MultiFormatReader { *; }
