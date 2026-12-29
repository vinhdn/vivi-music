plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
}

// Release signing comes from the environment (KEYSTORE_FILE, STORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD), never from here.
val keystore: String? = System.getenv("KEYSTORE_FILE")

android {
    namespace = "com.x7.music"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.x7.music"
        minSdk = 28
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0"
    }
    buildFeatures { buildConfig = true }
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("STORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        debug { applicationIdSuffix = ".debug" }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    packaging.resources.excludes += listOf("META-INF/**", "**/*.proto", "kotlin/**", "DebugProbesKt.bin")
    androidResources.localeFilters += listOf("vi", "en")
}

dependencies {
    implementation(project(":innertube"))
    implementation(libs.tubex)
    implementation(libs.ktor.core)
    implementation(libs.ktor.okhttp)
    implementation(libs.ktor.negotiation)
    implementation(libs.ktor.json)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.okhttp)
    implementation(libs.media3.session)
    implementation(libs.recyclerview)
    implementation(libs.profileinstaller)
    implementation(libs.coil)
    implementation(libs.coil.okhttp)
    implementation(libs.timber)
    testImplementation(libs.junit)
    coreLibraryDesugaring(libs.desugaring)
}
