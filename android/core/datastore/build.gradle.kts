plugins {
    alias(libs.plugins.library)
}

android {
    namespace = "com.anki.loomi.datastore"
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
    implementation(project(":core:model"))
    implementation(libs.datastore)
    testImplementation(libs.junit)
    testImplementation(libs.cortest)
}
