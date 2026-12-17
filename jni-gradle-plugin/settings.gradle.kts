// Standalone settings so this module can be built/published on its own
// (JitPack: `./gradlew -p jni-gradle-plugin publishToMavenLocal`)
// and also consumed by the root build via pluginManagement.includeBuild.
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "jni-gradle-plugin"
