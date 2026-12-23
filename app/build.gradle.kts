import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Personal values stay out of git: -P<key>, then the environment variable, then the untracked
// local.properties (see local.properties.example), then the placeholder.
val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}

fun localValue(key: String, env: String, placeholder: String): String =
    listOf(
        providers.gradleProperty(key).orNull,
        providers.environmentVariable(env).orNull,
        localProperties.getProperty(key),
    ).firstOrNull { !it.isNullOrBlank() }?.trim() ?: placeholder

android {
    namespace = "lol.fucking.phone"
    compileSdk = 37

    defaultConfig {
        applicationId = "lol.fucking.phone"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // ONNX Runtime (Smart Turn) ships native code for every CPU type (about 36-45 MB each): keep
        // only the Pixel's. Add "x86_64" here to run on an emulator.
        ndk { abiFilters += setOf("arm64-v8a") }
        // Only prefills Settings > Google Messages bridge; the address saved there wins.
        buildConfigField(
            "String", "DEFAULT_BRIDGE_URL",
            "\"${localValue("bridge.url", "BRIDGE_PUBLIC_URL", "https://bridge.example.com")}\"",
        )
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }

    packaging {
        resources {
            // The Anthropic SDK pulls in Jackson/OkHttp; drop duplicate metadata files.
            excludes += setOf(
                "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*",
                "META-INF/*.kotlin_module", "META-INF/versions/**",
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.anthropic.java)
    implementation(libs.onnxruntime.android)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
}
