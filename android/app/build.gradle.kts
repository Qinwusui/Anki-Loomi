import java.util.Properties

plugins {
    alias(libs.plugins.application)
    alias(libs.plugins.compose)
    alias(libs.plugins.serialization)
}

// 每次正式归档提供唯一基准标识，补丁构建从归档中恢复。
val baselineId = providers.gradleProperty("loomiBase").orElse("local-3").get()
require(baselineId.matches(Regex("[A-Za-z0-9_-]{1,80}")))
val baselineDir = providers.gradleProperty("loomiMapping").orNull?.let { file(it) }

android {
    namespace = "com.anki.loomi"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 26
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        applicationId = "com.anki.loomi"
        versionCode = 7
        versionName = "1.1.5"
        if (providers.gradleProperty("loomiArm64").isPresent) ndk.abiFilters += "arm64-v8a"
    }
    packaging.resources {
        merges += "META-INF/services/**"
        excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1")
    }
    signingConfigs {
        create("release") {
            val props = Properties()
            val propsFile = providers.environmentVariable("LOOMI_KEYSTORE_PROPERTIES").orNull?.let { file(it) }
                ?: rootProject.file("../keystore.properties").takeIf { it.isFile }
                ?: rootProject.file("keystore.properties")
            if (propsFile.exists()) {
                propsFile.inputStream().use { props.load(it) }
            }
            val storePath = props.getProperty("storeFile")
            if (!storePath.isNullOrBlank()) {
                storeFile = propsFile.parentFile.resolve(storePath)
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        configureEach {
            val id = "loomi-$name-$baselineId"
            manifestPlaceholders["tinkerId"] = id
            buildConfigField("String", "TINKER_ID", "\"$id\"")
        }
        release {
            baselineDir?.let { proguardFile(it.resolve("apply.pro")) }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val relSigning = signingConfigs.getByName("release")
            if (relSigning.storeFile != null) {
                signingConfig = relSigning
            }
        }
    }
    androidResources {
        baselineDir?.let { additionalParameters += listOf("--stable-ids", it.resolve("ids.txt").absolutePath) }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions.unitTests.isIncludeAndroidResources = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.tinker)
    implementation(libs.protobuf)
    implementation(libs.okhttp)
    implementation(libs.json)
    implementation(project(":core:model"))
    implementation(project(":core:designsystem"))
    implementation(project(":core:datastore"))
    implementation(project(":core:database"))
    implementation(project(":core:network"))
    implementation(project(":core:webrtc"))
    implementation(project(":core:sync"))
    implementation(project(":feature:auth"))
    implementation(project(":feature:home"))
    implementation(project(":feature:decision"))
    implementation(project(":feature:chat"))
    implementation(project(":feature:plaza"))
    implementation(project(":feature:finance"))
    implementation(project(":feature:anniversary"))
    implementation(project(":feature:settings"))
    implementation(libs.nav)
    implementation(libs.navvm)
    implementation(libs.glance)
    implementation(libs.work)
    debugImplementation(libs.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.mockito)
    testImplementation(libs.robolectric)
    testImplementation(libs.uitest)
    androidTestImplementation(libs.androidjunit)
    androidTestImplementation(platform(libs.bom))
    androidTestImplementation(libs.uitest)
    debugImplementation(libs.uitestmanifest)
    androidTestImplementation(libs.testrunner)
    androidTestImplementation(libs.cortest)
    testImplementation(libs.cortest)
    testImplementation(libs.ktormock)
}
