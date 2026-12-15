plugins {
    alias(libs.plugins.library)
}

android {
    namespace = "com.anki.loomi.sync"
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
    implementation(project(":core:network"))
    api(project(":core:database"))
    implementation(project(":core:datastore"))
    implementation(project(":core:model"))
    api(libs.work)
    implementation(libs.lunar)
    testImplementation(libs.junit)
    testImplementation(libs.cortest)
}
