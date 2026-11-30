plugins {
    alias(libs.plugins.selfpush.android.library)
    alias(libs.plugins.selfpush.hilt)
}

android {
    namespace = "mby.selfpush.core.push"
}

dependencies {
    implementation(projects.core.data)
    implementation(libs.unifiedpush.connector)
}
