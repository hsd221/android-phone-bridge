buildscript {
    // 仅在本地或 CI 提供 google-services.json 且未显式禁用时才解析 Firebase 插件，避免影响无配置开源编译。
    val firebaseEnabled = file("app/google-services.json").isFile &&
        !providers.gradleProperty("disableFirebase").orNull.equals("true", ignoreCase = true)
    if (firebaseEnabled) {
        repositories {
            google()
            mavenCentral()
        }
        dependencies {
            classpath("com.google.gms:google-services:4.6.0")
            classpath("com.google.firebase:firebase-crashlytics-gradle:3.0.8")
        }
    }
}

plugins {
    id("com.android.application") version "8.9.2" apply false
    id("org.jetbrains.kotlin.android") version "2.1.20" apply false
}
