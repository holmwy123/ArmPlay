// LibretroDroid 0.14.0 (github.com/Swordfish90/LibretroDroid, GPL-3.0), brought into ArmPlay as source so ArmPlay can change it:
// ArmPlay's additions are NetPlay (cpp/netplay.h/.cpp, hooks in libretrodroid.cpp, JNI in libretrodroidjni.cpp / LibretroDroid.java).
// Its native code needs the Android NDK and CMake (Android Studio > Settings > Android SDK > SDK Tools).
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.swordfish.libretrodroid"
    compileSdk = 35

    defaultConfig {
        minSdk = 30
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild {
            cmake {
                // static C++ runtime like upstream; the policy flag lets newer CMake (4.x) build Oboe's old CMakeLists
                arguments += listOf("-DANDROID_STL=c++_static", "-DCMAKE_POLICY_VERSION_MINIMUM=3.5")
            }
        }
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }          // phones (the cores ArmPlay downloads are for these too)
    }

    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
