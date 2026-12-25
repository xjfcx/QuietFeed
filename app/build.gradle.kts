plugins {
    id("com.android.application") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.2.21"
}
android {
    namespace = "dev.quietfeed"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.quietfeed"
        minSdk = 26
        targetSdk = 36
        versionCode = 7
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies { compileOnly(project(":api-stubs")) }