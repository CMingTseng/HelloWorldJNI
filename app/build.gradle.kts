plugins {
    application
    alias(libs.plugins.kotlin.jvm)
    // JNI native build logic lives in the jni-gradle-plugin module,
    // consumed here from JitPack (see settings.gradle.kts
    // resolutionStrategy) at the published test version.
    id("org.kmp.jni") version "0.0.M"
}

application {
    mainClass.set("org.kmp.jni.HelloWorld")
}

jni {
    // Defaults shown explicitly; every value can be omitted.
    cmakeFolder.set(layout.projectDirectory.dir("src/main/jni"))
    buildType.set("Release")
    outputFolder.set(layout.projectDirectory.dir("native"))
    // targetOs defaults to the host OS. Set it to cross-compile, e.g.:
    // targetOs.set("linux")   // "windows" | "linux" | "macos"
    // jdkVersion defaults to "17" (Adoptium latest GA headers);
    // set e.g. "21" / "25" / "27" here, or pass -Pjni.jdkVersion=21.
    // jdkVersion.set("17")
    // jdkUrls can override the generated Temurin download URLs per OS.
    forceZig.set(true)
}

dependencies {
    testImplementation(kotlin("test"))
}
