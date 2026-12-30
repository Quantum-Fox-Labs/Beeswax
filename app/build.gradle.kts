import java.util.Properties

/**
 * Beeswax, the app that is installed.
 *
 * A thin wrapper: the walkie-talkie itself is the `:walkie` library and the Tor it runs over is
 * `:core:tor`. This module gives them an icon, a name and a way in.
 *
 * The applicationId is what a phone knows the app by. Changing it makes a different app, with
 * none of the old one's contacts.
 */
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// The key is on the computer of whoever makes the releases, never in the repository. Without it
// a release build comes out unsigned, for F-Droid or anybody else to sign.
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val hasReleaseKey = keystoreProperties.getProperty("storeFile")?.let {
    rootProject.file(it).exists()
} == true

android {
    namespace = "app.quantumfox.beeswax"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.quantumfox.beeswax"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
        release {
            // Only to leave out the parts of Bouncy Castle that nothing uses; the rules in
            // the file keep everything else as it was written.
            isMinifyEnabled = true
            proguardFiles("proguard-rules.pro")
            // The commit would go into the app otherwise, or an error where there is no usual
            // clone, and the same source would come out different.
            vcsInfo.include = false
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    // Otherwise the app carries a list of its libraries that is encrypted for Google, and that
    // nobody else can read.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        // Tor is a program the app runs, so it has to exist as a file on the phone.
        jniLibs {
            useLegacyPackaging = true
            // As they come from Maven Central, whether this computer has an NDK to strip them
            // with or not, so that everybody's build comes out the same.
            keepDebugSymbols += "**/*.so"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":walkie"))
    // The manifest names WalkieActivity, and lint can only tell that it is an activity if it
    // can see what it extends.
    implementation(libs.androidx.appcompat)
}
