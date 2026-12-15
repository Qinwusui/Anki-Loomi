plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.serialization)
}

android {
    namespace = "com.anki.loomi.model"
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
    api(libs.runtime)
    api(libs.viewmodel)
    api(libs.koin)
    api(libs.coroutines)
    api(libs.json)
    api(libs.immutable)
    api(libs.splash)
    testImplementation(libs.junit)
    testImplementation(libs.cortest)
}
