plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.serialization)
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
    // 随包分发模型，避免首次处理敏感图像时依赖 Play 服务下载。
    implementation(libs.image.exif)
    implementation(libs.mlkit.chinese)
    implementation(libs.mlkit.face)
    implementation(libs.mlkit.codes)
    implementation(libs.mlkit.labels)
    testImplementation(libs.junit)
    testImplementation(libs.cortest)
}
