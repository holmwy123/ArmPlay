plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.armplay"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.armplay"
        minSdk = 30
        targetSdk = 35
        versionCode = 55
        versionName = "1.54"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }          // phones (as the emulator library)
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_static") } }
    }
    // ArmPlay's own small native library: the bridge to Discord's Social SDK (src/main/cpp)
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    // the Discord library is packed from its .aar; the copy CMake links against must not be packed a second time
    packaging { jniLibs { pickFirsts += listOf("**/libdiscord_partner_sdk.so") } }

    // Your own signing key, kept OUT of the project: put these four lines in  C:\Users\<you>\.gradle\gradle.properties
    //   ARMPLAY_STORE_FILE=D:/My Apps/ArmPlay/armplay.jks
    //   ARMPLAY_STORE_PASSWORD=...   ARMPLAY_KEY_ALIAS=armplay   ARMPLAY_KEY_PASSWORD=...
    // With them, Run from Android Studio and the release build are signed with the same key, so each installs over the other.
    // Without them (anyone else building ArmPlay) everything is signed with Android Studio's debug key.
    val ksFile = providers.gradleProperty("ARMPLAY_STORE_FILE").orNull
    signingConfigs {
        if (ksFile != null) create("armplay") {
            storeFile = file(ksFile)
            storePassword = providers.gradleProperty("ARMPLAY_STORE_PASSWORD").orNull
            keyAlias = providers.gradleProperty("ARMPLAY_KEY_ALIAS").orNull ?: "armplay"
            keyPassword = providers.gradleProperty("ARMPLAY_KEY_PASSWORD").orNull ?: storePassword
        }
    }

    buildTypes {
        debug {
            signingConfigs.findByName("armplay")?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("armplay") ?: signingConfigs.getByName("debug")   // installable straight from Android Studio
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

// Almost no libraries on purpose (plain Android keeps ArmPlay small and light on RAM). The two below are only for the
// built-in wireless-debugging helper: they pair with and talk to the phone's Wireless debugging, all inside ArmPlay.
dependencies {
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")     // adb's protocol and pairing
    implementation("com.google.zxing:core:3.5.3")                          // draws the PalPass friend QR code
    implementation("org.conscrypt:conscrypt-android:2.5.3")             // the TLS 1.3 that pairing needs
    // ArmPlay's own emulators: LibretroDroid runs libretro cores (downloaded the first time a console is played) inside ArmPlay.
    // It is GPL-3.0, like the cores (ArmPlay keeps its own copy in the libretrodroid folder): an ArmPlay built with it and given to others must be shared under the GPL too.
    implementation(project(":libretrodroid"))          // ArmPlay's own copy (from 0.14.0), with NetPlay added: see libretrodroid/build.gradle.kts
    implementation("androidx.activity:activity-ktx:1.9.3")              // the game screen's lifecycle (the emulator view follows it)
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")    // waiting for the game's first picture before putting it back where you left off
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // Discord's Social SDK (Rich Presence: "Playing ... on ArmPlay" on your Discord profile). From discord.com/developers, under Discord's own terms.
    // Not GPL: fine for your own use; before giving ArmPlay to others, check that it can be shipped together with the GPL emulator library.
    implementation(files("libs/discord_partner_sdk.aar"))
    implementation("androidx.browser:browser:1.8.0")                     // the Discord sign-in falls back to a browser tab when the Discord app isn't installed
}
