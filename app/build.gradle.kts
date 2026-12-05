import java.util.Properties
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The application id (package name) is configurable before the first release:
//   ./gradlew assembleDebug -Potg.applicationId=com.yourcompany.otgflasher
// The Kotlin package ("namespace") stays com.example.otgfastbootflasher; only the installed identity changes.
val appId = providers.gradleProperty("otg.applicationId").orElse("com.example.otgfastbootflasher")

// Single source of truth for the app version: edit version.properties, nothing else (see docs/VERSIONING.md).
// GitHub builds append "+b<run number>.<commit>" so every build identifies itself on the About screen.
val otgVersionProps = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}
val otgVersionCode: Int = otgVersionProps.getProperty("versionCode").trim().toInt()
val otgBaseName: String = otgVersionProps.getProperty("versionName").trim()
// Which GitHub repository the in-app updater asks. GitHub Actions provides GITHUB_REPOSITORY (owner/name); a local build
// can pass -Potg.updateRepo=owner/name. Without either, update checks are simply switched off.
val otgUpdateRepo: String = providers.environmentVariable("GITHUB_REPOSITORY")
    .orElse(providers.gradleProperty("otg.updateRepo")).orElse("").get().trim()
val otgBuildSuffix: String = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.let { run ->
    "+b$run." + (providers.environmentVariable("GITHUB_SHA").orNull?.take(7) ?: "local")
} ?: ""

// Release signing is read from Gradle properties / environment so no key ever lives in the repository.
val keystorePath = providers.gradleProperty("otg.keystore").orElse(providers.environmentVariable("OTG_KEYSTORE"))
val keystorePassword = providers.gradleProperty("otg.keystorePassword").orElse(providers.environmentVariable("OTG_KEYSTORE_PASSWORD"))
val keyAliasProp = providers.gradleProperty("otg.keyAlias").orElse(providers.environmentVariable("OTG_KEY_ALIAS"))
val keyPasswordProp = providers.gradleProperty("otg.keyPassword").orElse(providers.environmentVariable("OTG_KEY_PASSWORD"))

android {
    namespace = "com.example.otgfastbootflasher"
    compileSdk = 35

    defaultConfig {
        applicationId = appId.get()
        // API 26 (Android 8.0): USB host API is old, but 26+ covers essentially every tablet in use and keeps APIs simple.
        minSdk = 26
        targetSdk = 35
        versionCode = otgVersionCode
        versionName = otgBaseName + otgBuildSuffix
        buildConfigField("String", "UPDATE_REPO", "\"$otgUpdateRepo\"")
    }

    signingConfigs {
        if (keystorePath.isPresent && keystorePassword.isPresent && keyAliasProp.isPresent && keyPasswordProp.isPresent) {
            create("persistentDebug") {
                storeFile = file(keystorePath.get())
                storePassword = keystorePassword.get()
                keyAlias = keyAliasProp.get()
                keyPassword = keyPasswordProp.get()
            }
            create("release") {
                storeFile = file(keystorePath.get())
                storePassword = keystorePassword.get()
                keyAlias = keyAliasProp.get()
                keyPassword = keyPasswordProp.get()
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // CI uses the persistent key; local builds retain Gradle's default debug key.
            signingConfigs.findByName("persistentDebug")?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Without a keystore the release APK is UNSIGNED and cannot be installed.
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    sourceSets {
        // Device profiles live in /profiles at the repository root and are bundled as assets.
        getByName("main").assets.srcDir(rootProject.file("profiles"))
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    lint {
        // Run `./gradlew :app:lint` separately and read the report; it is not allowed to block the APK build.
        abortOnError = false
        warningsAsErrors = false
    }
}

dependencies {
    implementation(project(":core"))

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.animation:animation")
    implementation("com.airbnb.android:lottie-compose:6.7.1")

    testImplementation("junit:junit:4.13.2")
}
