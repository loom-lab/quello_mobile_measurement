plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "edu.msu.quello.mm"
    compileSdk = 35

    defaultConfig {
        applicationId = "edu.msu.quello.mm"
        minSdk = 34          // Pixel 9 ships Android 14, Galaxy S25 ships Android 15
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildFeatures { buildConfig = true }

    // The single source of truth for default config is repo config/default.json.
    sourceSets["main"].assets.srcDirs("src/main/assets", "../../config")

    // qmsak must be extracted to nativeLibraryDir so it can be exec'd.
    packaging { jniLibs { useLegacyPackaging = true } }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Sideloaded pilot build: sign with the debug key unless you add a keystore.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

// Fail early with a clear message if the Go probe wasn't built.
val checkProbe by tasks.registering {
    doLast {
        val so = file("src/main/jniLibs/arm64-v8a/libqmsak.so")
        if (!so.exists()) throw GradleException("Missing ${so.path}. Run ../tools/build-probe.sh first.")
    }
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach { dependsOn(checkProbe) }

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
}
