plugins {
    alias(libs.plugins.selfpush.android.library)
    alias(libs.plugins.selfpush.hilt)
    alias(libs.plugins.room3)
}

android {
    namespace = "mby.selfpush.core.database"
}

// Exported schemas are checked in; later versions need them for migrations.
room3 {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    api(projects.core.model)
    api(libs.room3.runtime)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.sqlite.framework)
    ksp(libs.room3.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}