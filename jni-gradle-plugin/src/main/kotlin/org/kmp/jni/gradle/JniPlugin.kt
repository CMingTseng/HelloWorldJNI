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
 * is also applied, the plugin instead points AGP's
 * `externalNativeBuild.cmake` at `CMakeLists.txt` inside
 * [JniExtension.cmakeFolder] and lets AGP/NDK build the `.so` per ABI.
 * The desktop tasks are skipped in Android projects. The AGP
 * extension is manipulated reflectively, so this plugin has no
 * compile-time (or runtime) dependency on a specific AGP version.
 *
 * IMPORTANT (Android): apply `org.kmp.jni` BEFORE the Android plugin
 * in the `plugins { }` block. AGP locks its DSL
 * (AgpDslLockedException) once its own afterEvaluate has read
 * externalNativeBuild.cmake.path to configure the project; this
 * plugin registers its afterEvaluate correction at apply time, so it
 * only runs before AGP's lock when it is applied first. Applied
 * after AGP, the correction still works when the early-set values
 * already match the final jni { } values, and otherwise fails with
 * an explanatory GradleException.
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
        // Gradle properties (-Pjni.targetOs=macos etc.) act as
        // conventions so CI / command-line cross-compiles do not
        // need build-script edits; an explicit jni { } value wins.
        extension.targetOs.convention(
            project.findProperty("jni.targetOs")?.toString()
                ?: ToolchainSupport.hostOs()
        )
        extension.targetArch.convention(
            project.findProperty("jni.targetArch")?.toString() ?: "x86_64"
        )
        // -Pjni.targets=windows,linux,macos:aarch64 for CI /
        // command-line multi-target builds; empty = single target.
        extension.targets.convention(
            project.findProperty("jni.targets")?.toString()
                ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?: emptyList()
        )
        project.findProperty("jni.appleSdkPath")?.toString()
            ?.takeIf { it.isNotBlank() }?.let { sdkPath ->
                val sdkDir = project.objects.directoryProperty()
                sdkDir.set(File(sdkPath))
                extension.appleSdkPath.convention(sdkDir)
            }
        // -Pjni.jdkVersion=21 etc. picks the target JDK header
        // version (Adoptium latest GA of that feature version);
        // an explicit jni { } value wins.
        extension.jdkVersion.convention(
            project.findProperty("jni.jdkVersion")?.toString() ?: "17"
        )
        extension.jdkUrls.convention(emptyMap())
        extension.forceZig.convention(true)
        extension.androidCmakeVersion.convention("3.22.1")

        // Explicit Action objects everywhere below: the kotlin-dsl
        // sam-with-receiver compiler plugin turns Action lambdas into
        // receiver lambdas (no `it`, no explicit parameter), so plain
        // SAM lambda syntax does not compile in this module.

        // Android correction pass, registered FIRST, before anything
        // else in apply(). Gradle runs afterEvaluate actions in
        // registration order, and AGP registers its own when the
        // Android plugin is applied -- after which it locks the DSL
        // (AgpDslLockedException: "It is too late to set path").
        // Registering here, at apply time, means this correction runs
        // before AGP's lock as long as the user applies org.kmp.jni
        // BEFORE com.android.application / com.android.library.
        // (Registering inside the withId callback instead was too
        // late: withId fires while AGP is being applied, i.e. after
        // AGP already queued its afterEvaluate.) The early-set values
        // are filled in by the withId callback below; the correction
        // only overwrites values this plugin itself set early, never
        // values the user set explicitly in android { }.
        var earlyAndroidPath: File? = null
        var earlyAndroidVersion: String? = null
        project.afterEvaluate(object : Action<Project> {
            override fun execute(evaluated: Project) {
                if (!isAndroidProject(evaluated)) return
                configureAndroidExternalNativeBuild(
                    evaluated, extension,
                    requireCMakeLists = true,
                    pluginSetPath = earlyAndroidPath,
                    pluginSetVersion = earlyAndroidVersion,
                )
            }
        })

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
                    task.targets.convention(extension.targets)
                    task.targetArch.convention(extension.targetArch)
                    task.appleSdkPath.convention(
                        extension.appleSdkPath.map { dir -> dir.asFile.absolutePath }
                    )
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
                    task.targets.convention(extension.targets)
                    task.targetArch.convention(extension.targetArch)
                    task.appleSdkPath.convention(
                        extension.appleSdkPath.map { dir -> dir.asFile.absolutePath }
                    )
                    task.forceZig.convention(extension.forceZig)
                    task.jdkDir.convention(
                        downloadTask.flatMap { download -> download.jdkDir }
                    )
                    task.cmakeBuildRoot.convention(
                        project.layout.buildDirectory.dir(".cxx")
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
                                    nativeLibraryPath(extension).absolutePath,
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
                                    nativeLibraryPath(extension).absolutePath,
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

        // Android integration. Apply org.kmp.jni BEFORE the Android
        // plugin (see the afterEvaluate registration above).
        var androidConfigured = false
        val onAndroidPlugin = object : Action<Plugin<*>> {
            override fun execute(plugin: Plugin<*>) {
                if (androidConfigured) return
                androidConfigured = true
                // Early-set with current extension values so AGP sees
                // a non-null externalNativeBuild.cmake.path when it
                // creates its native build tasks. The user's jni { }
                // block runs after the plugins block, so these may
                // still be defaults; the afterEvaluate correction
                // registered at apply time overwrites them with the
                // final jni { } values before AGP locks its DSL.
                earlyAndroidPath = File(
                    extension.cmakeFolder.get().asFile, "CMakeLists.txt"
                )
                earlyAndroidVersion = extension.androidCmakeVersion.get()
                configureAndroidExternalNativeBuild(
                    project, extension, requireCMakeLists = false,
                    pluginSetPath = null, pluginSetVersion = null,
                )
            }
        }
        project.plugins.withId("com.android.application", onAndroidPlugin)
        project.plugins.withId("com.android.library", onAndroidPlugin)
    }

    /**
     * Directory `run`/`test` should load the native library from:
     * [JniExtension.outputFolder] in single-target mode; in
     * multi-target mode the host OS/arch subdirectory
     * (`outputFolder/<hostOs>-<arch>`, preferring an exact arch
     * match), falling back to the output folder itself when no
     * host target was built (e.g. it was skipped).
     */
    private fun nativeLibraryPath(extension: JniExtension): File {
        val outputDir = extension.outputFolder.get().asFile
        val entries = extension.targets.get()
        if (entries.isEmpty()) return outputDir
        val parsed = ToolchainSupport.parseTargets(
            entries, extension.targetArch.get()
        )
        val host = ToolchainSupport.hostOs()
        val hostArch = ToolchainSupport.hostArch()
        val hostTarget = parsed.firstOrNull {
            it.os == host && it.arch == hostArch
        } ?: parsed.firstOrNull { it.os == host }
            ?: return outputDir
        val dir = File(outputDir, hostTarget.id)
        return if (dir.isDirectory) dir else outputDir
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
            var effectivePath = currentPath
            if (currentPath == null || currentPath == pluginSetPath) {
                setCmakeProperty(
                    cmake, "setPath", File::class.java, cmakeLists,
                    currentValue = currentPath, propertyName = "path",
                )
                effectivePath = cmakeLists
            }
            val currentVersion = invokeGetterOrNull(cmake, "getVersion") as String?
            var effectiveVersion = currentVersion
            if (currentVersion.isNullOrBlank() || currentVersion == pluginSetVersion) {
                val targetVersion = extension.androidCmakeVersion.get()
                setCmakeProperty(
                    cmake, "setVersion", String::class.java, targetVersion,
                    currentValue = currentVersion, propertyName = "version",
                )
                effectiveVersion = targetVersion
            }
            project.logger.lifecycle(
                "[org.kmp.jni] Android externalNativeBuild.cmake: " +
                    "path=$effectivePath, version=$effectiveVersion"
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

    /**
     * Reflectively calls a setter on AGP's externalNativeBuild.cmake
     * object. If AGP has already locked its DSL
     * (AgpDslLockedException -- detected by class name so no AGP type
     * is imported), the set is silently accepted when the current
     * value already equals the target; otherwise a GradleException
     * explains the plugin-order fix.
     */
    private fun setCmakeProperty(
        cmake: Any,
        setterName: String,
        valueType: Class<*>,
        targetValue: Any,
        currentValue: Any?,
        propertyName: String,
    ) {
        try {
            cmake.javaClass.getMethod(setterName, valueType)
                .invoke(cmake, targetValue)
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            if (!isAgpDslLocked(cause)) throw e
            if (currentValue == targetValue) return
            throw GradleException(
                "[org.kmp.jni] AGP has already locked its DSL, so " +
                    "externalNativeBuild.cmake.$propertyName cannot be changed " +
                    "from '$currentValue' to '$targetValue' " +
                    "(${cause.javaClass.simpleName}: ${cause.message}). " +
                    "Apply org.kmp.jni BEFORE com.android.application / " +
                    "com.android.library in the plugins { } block so this " +
                    "plugin can configure externalNativeBuild before AGP " +
                    "locks it, or set externalNativeBuild.cmake.$propertyName " +
                    "manually inside your android { } block.",
                cause,
            )
        }
    }

    private fun isAgpDslLocked(throwable: Throwable?): Boolean {
        var current: Throwable? = throwable
        while (current != null) {
            var type: Class<*>? = current.javaClass
            while (type != null) {
                if (type.name.endsWith("AgpDslLockedException")) return true
                type = type.superclass
            }
            current = current.cause
        }
        return false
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
