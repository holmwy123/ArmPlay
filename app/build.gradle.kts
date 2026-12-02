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

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")   // installable straight from Android Studio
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
