// Dependency versions below were chosen from memory and could NOT be resolved in the environment that wrote this
// project (its network policy blocked Google Maven and Maven Central). The first CI / Android Studio sync is the
// real test; if a version is unavailable, bump it here. See README "Verification status".
plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}
