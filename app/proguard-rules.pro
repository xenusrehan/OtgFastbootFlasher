# The app has no reflection-based serialization. Default rules from proguard-android-optimize.txt are enough.
# Keep line numbers so crash reports from testers are readable.
-keepattributes SourceFile,LineNumberTable

# Open-source build: keep class/method names readable for crash reports and Play Protect analysis.
-dontobfuscate

# Okio (used by Lottie) references compile-only JSR-305 annotations.
-dontwarn javax.annotation.**
