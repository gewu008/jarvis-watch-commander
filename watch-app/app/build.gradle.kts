import groovy.json.JsonSlurper
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropsFile = rootProject.file("signing/keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        val text = keystorePropsFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        load(text.reader())
    }
}

val localCfgFile = rootProject.file("../config.local.json")
val localCfgMap: Map<String, Any?> = if (localCfgFile.exists()) {
    try {
        @Suppress("UNCHECKED_CAST")
        JsonSlurper().parse(localCfgFile) as Map<String, Any?>
    } catch (_: Exception) {
        emptyMap()
    }
} else {
    emptyMap()
}
val defaultToken: String = (localCfgMap["auth_token"] as? String)?.trim().orEmpty()
val defaultServerUrl: String = (localCfgMap["server_url"] as? String)?.trim().orEmpty()
    .ifEmpty { "http://192.168.1.100:8792" }

android {
    namespace = "com.selfuse.jarviswatch"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.selfuse.jarviswatch"
        minSdk = 30
        targetSdk = 35
        versionCode = 8
        versionName = "2.3.0"

        buildConfigField("String", "DEFAULT_SERVER_URL", "\"${defaultServerUrl.replace("\"", "\\\"")}\"")
        buildConfigField("String", "DEFAULT_AUTH_TOKEN", "\"${defaultToken.replace("\"", "\\\"")}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("selfuse") {
            if (keystorePropsFile.exists()) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isCrunchPngs = false
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("selfuse")
            }
        }
        debug {
            isCrunchPngs = false
        }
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
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
