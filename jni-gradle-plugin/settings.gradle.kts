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

// The included build does NOT inherit the root build's
// dependencyResolutionManagement, so declare repositories here too:
// kotlin-dsl adds kotlin-stdlib/kotlin-reflect dependencies, and
// without repositories compileKotlin fails with
// "Cannot resolve external dependency ... because no repositories are defined".
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
