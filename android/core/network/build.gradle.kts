plugins {
    alias(libs.plugins.selfpush.android.library)
}

android {
    namespace = "mby.selfpush.core.network"
}

dependencies {
    api(projects.core.model)
}
