import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val defaultGeminiKey = localProps.getProperty("gemini.api.key", "")
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
    .replace("\r", "\\r")
    .replace("\n", "\\n")
val requestedTasks = gradle.startParameter.taskNames
val isReleaseApkSplitEnabled =
    providers.gradleProperty("enableAbiSplits").orNull?.toBoolean()
        ?: (
            requestedTasks.any { task ->
                task.contains("assembleRelease", ignoreCase = true) ||
                    task.contains("packageRelease", ignoreCase = true) ||
                    task.contains("installRelease", ignoreCase = true)
            } && requestedTasks.none { task ->
                task.contains("debug", ignoreCase = true) ||
                    task.contains("bundle", ignoreCase = true)
            }
        )

android {
    namespace = "com.example.aitranslator"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.example.aitranslator"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "DEFAULT_GEMINI_API_KEY", "\"$defaultGeminiKey\"")
    }

    androidResources {
        localeFilters += listOf("vi", "en")
    }

    splits {
        abi {
            isEnable = isReleaseApkSplitEnabled
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            excludes += setOf(
                "**/armeabi/**",
                "**/mips/**",
                "**/mips64/**",
                "**/armeabi-v7a/libLiteRt*.so",
                "**/armeabi-v7a/liblitert*.so"
            )
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        extraWarnings.set(true)
    }
}

val composeBom = configurations.dependencyScope("composeBom").get()
configurations.named("implementation") { extendsFrom(composeBom) }

dependencies {
    composeBom(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    
    // Core & Activity
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.savedstate.ktx)

    // Quản lý luồng và bất đồng bộ
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    
    // STT & Translate Engines
    implementation(libs.vosk.android) {
        exclude(group = "net.java.dev.jna")
    }
    implementation(libs.jna) {
        artifact {
            type = "aar"
        }
    }
    implementation(libs.litertlm.android)
    implementation(libs.mlkit.translate)
    implementation(libs.text.recognition)
    implementation(libs.text.recognition.chinese)
    implementation(libs.text.recognition.japanese)
    implementation(libs.okhttp)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinx.coroutines.test)
}
