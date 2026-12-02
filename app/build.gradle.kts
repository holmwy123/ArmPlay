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
        versionCode = 16
        versionName = "1.15"
    }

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
    implementation("org.conscrypt:conscrypt-android:2.5.3")             // the TLS 1.3 that pairing needs
}
