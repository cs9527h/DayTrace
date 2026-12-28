plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.compose)
}
android {
    namespace = "io.daytrace.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "io.daytrace.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true; buildConfig = true }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["test"].java.srcDir("src/androidTest/java")
    testOptions { unitTests.isIncludeAndroidResources = true }
    lint { abortOnError = true }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(platform(libs.bom))
    listOf(libs.material, libs.icons, libs.activity, libs.fragment, libs.biometric, libs.runtime,
        libs.viewmodel, libs.coil, libs.exif, libs.document, libs.work, libs.coroutines).forEach { implementation(it) }
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.testcore)
    testImplementation(libs.ext)
    testImplementation(libs.uitest)
    androidTestImplementation(platform(libs.bom))
    androidTestImplementation(libs.runner)
    androidTestImplementation(libs.ext)
    androidTestImplementation(libs.uitest)
    debugImplementation(libs.uitestmanifest)
}
