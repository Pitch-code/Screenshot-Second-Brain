plugins {
    alias(libs.plugins.shelfie.android.feature)
}

android {
    namespace = "com.shelfie.feature.cleanup"
}

dependencies {
    implementation(projects.core.media)

    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.room.testing)
}
