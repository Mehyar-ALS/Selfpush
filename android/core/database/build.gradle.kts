plugins {
    alias(libs.plugins.selfpush.android.library)
}

android {
    namespace = "mby.selfpush.core.database"
}

dependencies {
    api(projects.core.model)
}
