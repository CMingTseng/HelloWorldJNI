package org.kmp.jni.gradle

import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.testing.Test
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * `org.kmp.jni` — builds a JNI native library with CMake for
 * Windows / Linux / macOS (desktop JVM) and Android.
 *
 * Desktop JVM: registers
 * - `downloadTargetOsJdkArchive` — downloads the target JDK headers;
 * - `buildNativeLib` — CMake configure + build, copies the library to
 *   [JniExtension.outputFolder].
 *
 * When the consuming project also has `run` (application plugin),
 * `test` (java plugin) or `jar` tasks, they are wired to depend on
 * `buildNativeLib`, and `run`/`test` get `java.library.path` pointing
 * at the output folder. Wiring uses `withType`/`matching`, so applying
 * this plugin to a project without those tasks does not fail.
 *
 * Android: when `com.android.application` or `com.android.library`
 * is also applied (in either order), the plugin instead points AGP's
 * `externalNativeBuild.cmake` at `CMakeLists.txt` inside
 * [JniExtension.cmakeFolder] and lets AGP/NDK build the `.so` per ABI.
 * The desktop tasks are skipped in Android projects. The AGP
 * extension is manipulated reflectively, so this plugin has no
 * compile-time (or runtime) dependency on a specific AGP version.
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
        extension.androidCmakeVersion.convention("3.22.1")

        // Explicit Action objects everywhere below: the kotlin-dsl
        // sam-with-receiver compiler plugin turns Action lambdas into
        // receiver lambdas (no `it`, no explicit parameter), so plain
        // SAM lambda syntax does not compile in this module.

        // Android projects must not run the desktop tasks: AGP builds
        // the native library itself via externalNativeBuild.
        val notAndroid = object : Spec<Task> {
            override fun isSatisfiedBy(task: Task): Boolean = !isAndroidProject(project)
        }

        val downloadTask = project.tasks.register(
            "downloadTargetOsJdkArchive",
            DownloadTargetOsJdkTask::class.java,
            object : Action<DownloadTargetOsJdkTask> {
                override fun execute(task: DownloadTargetOsJdkTask) {
                    task.setGroup("build setup")
                    task.setDescription(
                        "Downloads the target-OS JDK archive and extracts its include/ folder for JNI headers."
                    )
                    task.onlyIf(notAndroid)
                    task.targetOs.convention(extension.targetOs)
                    task.jdkVersion.convention(extension.jdkVersion)
                    task.jdkUrls.convention(extension.jdkUrls)
                    task.jdkDir.convention(
                        project.layout.buildDirectory.dir(
                            extension.jdkVersion.map { version -> "JDK$version" }
                        )
                    )
                }
            },
        )

        val buildNativeLib = project.tasks.register(
            "buildNativeLib",
            BuildNativeLibTask::class.java,
            object : Action<BuildNativeLibTask> {
                override fun execute(task: BuildNativeLibTask) {
                    task.setGroup("build")
                    task.setDescription(
                        "Builds the JNI native library using CMake (Zig/MinGW cross-compilation aware)."
                    )
                    task.onlyIf(notAndroid)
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
            },
        )

        // Safe wiring: only touches tasks that actually exist, whenever
        // they are created. Android projects are excluded: AGP's Test
        // tasks (testDebugUnitTest etc.) must not depend on the
        // desktop native build.
        project.tasks.withType(JavaExec::class.java).configureEach(
            object : Action<JavaExec> {
                override fun execute(task: JavaExec) {
                    if (task.name == "run" && !isAndroidProject(project)) {
                        task.dependsOn(buildNativeLib)
                        task.doFirst(object : Action<Task> {
                            override fun execute(it: Task) {
                                task.systemProperty(
                                    "java.library.path",
                                    extension.outputFolder.get().asFile.absolutePath,
                                )
                            }
                        })
                    }
                }
            },
        )
        project.tasks.withType(Test::class.java).configureEach(
            object : Action<Test> {
                override fun execute(task: Test) {
                    if (!isAndroidProject(project)) {
                        task.dependsOn(buildNativeLib)
                        task.doFirst(object : Action<Task> {
                            override fun execute(it: Task) {
                                task.systemProperty(
                                    "java.library.path",
                                    extension.outputFolder.get().asFile.absolutePath,
                                )
                            }
                        })
                    }
                }
            },
        )
        project.tasks.matching(object : Spec<Task> {
            override fun isSatisfiedBy(task: Task): Boolean = task.name == "jar"
        }).configureEach(object : Action<Task> {
            override fun execute(task: Task) {
                if (!isAndroidProject(project)) {
                    task.dependsOn(buildNativeLib)
                }
            }
        })

        // Android integration, regardless of plugin application order.
        var androidConfigured = false
        val onAndroidPlugin = object : Action<Plugin<*>> {
            override fun execute(plugin: Plugin<*>) {
                if (androidConfigured) return
                androidConfigured = true
                // Configure immediately with current extension values
                // so AGP sees a non-null externalNativeBuild.cmake.path
                // when it creates its native build tasks, then again in
                // afterEvaluate once the user's jni { } block (which
                // runs after the plugins block) has set final values.
                // The second pass only overwrites values this plugin
                // itself set in the first pass.
                val earlyPath = File(
                    extension.cmakeFolder.get().asFile, "CMakeLists.txt"
                )
                val earlyVersion = extension.androidCmakeVersion.get()
                configureAndroidExternalNativeBuild(
                    project, extension, requireCMakeLists = false,
                    pluginSetPath = null, pluginSetVersion = null,
                )
                project.afterEvaluate(object : Action<Project> {
                    override fun execute(evaluated: Project) {
                        configureAndroidExternalNativeBuild(
                            evaluated, extension,
                            requireCMakeLists = true, pluginSetPath = earlyPath,
                            pluginSetVersion = earlyVersion,
                        )
                    }
                })
            }
        }
        project.plugins.withId("com.android.application", onAndroidPlugin)
        project.plugins.withId("com.android.library", onAndroidPlugin)
    }

    private fun isAndroidProject(project: Project): Boolean =
        project.plugins.hasPlugin("com.android.application") ||
            project.plugins.hasPlugin("com.android.library")

    /**
     * Points AGP's `externalNativeBuild.cmake` at the CMakeLists.txt in
     * [JniExtension.cmakeFolder], via reflection so no AGP version is
     * baked into this plugin. Values the user already set explicitly
     * in their `android { }` block are left untouched.
     */
    private fun configureAndroidExternalNativeBuild(
        project: Project,
        extension: JniExtension,
        requireCMakeLists: Boolean,
        pluginSetPath: File?,
        pluginSetVersion: String?,
    ) {
        val cmakeLists = File(extension.cmakeFolder.get().asFile, "CMakeLists.txt")
        if (requireCMakeLists && !cmakeLists.isFile) {
            throw GradleException(
                "[org.kmp.jni] Android externalNativeBuild: CMakeLists.txt not found at " +
                    "${cmakeLists.absolutePath}. Set jni.cmakeFolder to the directory " +
                    "containing your CMakeLists.txt."
            )
        }
        try {
            val androidExtension = project.extensions.findByName("android")
                ?: throw GradleException(
                    "[org.kmp.jni] Android plugin detected but no 'android' extension " +
                        "found on project '${project.path}'."
                )
            val externalNativeBuild = invokeGetter(androidExtension, "getExternalNativeBuild")
            val cmake = invokeGetter(externalNativeBuild, "getCmake")

            val currentPath = invokeGetterOrNull(cmake, "getPath") as File?
            // Set when unset, or when the current value is the one this
            // plugin set early (before jni { } ran) and jni.cmakeFolder
            // has since changed. A path the user set explicitly in
            // android { } is never overwritten.
            if (currentPath == null || currentPath == pluginSetPath) {
                cmake.javaClass
                    .getMethod("setPath", File::class.java)
                    .invoke(cmake, cmakeLists)
            }
            val currentVersion = invokeGetterOrNull(cmake, "getVersion") as String?
            if (currentVersion.isNullOrBlank() || currentVersion == pluginSetVersion) {
                cmake.javaClass
                    .getMethod("setVersion", String::class.java)
                    .invoke(cmake, extension.androidCmakeVersion.get())
            }
            project.logger.lifecycle(
                "[org.kmp.jni] Android externalNativeBuild.cmake: " +
                    "path=${currentPath ?: cmakeLists}, " +
                    "version=${currentVersion ?: extension.androidCmakeVersion.get()}"
            )
        } catch (e: GradleException) {
            throw e
        } catch (e: InvocationTargetException) {
            throw GradleException(
                "[org.kmp.jni] Failed to configure Android externalNativeBuild.cmake " +
                    "via reflection (AGP API may have changed): ${e.targetException}",
                e.targetException,
            )
        } catch (e: ReflectiveOperationException) {
            throw GradleException(
                "[org.kmp.jni] Failed to configure Android externalNativeBuild.cmake " +
                    "via reflection (AGP API may have changed): $e",
                e,
            )
        }
    }

    private fun invokeGetter(target: Any, methodName: String): Any =
        invokeGetterOrNull(target, methodName)
            ?: throw GradleException(
                "[org.kmp.jni] Android extension $methodName() returned null; " +
                    "cannot configure externalNativeBuild.cmake."
            )

    private fun invokeGetterOrNull(target: Any, methodName: String): Any? =
        target.javaClass.getMethod(methodName).invoke(target)
}
