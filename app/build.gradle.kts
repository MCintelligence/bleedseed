import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing: keystore/bleedseed.jks plus keystore/keystore.properties (both kept OUT of git).
// keystore.properties holds: storePassword=…, keyAlias=bleedseed, keyPassword=…
// KEEP THE KEY SAFE. Android only installs an update over BleedSeed if it is signed with this exact
// file. Lose it and every later version needs a reinstall (which wipes the vault).
val keyProps = Properties().apply {
    val f = rootProject.file("keystore/keystore.properties"); if (f.exists()) f.inputStream().use { this.load(it) }
}
val hasKey = rootProject.file("keystore/bleedseed.jks").exists() && keyProps.getProperty("storePassword") != null
if (!hasKey) logger.warn("BleedSeed: keystore/bleedseed.jks or keystore/keystore.properties missing. " +
    "This build will NOT install over your BleedSeed.")

android {
    namespace = "com.sloplvi.vault"
    compileSdk = 36

    defaultConfig {
        // 3.0 has a new app id so it installs next to 2.0 (whose signing key was lost) and its files can move across.
        applicationId = "com.sloplvi.bleedseed2"
        minSdk = 29
        targetSdk = 36
        versionCode = 36
        versionName = "3.9.1"
    }

    signingConfigs {
        if (hasKey) create("bleedseed") {
            storeFile = rootProject.file("keystore/bleedseed.jks")
            storePassword = keyProps.getProperty("storePassword")
            keyAlias = keyProps.getProperty("keyAlias", "bleedseed")
            keyPassword = keyProps.getProperty("keyPassword", keyProps.getProperty("storePassword"))
        }
    }

    buildTypes {
        // The debug build is the one installed. It stays debuggable on purpose: that is what lets a
        // rescue tool (run-as) bring the icon back if the phone ever stops opening BleedSeed.
        debug { if (hasKey) signingConfig = signingConfigs.getByName("bleedseed") }
        release {
            if (hasKey) signingConfig = signingConfigs.getByName("bleedseed")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources {
        // keep the editor's model and runtime files uncompressed so they load fast
        noCompress += listOf("wasm", "onnx", "woff2")
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // use a pre-downloaded Android runtime if one is there (CI or offline machines)
                if (file("/opt/robolectric-deps").exists()) {
                    it.systemProperty("robolectric.offline", "true")
                    it.systemProperty("robolectric.dependency.dir", "/opt/robolectric-deps")
                }
            }
        }
    }
    packaging { resources { excludes += listOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin", "kotlin-tooling-metadata.json") } }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.webkit:webkit:1.14.0")

    // Screenshot checks of the real screens, rendered off-device
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
}
