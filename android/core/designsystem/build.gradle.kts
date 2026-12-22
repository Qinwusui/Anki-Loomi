plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.compose)
}

android {
    namespace = "com.anki.loomi.designsystem"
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
    api(project(":core:model"))
    api(platform(libs.bom))
    api(libs.composeui)
    api(libs.material)
    api(libs.icons)
    api(libs.preview)
    api(libs.lc)
    api(libs.koincompose)
    api(libs.activity)
    api(libs.foundation)
    implementation(libs.haze)
    implementation(libs.markdown)
    implementation(libs.mdtheme)
    api(libs.coil)
    implementation(libs.coilnet)
    implementation(libs.coilgif)
    implementation(libs.coilvideo)
    implementation(libs.media)
    implementation(libs.player)
    api(libs.hazeblur)
    debugImplementation(libs.tooling)
    debugImplementation(libs.uitestmanifest)
    testImplementation(libs.junit)
    testImplementation(libs.cortest)
    testImplementation(libs.robolectric)
    testImplementation(libs.uitest)
}
