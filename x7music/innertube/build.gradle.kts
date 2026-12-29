// Copied unchanged from Vivi Music's :innertube (GPL-3.0): requests to and parsing of YouTube Music.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.music.innertube"
    compileSdk = 37
    defaultConfig { minSdk = 28 }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    implementation(libs.ktor.core)
    implementation(libs.ktor.okhttp)
    implementation(libs.ktor.negotiation)
    implementation(libs.ktor.json)
    implementation(libs.ktor.encoding)
    implementation(libs.tubex)
    implementation(libs.newpipe)
    testImplementation(libs.junit)
    coreLibraryDesugaring(libs.desugaring)
}
