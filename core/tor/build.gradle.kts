/**
 * Tor, and nothing else: starting it, watching it, publishing an onion address, dialling
 * one. It depends on no other module here and knows nothing about who is using it, so an
 * app other than the walkie-talkie could use it too.
 *
 * The Tor program itself is the Briar project's build of the official source (BSD
 * licence, from Maven Central, all four ABIs, 64-bit ones 16 KB aligned). It is run as a
 * separate process, so the app needs `jniLibs.useLegacyPackaging = true` for the file to
 * exist on disk to be run.
 *
 * Beside it goes the Tor Project's lyrebird, from the same place, which Tor runs when it is
 * to be reached through a bridge: obfs4, Snowflake and meek are all in that one program. It is
 * under the BSD licence, but for `transports/meeklite` and `internal/x25519ell2` in it, which
 * are under GPL-3.0-or-later.
 *
 * Briar also publishes a ready-made controller, onionwrapper (GPL). It is not used: the
 * small part of it that is needed is written here.
 */
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

val torBinary: Configuration by configurations.creating { isTransitive = false }
val torNativeDir = layout.buildDirectory.dir("tor-native/jniLibs")

android {
    namespace = "dev.quantumfox.tor"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    sourceSets["main"].jniLibs.srcDir(torNativeDir)
}

dependencies {
    torBinary(libs.tor.android)
    torBinary(libs.lyrebird.android)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
}

// The jars hold <abi>/libtor.so and the like at their root rather than under lib/, where the Android
// plugin would look, so it is unpacked into a folder laid out the way it expects.
val unpackTor by tasks.registering(Sync::class) {
    from(torBinary.elements.map { jars -> jars.map { zipTree(it) } }) { include("*/libtor.so", "*/liblyrebird.so") }
    into(torNativeDir)
}
tasks.named("preBuild") { dependsOn(unpackTor) }
