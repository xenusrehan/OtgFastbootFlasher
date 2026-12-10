# The app has no reflection-based serialization. Default rules from proguard-android-optimize.txt are enough.
# Keep line numbers so crash reports from testers are readable.
-keepattributes SourceFile,LineNumberTable

# Open-source build: keep class and method names readable in crash reports. (Tried against Google Play Protect's
# warning for sideloaded installs: it did not make the warning go away.)
-dontobfuscate

# Harmless leftover from the Lottie library (Okio referenced compile-only JSR-305 annotations); Lottie was removed in 1.7.0.
-dontwarn javax.annotation.**
