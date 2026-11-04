import java.util.Properties

fun localProperty(key: String): String? {
    val file = rootProject.file("local.properties")
    if (!file.exists()) return null
    return Properties().apply { file.inputStream().use { load(it) } }.getProperty(key)
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

/**
 * DockOS's permanent signing key, so every build (local or CI) can update an installed copy.
 * CI: DOCKOS_KEYSTORE (path), DOCKOS_KEYSTORE_PASSWORD, DOCKOS_KEY_ALIAS, DOCKOS_KEY_PASSWORD,
 * filled from repository secrets. Locally: dockos.keystore etc. in local.properties.
 * Without either, builds fall back to the machine's debug key.
 */
fun signingValue(env: String, prop: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() } ?: localProperty(prop)

val dockosKeystore = signingValue("DOCKOS_KEYSTORE", "dockos.keystore")?.let { file(it) }?.takeIf { it.exists() }

android {
    namespace = "io.github.beeaann.dockos"
    compileSdk = 34

    signingConfigs {
        if (dockosKeystore != null) {
            create("dockos") {
                storeFile = dockosKeystore
                storePassword = signingValue("DOCKOS_KEYSTORE_PASSWORD", "dockos.keystorePassword")
                keyAlias = signingValue("DOCKOS_KEY_ALIAS", "dockos.keyAlias")
                keyPassword = signingValue("DOCKOS_KEY_PASSWORD", "dockos.keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "io.github.beeaann.dockos"
        minSdk = 30
        targetSdk = 34
        versionCode = 4
        versionName = "1.0.0"

        // Conscrypt ships native code; phones are arm64, emulators x86_64.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }

        // Google Play Games Services project ID (Play Console -> Play Games Services -> Configuration).
        // Set dockos.pgsAppId in local.properties or ~/.gradle/gradle.properties; empty disables the integration.
        val pgsAppId = (localProperty("dockos.pgsAppId") ?: providers.gradleProperty("dockos.pgsAppId").orNull).orEmpty()
        resValue("string", "game_services_project_id", pgsAppId)
        buildConfigField("boolean", "PGS_CONFIGURED", (pgsAppId.isNotBlank()).toString())
    }

    buildTypes {
        debug {
            if (dockosKeystore != null) signingConfig = signingConfigs.getByName("dockos")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (dockosKeystore != null) "dockos" else "debug")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.palette)
    // Play Services pulls in fragment 1.1; activity-result APIs need >= 1.3.
    implementation(libs.androidx.fragment)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.play.games)
    // Built-in ADB client (replaces Shizuku): wireless-debugging pairing + shell, all inside the APK.
    implementation(libs.libadb)
    implementation(libs.conscrypt)
    implementation(libs.bouncycastle.pkix)

    testImplementation(libs.junit)
}
