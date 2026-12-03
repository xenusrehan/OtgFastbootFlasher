import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

// The core module is deliberately free of Android and third-party runtime dependencies so that all safety logic can be
// unit-tested on a plain JVM against a fake device.
dependencies {
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
    // Tests locate the repository's profiles/ directory by walking up from the working directory.
    testLogging { events("failed"); showStandardStreams = false }
}
