plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.anki.loomi.database"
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
    implementation(project(":core:datastore"))
    api(libs.room)
    implementation(libs.cipher)
    ksp(libs.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.cortest)
}
