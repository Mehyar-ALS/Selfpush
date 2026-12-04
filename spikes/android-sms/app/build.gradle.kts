plugins {
    id("com.android.application")
}

// A disposable test app for T12. It uses only the platform APIs, so what it
// shows is what Android itself allows an app with SMS permissions to do.
android {
    namespace = "mby.selfpush.smsspike"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "mby.selfpush.smsspike"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
}
