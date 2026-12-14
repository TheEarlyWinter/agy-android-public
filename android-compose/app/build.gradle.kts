import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Local release signing material lives outside Git (keystore.properties is
// gitignored). When it is absent the release build is still produced, just
// unsigned; the machine-local keystore below is what the real-device
// acceptance installs.
val keystorePropsFile = rootProject.file("keystore.properties")
val releaseSigning: Properties? = if (keystorePropsFile.exists()) {
    Properties().apply { load(keystorePropsFile.inputStream()) }
} else {
    null
}

android {
    namespace = "com.example.agyandroid.compose"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.theearlywinter.agyandroid"
        minSdk = 28
        targetSdk = 36
        versionCode = 1600
        versionName = "1.6.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The acceptance device is arm64; shipping one ABI keeps the
        // release APK inside the 20 MB budget.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        if (releaseSigning != null) {
            create("release") {
                storeFile = rootProject.file(releaseSigning.getProperty("storeFile"))
                storePassword = releaseSigning.getProperty("storePassword")
                keyAlias = releaseSigning.getProperty("keyAlias")
                keyPassword = releaseSigning.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // Full-strength release: R8 obfuscation + resource shrinking.
            // Performance acceptance is only ever measured on this build.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (releaseSigning != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    buildFeatures {
        compose = true
        // The diagnostics report prints the build's own version constants
        // (P2.1), so the generated BuildConfig must exist.
        buildConfig = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

// The deliverable name the phase-7 acceptance installs and measures:
// assembleRelease produces app-release.apk; this copy gives it the
// versioned name without fighting the AGP 8.13 variant output API.
tasks.register("agyComposeReleaseApk") {
    dependsOn("assembleRelease")
    doLast {
        val outDir = layout.buildDirectory.dir("outputs/apk/release").get().asFile
        val source = outDir.resolve("app-release.apk")
        // Name follows versionName so a version bump cannot strand a
        // stale-named deliverable that scripts then install by mistake.
        val target = outDir.resolve("agy-android-public-${android.defaultConfig.versionName}.apk")
        target.writeBytes(source.readBytes())
        logger.lifecycle("Deliverable: ${target.absolutePath} (${target.length()} bytes)")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.coil.compose)
    implementation(libs.coil.network.core)
    // Phase 10 (10.2.2): a user-chosen GIF / animated WebP avatar. Coil
    // picks the animated decoders up from the classpath; on Android 9+
    // (minSdk 28) the platform ImageDecoder does the frames natively.
    implementation(libs.coil.gif)

    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
}
