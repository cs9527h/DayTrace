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
        versionCode = 7
        versionName = "0.1.6"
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
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // 桌面 JVM 上 WebDAV PROPFIND 等非标准 HTTP 方法经反射设置
        // HttpURLConnection.method，需要打开 java.net 包。
        unitTests.all {
            it.jvmArgs("--add-opens", "java.base/java.net=ALL-UNNAMED")
        }
    }
    lint { abortOnError = true }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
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
