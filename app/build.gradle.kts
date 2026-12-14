plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.subburner.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.subburner.app"
        minSdk = 29
        targetSdk = 34
        versionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("versionName") as String?) ?: "1.0"
        ndk { abiFilters += "arm64-v8a" }   // modern phones only -> smaller APK
    }

    // Release signing: key comes from environment variables (GitHub secrets). Falls back to the debug key.
    val hasKey = System.getenv("KEYSTORE_FILE") != null
    signingConfigs {
        create("release") {
            if (hasKey) {
                storeFile = file(System.getenv("KEYSTORE_FILE"))
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "subburner"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (hasKey) "release" else "debug")
        }
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // FFmpeg for Android (community-maintained fork of the retired FFmpegKit).
    // This is the ONE line that may need changing - see README.md ("If the build or FFmpeg fails").
    implementation("com.moizhassan.ffmpeg:ffmpeg-kit-16kb:6.1.1")

    // Alternative: drop a prebuilt "full-gpl" .aar into app/libs/ , comment out the line above, and use:
    // implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))
    // implementation("com.arthenica:smart-exception-java9:0.2.1")
}
