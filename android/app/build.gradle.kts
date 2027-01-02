plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val firebaseEnabled = file("google-services.json").isFile &&
    !providers.gradleProperty("disableFirebase").orNull.equals("true", ignoreCase = true)
if (firebaseEnabled) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
}

android {
    namespace = "io.github.hsd221.phonebridge"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.hsd221.phonebridge"
        minSdk = 30
        targetSdk = 35
        versionCode = 23
        versionName = "0.4.2-pre.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { aidl = true; buildConfig = true }
    sourceSets.getByName("main") {
        java.srcDir(if (firebaseEnabled) "src/firebase/java" else "src/noFirebase/java")
    }
    val releaseKeystore = providers.environmentVariable("PHONE_BRIDGE_KEYSTORE")
    if (releaseKeystore.isPresent) {
        signingConfigs {
            create("distribution") {
                storeFile = file(releaseKeystore.get())
                storePassword = providers.environmentVariable("PHONE_BRIDGE_STORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("PHONE_BRIDGE_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("PHONE_BRIDGE_KEY_PASSWORD").get()
            }
        }
        buildTypes.getByName("release") { signingConfig = signingConfigs.getByName("distribution") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = true; checkReleaseBuilds = true }
}

dependencies {
    implementation("androidx.core:core:1.17.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.commonmark:commonmark:0.33.0")
    implementation("com.google.zxing:core:3.5.4")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    if (firebaseEnabled) {
        // 仅接入 Crashlytics（崩溃/ANR），不引入 Analytics 或 AD_ID 依赖。
        implementation(platform("com.google.firebase:firebase-bom:35.3.0"))
        implementation("com.google.firebase:firebase-crashlytics")
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
