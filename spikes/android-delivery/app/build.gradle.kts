plugins {
    id("com.android.application")
}

// The repository's VERSION file is the only source of the version. Release
// tags must equal "v" + VERSION; the release workflow checks this.
val appVersion = rootProject.file("../../VERSION").readText().trim()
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

android {
    namespace = "io.selfpush.deliveryspike"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = appId
        minSdk = 29
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersion
    }

    signingConfigs {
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
        // A separate ID lets a debug build sit next to the release on one
        // phone; they use different signing keys.
        getByName("debug") {
            applicationIdSuffix = ".debug"
        }
        getByName("release") {
            signingConfig = signingConfigs.findByName("release")
        }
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
    implementation("org.unifiedpush.android:connector:3.3.6")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
}
