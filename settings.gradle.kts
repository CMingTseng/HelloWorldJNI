enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    // The app consumes the org.kmp.jni plugin from JitPack, exactly
    // like an external consumer would, so cloning this repo and
    // running :app:run verifies the published artifact end to end.
    // (For local plugin development, swap this back to
    // includeBuild("jni-gradle-plugin") and drop the version in
    // app/build.gradle.kts.)
    repositories {
        maven { url = uri("https://jitpack.io") }
        // Keep this list minimal. The previous template listed a dozen
        // extra repositories (aliyun mirrors, jitpack, xposed, huawei,
        // commonsware, a raw.githubusercontent repo, and one URL with a
        // stray trailing quote). Every plugin/dependency resolution had
        // to walk that list, and a slow or dead repository can stall or
        // fail the whole build (CI included). Everything this build
        // actually uses (Kotlin JVM, foojay-resolver) is on the Gradle
        // Plugin Portal / Maven Central; google() is kept for the
        // future Android module.
        gradlePluginPortal()
        mavenCentral()
        google()
    }
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "org.kmp.jni") {
                useModule("com.github.CMingTseng.HelloWorldJNI:jni-gradle-plugin:${requested.version}")
            }
        }
    }
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}

plugins {
    // Provisions a JDK 17 toolchain when the machine running Gradle
    // does not have one (jni-gradle-plugin declares jvmToolchain(17)).
    // On CI the runner already provides Temurin 17, so this is a no-op
    // there; it only costs one plugin-portal resolution.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "HelloWorldJNI"
include(":app")
include(":android-app")
