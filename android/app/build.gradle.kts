import java.util.Properties

plugins {
    alias(libs.plugins.application)
    alias(libs.plugins.compose)
}

android {
    namespace = "com.anki.loomi"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 26
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        applicationId = "com.anki.loomi"
        versionCode = 1
        versionName = "1.0"
    }
    packaging.resources {
        merges += "META-INF/services/**"
        excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1")
    }
    signingConfigs {
        create("release") {
            val props = Properties()
            val propsFile = rootProject.file("keystore.properties")
            if (propsFile.exists()) {
                propsFile.inputStream().use { props.load(it) }
            }
            val storePath = props.getProperty("storeFile")
            if (!storePath.isNullOrBlank()) {
                storeFile = rootProject.file(storePath)
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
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
    buildFeatures { compose = true }
    testOptions.unitTests.isIncludeAndroidResources = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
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
