/**
 * The walkie-talkie, as a library: push to talk between two people over one connection
 * that stays open, through Tor, with nothing in the middle that belongs to anybody.
 *
 * It depends on `:core:tor` and on nothing else in this project, on purpose. The app
 * people install is `:app`, which is an icon and a name around WalkieActivity.
 *
 *   core/   who, the handshake, the link, the reconnecting. No Android; tested on a laptop.
 *   audio/  microphone, Opus, loudspeaker.
 *   video/  the camera.
 *   ui/     the screens.
 */
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.quantumfox.walkie"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true }
    resourcePrefix = "wk_"
}

dependencies {
    implementation(project(":core:tor"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime)
    // The app lock: asks for the fingerprint or PIN in the phone's own way.
    implementation(libs.androidx.biometric)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.concentus)
    // For ML-KEM alone. It is 8 MB whole; the app that is built from this keeps what is used.
    implementation(libs.bouncycastle)
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
    // The real org.json: the one in the Android SDK jar is a stub that throws.
    testImplementation("org.json:json:20240303")
}
