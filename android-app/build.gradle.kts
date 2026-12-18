plugins {
    // Same plugin as the desktop example, consumed from JitPack.
    // In an Android project it auto-configures
    // android.externalNativeBuild.cmake (path + version) instead of
    // running the desktop buildNativeLib task.
    // IMPORTANT: org.kmp.jni must be applied BEFORE the Android
    // plugin, so its afterEvaluate correction runs before AGP locks
    // its DSL (AgpDslLockedException).
    id("org.kmp.jni") version "0.0.J"
    alias(libs.plugins.android.application)
}

android {
    namespace = "org.kmp.jni.android"
    compileSdk = 35
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "org.kmp.jni.android"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "0.0.I"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

jni {
    // Reuse the desktop example's native sources: same CMakeLists.txt
    // and HelloWorld.cpp build libHelloWorld.so per ABI via the NDK.
    cmakeFolder.set(layout.projectDirectory.dir("../app/src/main/jni"))
    // androidCmakeVersion defaults to "3.22.1".
}
