package selfpush.buildlogic

import com.android.build.api.dsl.CommonExtension
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalog
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// One place for the SDK levels. API 37 is Android 17; minSdk 29 is Android 10.
// Compose 1.13 needs compileSdk 37.1 or newer, so compile against 37.2.
internal const val COMPILE_SDK = 37
internal const val COMPILE_SDK_MINOR = 2
// Target Android 16, not 17: apps targeting API 37 can't see a text with a
// one-time code for three hours (SMS_RECEIVED is withheld and SMS store
// queries are filtered), which would defeat SMS sharing (T12). Keep this at 36
// unless Selfpush becomes the default SMS app or another exemption applies;
// see tasks/todo.md, T12.
internal const val TARGET_SDK = 36
internal const val MIN_SDK = 29
internal const val BUILD_TOOLS = "37.0.0"
internal val JAVA_VERSION = JavaVersion.VERSION_17

internal val Project.libs: VersionCatalog
    get() = extensions.getByType<VersionCatalogsExtension>().named("libs")

internal fun Project.configureAndroid(android: CommonExtension) {
    android.apply {
        compileSdk {
            version = release(COMPILE_SDK) { minorApiLevel = COMPILE_SDK_MINOR }
        }
        buildToolsVersion = BUILD_TOOLS
        defaultConfig.minSdk = MIN_SDK
        compileOptions.sourceCompatibility = JAVA_VERSION
        compileOptions.targetCompatibility = JAVA_VERSION
    }
    configureKotlin()
}

internal fun Project.configureKotlin() {
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.jvmTarget.set(JvmTarget.fromTarget(JAVA_VERSION.toString()))
    }
}
