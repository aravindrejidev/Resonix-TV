import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    // AGP 9 compiles Kotlin itself (built-in Kotlin): no kotlin-android plugin needed.
    alias(libs.plugins.kotlin.compose)
}

/**
 * "1.2.3" -> 1020300 (major * 1,000,000 + minor * 10,000 + patch * 100 + fourth number).
 * The code grows with the version number, so a newer release always installs over an older one,
 * whatever the CI run number is.
 */
fun versionCodeFor(version: String): Int {
    val parts = version.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    fun part(index: Int, max: Int): Int = parts.getOrElse(index) { 0 }.coerceIn(0, max)
    val code = part(0, 2000) * 1_000_000 + part(1, 99) * 10_000 + part(2, 99) * 100 + part(3, 99)
    return code.coerceAtLeast(1)
}

android {
    namespace = "com.resonix.tv"
    compileSdk = 37
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.resonix.tv"
        minSdk = 26 // Android 8.0 - AAudio is available for Oboe
        targetSdk = 36
        // The version is typed in when the release workflow is started (-PappVersion=...).
        val appVersion = providers.gradleProperty("appVersion").orElse("0.0.0-dev").get()
        versionName = appVersion
        // A test build (debug workflow) passes its own, ever-growing code (-PappVersionCode=...).
        versionCode = providers.gradleProperty("appVersionCode").map { it.toInt() }
            .orElse(versionCodeFor(appVersion)).get()
        // "owner/repo" of the GitHub repository that built this APK: the in-app updater looks there.
        buildConfigField("String", "UPDATE_REPO", "\"${System.getenv("GITHUB_REPOSITORY") ?: ""}\"")

        ndk {
            // ABIs come from gradle.properties (resonix.abis) so CI can build a single ABI quickly.
            abiFilters += providers.gradleProperty("resonix.abis")
                .orElse("arm64-v8a,armeabi-v7a")
                .get()
                .split(",")
                .map { it.trim() }
        }

        externalNativeBuild {
            cmake {
                // Oboe's Prefab package is built against the shared C++ STL.
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_ARM_NEON=TRUE",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
        prefab = true // consume Oboe through Prefab
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // Oboe, our own lib and (module 3) the FFmpeg decoder may each carry libc++_shared.so
            pickFirsts += "**/libc++_shared.so"
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // smbj brings BouncyCastle: its jar can carry the same multi-release files twice.
            pickFirsts += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }

    signingConfigs {
        // One fixed debug key (public, password "android") for every build, so a new CI build
        // installs over the previous one without uninstalling it first.
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            // The test build is a second app next to the real one (com.resonix.tv.debug, label
            // "ResonixTV Debug"): own settings, shares and history, so testing never touches the
            // real installation. Signed with the same fixed debug key as the release build.
            applicationIdSuffix = ".debug"
            // The in-app updater would offer the release app (another package): switch it off.
            buildConfigField("String", "UPDATE_REPO", "\"\"")
        }
        release {
            // R8 on, but signed with the debug key so the APK can be sideloaded directly.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    lint {
        // Sideload project: lint is advisory, it must never break the CI build.
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Jetpack Compose (versions come from the BOM)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)

    // AndroidX
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)

    // Media3 / ExoPlayer. HLS and DASH are kept for http(s) links opened from other apps.
    // The FFmpeg audio decoders are added in CI (scripts/setup_ffmpeg.sh).
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.ui)

    // Native audio engine (C++): Oboe through Prefab
    implementation(libs.oboe)

    // Network shares: SMB2 / SMB3 client in pure Java (no native code, no SMB1)
    implementation(libs.smbj)

    // Compile-time only: the Media3 FFmpeg extension sources (fetched in CI) use these annotations.
    compileOnly(libs.checker.qual)
}
