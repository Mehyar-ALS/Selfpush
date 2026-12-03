plugins {
    alias(libs.plugins.selfpush.jvm.library)
}

dependencies {
    implementation(libs.tink.android)
    testImplementation(libs.junit)
}
