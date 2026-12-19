plugins {
    // kotlin-dsl ties the embedded Kotlin version to the Gradle version
    // (Gradle 8.13 -> Kotlin 2.0.21), which keeps the plugin binary
    // compatible across Gradle 8.13 and 9.x without extra downloads.
    `kotlin-dsl`
    `java-gradle-plugin`
    `maven-publish`
}

// JitPack rewrites the published coordinates to
// com.github.CMingTseng.HelloWorldJNI:jni-gradle-plugin:<tag>;
// these values only matter for local publishing.
group = "org.kmp.jni"
version = "0.0.L"

gradlePlugin {
    plugins {
        create("jni") {
            id = "org.kmp.jni"
            implementationClass = "org.kmp.jni.gradle.JniPlugin"
            displayName = "JNI CMake plugin (Android/JVM desktop)"
            description =
                "Builds a JNI native library with CMake for Windows/Linux/macOS " +
                    "(native or cross-compiled via Zig/MinGW) and Android " +
                    "(via AGP externalNativeBuild), downloading the target " +
                    "JDK headers automatically on desktop."
        }
    }
}

publishing {
    publications {
        // java-gradle-plugin + maven-publish already create the plugin
        // publication and the plugin-marker publication; nothing extra
        // is needed for publishToMavenLocal / JitPack.
    }
}

kotlin {
    jvmToolchain(17)
}
