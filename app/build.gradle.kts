plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.compose)
}
val profile = providers.gradleProperty("daytraceProfile")
    .orElse(rootProject.file("scripts/build-capability-profile").readText().trim()).get()
require(profile in setOf("offline", "experimental-sync")) {
    "Unsupported profile. sync-release is locked pending independent security and deployment approval."
}
val network = profile == "experimental-sync"
android {
    namespace = "io.daytrace.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "io.daytrace.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 23
        buildConfigField("boolean", "SYNC_AVAILABLE", network.toString())
        versionName = "0.2.12"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets["release"].manifest.srcFile("src/$profile/AndroidManifest.xml")
    if (!network) sourceSets["debug"].manifest.srcFile("src/offline/AndroidManifest.xml")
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
    if (providers.gradleProperty("paired").orNull == "true") {
        require(network)
        sourceSets["androidTest"].java.srcDir("src/paired/java")
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    lint { abortOnError = true }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(libs.okhttp)
    implementation(platform(libs.bom))
    listOf(libs.material, libs.activity, libs.fragment, libs.biometric,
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
