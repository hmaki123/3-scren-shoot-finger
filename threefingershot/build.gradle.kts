plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val gitCommitSha: String = (project.findProperty("gitCommitSha") as? String)
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: runCatching {
        val proc = ProcessBuilder("git", "rev-parse", "--short=7", "HEAD")
            .directory(rootDir)
            .redirectErrorStream(true)
            .start()
        proc.inputStream.bufferedReader().readText().trim().take(7).ifEmpty { "local" }
    }.getOrDefault("local")

val computedVersionCode: Int = (project.findProperty("appVersionCode") as? String)
    ?.trim()
    ?.toIntOrNull()
    ?: (System.currentTimeMillis() / 60000L).toInt()

android {
    namespace = "com.fasha.threefingershot"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.fasha.threefingershot"
        minSdk = 28
        targetSdk = 35
        versionCode = computedVersionCode
        versionName = "1.1.0 ($gitCommitSha)"
        resValue("string", "build_git_sha", gitCommitSha)

        ndk {
            // Real Android devices are ARM; drop ~58 MB of unused x86/x86_64 emulator ML Kit binaries
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        getByName("debug") {
            val sharedDebugKeystore = file("signing/debug.keystore")
            if (sharedDebugKeystore.exists()) {
                storeFile = sharedDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        create("release") {
            val envKeystorePath = System.getenv("RELEASE_KEYSTORE_PATH")?.trim().orEmpty()
            val envKeystore = if (envKeystorePath.isNotEmpty()) file(envKeystorePath) else null
            if (envKeystore != null && envKeystore.exists()) {
                storeFile = envKeystore
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("RELEASE_KEY_ALIAS") ?: ""
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD") ?: ""
            } else {
                // Seamless in-place upgrade fallback using the repo's shared signing keystore
                val sharedKeystore = file("signing/debug.keystore")
                if (sharedKeystore.exists()) {
                    storeFile = sharedKeystore
                    storePassword = "android"
                    keyAlias = "androiddebugkey"
                    keyPassword = "android"
                }
            }
        }
    }

    buildTypes {
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
            signingConfig = signingConfigs.getByName("debug")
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
        aidl = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.coroutines.android)
    implementation(libs.okhttp)
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation(libs.junit)
}
