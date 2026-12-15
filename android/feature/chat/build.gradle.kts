plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.compose)
}

android {
    namespace = "com.anki.loomi.chat"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 26
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core:designsystem"))
    implementation(project(":core:sync"))
    implementation(project(":core:network"))
    implementation(libs.media)
    implementation(libs.player)
    implementation(project(":core:webrtc"))
    debugImplementation(libs.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.cortest)
}
