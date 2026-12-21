plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.serialization)
}

android {
    namespace = "com.anki.loomi.network"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildFeatures { buildConfig = true }
    defaultConfig {
        minSdk = 26
        // 只允许内置公开服务或关闭，构建参数不能注入地址。
        val route = providers.gradleProperty("loomiTripRouting").orElse("osrm").get()
        buildConfigField("boolean", "TRAVEL_OSRM", (route == "osrm").toString())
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
