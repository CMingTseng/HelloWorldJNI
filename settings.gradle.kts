enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    // Local development: resolve the org.kmp.jni plugin from the
    // jni-gradle-plugin module in this repo. External consumers get the
    // same plugin from JitPack instead (see README).
    includeBuild("jni-gradle-plugin")
    repositories {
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
