plugins {
    alias(libs.plugins.selfpush.jvm.library)
}

dependencies {
    implementation(libs.tink)
    testImplementation(libs.junit)
}
