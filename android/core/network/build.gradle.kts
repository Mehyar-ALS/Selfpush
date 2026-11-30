plugins {
    alias(libs.plugins.selfpush.android.library)
    alias(libs.plugins.selfpush.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "mby.selfpush.core.network"
}

dependencies {
    api(projects.core.model)
    api(libs.okhttp)
    implementation(libs.okhttp.coroutines)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
