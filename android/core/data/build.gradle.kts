plugins {
    alias(libs.plugins.selfpush.android.library)
    alias(libs.plugins.selfpush.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "mby.selfpush.core.data"
}

dependencies {
    api(projects.core.model)
    api(libs.kotlinx.coroutines.core)
    implementation(projects.core.network)
    // Pairing types hold crypto objects; callers only pass them back.
    api(projects.core.crypto)
    implementation(projects.core.database)
    implementation(libs.androidx.datastore)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
