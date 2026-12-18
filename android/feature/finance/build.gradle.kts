plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.compose)
    alias(libs.plugins.serialization)
}

android {
    namespace = "com.anki.loomi.finance"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 26
    }
    buildFeatures { compose = true }
    testOptions.unitTests.isIncludeAndroidResources = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core:designsystem"))
    implementation(project(":core:sync"))
    implementation(project(":core:network"))
    debugImplementation(libs.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.cortest)
    testImplementation(libs.robolectric)
    testImplementation(libs.uitest)
    debugImplementation(libs.uitestmanifest)
}
