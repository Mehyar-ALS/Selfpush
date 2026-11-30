plugins {
    alias(libs.plugins.selfpush.android.library)
}

android {
    namespace = "mby.selfpush.core.data"
}

dependencies {
    api(projects.core.model)
    implementation(projects.core.network)
    implementation(projects.core.database)
}
