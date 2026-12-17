package org.kmp.jni.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.testing.Test

/**
 * `org.kmp.jni` — builds a JNI native library with CMake for
 * Windows / Linux / macOS, natively or cross-compiled (Zig / MinGW).
 *
 * Registers:
 * - `downloadTargetOsJdkArchive` — downloads the target JDK headers;
 * - `buildNativeLib` — CMake configure + build, copies the library to
 *   [JniExtension.outputFolder].
 *
 * When the consuming project also has `run` (application plugin),
 * `test` (java plugin) or `jar` tasks, they are wired to depend on
 * `buildNativeLib`, and `run`/`test` get `java.library.path` pointing
 * at the output folder. Wiring uses `withType`/`matching`, so applying
 * this plugin to a project without those tasks does not fail.
 */
class JniPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        val extension = project.extensions.create("jni", JniExtension::class.java)
        extension.cmakeFolder.convention(
            project.layout.projectDirectory.dir("src/main/jni")
        )
        extension.buildType.convention("Release")
        extension.outputFolder.convention(
            project.layout.projectDirectory.dir("native")
        )
        extension.targetOs.convention(ToolchainSupport.hostOs())
        extension.jdkVersion.convention("17")
        extension.jdkUrls.convention(emptyMap())
        extension.forceZig.convention(true)

        val downloadTask = project.tasks.register(
            "downloadTargetOsJdkArchive",
            DownloadTargetOsJdkTask::class.java,
        ) { task ->
            task.group = "build setup"
            task.description =
                "Downloads the target-OS JDK archive and extracts its include/ folder for JNI headers."
            task.targetOs.convention(extension.targetOs)
            task.jdkVersion.convention(extension.jdkVersion)
            task.jdkUrls.convention(extension.jdkUrls)
            task.jdkDir.convention(
                project.layout.buildDirectory.dir(
                    extension.jdkVersion.map { version -> "JDK$version" }
                )
            )
        }

        val buildNativeLib = project.tasks.register(
            "buildNativeLib",
            BuildNativeLibTask::class.java,
        ) { task ->
            task.group = "build"
            task.description =
                "Builds the JNI native library using CMake (Zig/MinGW cross-compilation aware)."
            task.dependsOn(downloadTask)
            task.cmakeFolder.convention(extension.cmakeFolder)
            task.buildType.convention(extension.buildType)
            task.targetOs.convention(extension.targetOs)
            task.forceZig.convention(extension.forceZig)
            task.jdkIncludeDir.convention(
                downloadTask.flatMap { download ->
                    download.jdkDir.flatMap { jdkDir ->
                        extension.targetOs.map { target ->
                            jdkDir.dir("define/${ToolchainSupport.normalizeOs(target)}/include")
                        }
                    }
                }
            )
            task.cmakeBuildDir.convention(
                project.layout.buildDirectory.dir(
                    extension.targetOs.map { target ->
                        ".cxx/${ToolchainSupport.normalizeOs(target)}"
                    }
                )
            )
            task.toolchainExtractDir.convention(
                project.layout.buildDirectory.dir("jni-toolchains")
            )
            task.outputFolder.convention(extension.outputFolder)
        }

        // Safe wiring: only touches tasks that actually exist, whenever
        // they are created. The original script configured `jar`, `test`
        // and `run` unconditionally, which breaks without the
        // application/java plugins.
        project.tasks.withType(JavaExec::class.java).configureEach { task ->
            if (task.name == "run") {
                task.dependsOn(buildNativeLib)
                task.doFirst {
                    task.systemProperty(
                        "java.library.path",
                        extension.outputFolder.get().asFile.absolutePath,
                    )
                }
            }
        }
        project.tasks.withType(Test::class.java).configureEach { task ->
            task.dependsOn(buildNativeLib)
            task.doFirst {
                task.systemProperty(
                    "java.library.path",
                    extension.outputFolder.get().asFile.absolutePath,
                )
            }
        }
        project.tasks.matching { it.name == "jar" }.configureEach { task ->
            task.dependsOn(buildNativeLib)
        }
    }
}
