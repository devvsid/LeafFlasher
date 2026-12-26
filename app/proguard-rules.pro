# Proguard rules for Leaf (com.sid_imp.leaf)
-keepclassmembers class * {
    @androidx.compose.runtime.Composable *;
}

# zstd-jni accesses Java classes/methods/fields from native code
-keep class com.github.luben.zstd.** { *; }
-keepclassmembers class com.github.luben.zstd.** { *; }
-dontwarn com.github.luben.zstd.**

# Optional desktop/non-Android references inside commons-compress
-dontwarn org.apache.commons.compress.**
-dontwarn java.lang.management.**
-dontwarn javax.naming.**
