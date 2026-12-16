plugins {
    alias(libs.plugins.selfpush.android.application)
    alias(libs.plugins.selfpush.android.compose)
    alias(libs.plugins.selfpush.hilt)
    alias(libs.plugins.kotlin.serialization)
}

// The repository's VERSION file is the only source of the version. Release
// tags must equal "v" + VERSION; the release workflow checks this.
val appVersion = rootProject.file("../VERSION").readText().trim()
val versionParts = Regex("""(\d+)\.(\d+)\.(\d+)""").matchEntire(appVersion)
    ?.groupValues?.drop(1)?.map(String::toInt)
    ?: error("VERSION must be MAJOR.MINOR.PATCH, not '$appVersion'")
val (major, minor, patch) = versionParts
require(minor < 1000 && patch < 1000) { "MINOR and PATCH must be below 1000" }
// Android installs only increasing version codes, so derive one from VERSION.
val appVersionCode = major * 1_000_000 + minor * 1_000 + patch
require(appVersionCode > 0) { "VERSION must be above 0.0.0" }

val appId = providers.gradleProperty("selfpush.applicationId").get()

// Release builds are signed only when the release workflow provides the key.
val releaseKeystore = providers.environmentVariable("SELFPUSH_RELEASE_KEYSTORE")
val releasePassword = providers.environmentVariable("SELFPUSH_RELEASE_KEYSTORE_PASSWORD")
// CI signs debug builds with one shared key so a new build installs as an
// update. Without it the build tools use this machine's own debug key.
val debugKeystore = providers.environmentVariable("SELFPUSH_DEBUG_KEYSTORE")

android {
    namespace = "mby.selfpush"

    defaultConfig {
        applicationId = appId
        versionCode = appVersionCode
        versionName = appVersion
    }

    // BuildConfig.DEBUG lets debug builds enroll against a plain-HTTP server on the LAN.
    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        if (debugKeystore.isPresent) {
            getByName("debug") {
                storeFile = file(debugKeystore.get())
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        if (releaseKeystore.isPresent) {
            create("release") {
                storeFile = file(releaseKeystore.get())
                storePassword = releasePassword.get()
                keyAlias = "selfpush"
                keyPassword = releasePassword.get()
            }
        }
    }

    buildTypes {
        // ".dev", not ".debug": the delivery spike's debug build already
        // uses mby.selfpush.debug, and both should fit on one phone.
        getByName("debug") {
            applicationIdSuffix = ".dev"
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release")
        }
    }
}

dependencies {
    implementation(projects.core.model)
    implementation(projects.core.data)
    implementation(projects.core.push)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.material3.navigation.suite)
    implementation(libs.compose.material3.adaptive.navigation3)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.glance.material3)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.kotlinx.serialization.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    testImplementation(libs.junit)
}
