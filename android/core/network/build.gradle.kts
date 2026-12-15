plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.serialization)
}

android {
    namespace = "com.anki.loomi.network"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core:model"))
    implementation(libs.ktor)
    implementation(libs.ws)
    implementation(libs.okhttp)
    testImplementation(libs.ktormock)
    testImplementation(libs.junit)
    testImplementation(libs.cortest)
}
