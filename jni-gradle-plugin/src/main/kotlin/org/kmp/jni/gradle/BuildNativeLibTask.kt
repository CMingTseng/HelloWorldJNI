package org.kmp.jni.gradle

import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.process.ExecSpec
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.inject.Inject

/**
 * Builds the JNI native library with CMake.
 *
 * Port of the original inline `buildNativeLib` Exec task: finds CMake,
 * probes Zig / MinGW / GNU / musl / Ninja at execution time, picks a
 * generator + compiler for the host x target pair, passes the downloaded
 * JDK include dirs to CMake as `GRADLE_MANAGED_JNI_INCLUDE_DIR` /
 * `GRADLE_MANAGED_JNI_MD_INCLUDE_DIR`, runs configure + build, renames
 * `lib*.dll` to `*.dll`, and copies the resulting `.dll` / `.so` /
 * `.dylib` flattened into the output folder. In multi-target mode
 * (`jni.targets`) every entry is built in turn and its product goes
 * to `outputFolder/<os>-<arch>/`; a `macos` entry without
 * `jni.appleSdkPath` is skipped with a warning instead of failing,
 * so the remaining platforms still produce output.
 *
 * Differences from the original script (deliberate fixes):
 * - compiler probing happens at execution time, not configuration time;
 * - empty host x target branches (Linux host cross-compiles,
 *   Windows/macOS -> macOS) are filled in with the Zig route instead of
 *   silently producing a wrong/no-op configure;
 * - `forceZig` is actually honoured when choosing between Zig and
 *   MinGW/GNU/musl;
 * - toolchain `.cmake` files bundled in the plugin jar are used when the
 *   consumer's JNI folder has no `toolchains/` directory of its own.
 */
abstract class BuildNativeLibTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val cmakeFolder: DirectoryProperty

    @get:Input
    abstract val buildType: Property<String>

    @get:Input
    abstract val targetOs: Property<String>

    @get:Input
    abstract val targetArch: Property<String>

    /**
     * Multi-target entries (`jni.targets`): `"os"` / `"os:arch"`.
     * Empty = single [targetOs] / [targetArch] target, product
     * flattened into [outputFolder] as before.
     */
    @get:Input
    abstract val targets: ListProperty<String>

    /**
     * Optional user-supplied Apple SDK path (`jni.appleSdkPath`), as a
     * plain path string so the (huge) SDK directory is not hashed as
     * a task input. Resolved to a MacOSX sysroot at execution time.
     */
    @get:Input
    @get:Optional
    abstract val appleSdkPath: Property<String>

    @get:Input
    abstract val forceZig: Property<Boolean>

    /**
     * Downloaded JDK base directory (output of the download task);
     * per-target headers live in `define/<os>/include` under it.
     */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val jdkDir: DirectoryProperty

    /** CMake build root; per-target build dirs are `<root>/<os>-<arch>`. */
    @get:OutputDirectory
    abstract val cmakeBuildRoot: DirectoryProperty

    /** Where bundled toolchain files are extracted when the consumer has none. */
    @get:OutputDirectory
    abstract val toolchainExtractDir: DirectoryProperty

    /** Final flattened native libraries, default `<project>/native`. */
    @get:OutputDirectory
    abstract val outputFolder: DirectoryProperty

    private data class Plan(
        val generator: String,
        val cmakeArgs: List<String>,
        val description: String,
    )

    @TaskAction
    fun buildNativeLib() {
        val host = ToolchainSupport.hostOs()
        val entries = targets.get()
        val multiTarget = entries.isNotEmpty()
        val effectiveTargets = if (multiTarget) {
            ToolchainSupport.parseTargets(entries, targetArch.get())
        } else {
            listOf(
                ToolchainSupport.Target(
                    ToolchainSupport.normalizeOs(targetOs.get()),
                    ToolchainSupport.normalizeArch(targetArch.get()),
                )
            )
        }
        if (multiTarget) {
            logger.lifecycle(
                "[buildNativeLib] Multi-target build: " +
                    effectiveTargets.joinToString(", ") { it.id }
            )
        }
        var built = 0
        for (target in effectiveTargets) {
            if (multiTarget && target.os == "macos" &&
                appleSdkPath.orNull.isNullOrBlank()
            ) {
                // Multi-target skip rule: without a user-supplied
                // Apple SDK the macOS entry is skipped (not failed)
                // so Windows/Linux output is still produced. The
                // single-target targetOs=macos route is unaffected
                // and keeps building via Zig's libSystem stubs.
                logger.warn(
                    "[buildNativeLib] Skipping macOS target (${target.id}): " +
                        "jni.appleSdkPath is not set, so no Apple SDK is " +
                        "available for the multi-target build. The other " +
                        "targets will still be built. To include macOS, " +
                        "set jni.appleSdkPath to an extracted MacOSX SDK " +
                        "directory, or build macOS on its own with " +
                        "targetOs=macos (Zig libSystem stub route, no " +
                        "Apple frameworks)."
                )
                continue
            }
            buildOne(host, target, multiTarget)
            built++
        }
        if (built == 0) {
            logger.warn(
                "[buildNativeLib] No native library was built: every " +
                    "target was skipped (see warnings above)."
            )
        }
    }

    /** Builds one OS/arch target and copies its product out. */
    private fun buildOne(
        host: String,
        targetEntry: ToolchainSupport.Target,
        multiTarget: Boolean,
    ) {
        val target = targetEntry.os
        val arch = targetEntry.arch
        if (target == "macos") {
            if (arch !in listOf("x86_64", "aarch64")) {
                throw GradleException(
                    "[buildNativeLib] Unsupported arch '$arch' for macos; " +
                        "supported: x86_64, aarch64 (arm64)."
                )
            }
        } else if (arch != "x86_64") {
            throw GradleException(
                "[buildNativeLib] Arch '$arch' is only supported for " +
                    "macos targets; $target is currently x86_64-only."
            )
        }
        val appleSdkRoot = resolveAppleSdkRoot(target, multiTarget)
        val sourceDir = cmakeFolder.get().asFile
        if (!sourceDir.isDirectory) {
            throw GradleException(
                "[buildNativeLib] JNI source directory does not exist: ${sourceDir.absolutePath} " +
                    "(set jni.cmakeFolder to the folder containing CMakeLists.txt)"
            )
        }
        if (!File(sourceDir, "CMakeLists.txt").isFile) {
            throw GradleException(
                "[buildNativeLib] No CMakeLists.txt in ${sourceDir.absolutePath}"
            )
        }

        val cmake = ToolchainSupport.findCMake()?.absolutePath ?: "cmake"
        logger.lifecycle(
            "[buildNativeLib] Host=$host target=$target arch=$arch cmake=$cmake" +
                (appleSdkRoot?.let { " appleSdk=${it.absolutePath}" } ?: "")
        )

        val includeDir = resolveJniIncludeDir(target)
        val mdIncludeDir = File(includeDir, ToolchainSupport.jniMdSubDir(target))

        val plan = planFor(host, target, arch, appleSdkRoot)
        logger.lifecycle("[buildNativeLib] ${plan.description} (generator: ${plan.generator})")

        val buildDir = File(cmakeBuildRoot.get().asFile, targetEntry.id)
            .apply { mkdirs() }
        val configureArgs = mutableListOf(
            cmake,
            "-S", sourceDir.absolutePath,
            "-B", buildDir.absolutePath,
            "-DCMAKE_BUILD_TYPE=${buildType.get()}",
            "-DGRADLE_MANAGED_JNI_INCLUDE_DIR=${includeDir.absolutePath.replace("\\", "/")}",
            "-DGRADLE_MANAGED_JNI_MD_INCLUDE_DIR=${mdIncludeDir.absolutePath.replace("\\", "/")}",
        )
        if (target != host || host == "windows") {
            configureArgs += "-DCMAKE_SYSTEM_NAME=${ToolchainSupport.cmakeSystemName(target)}"
            configureArgs += "-DCMAKE_SYSTEM_PROCESSOR=$arch"
        }
        if (appleSdkRoot != null) {
            // Also passed directly (not only via the toolchain file)
            // so re-configuring an existing build dir with a changed
            // SDK path updates the cached sysroot.
            val sysroot = appleSdkRoot.absolutePath.replace("\\", "/")
            configureArgs += "-DCMAKE_OSX_SYSROOT=$sysroot"
            configureArgs += "-DEXTERNAL_MACOS_SDK_PATH=$sysroot"
        }
        configureArgs += plan.cmakeArgs
        configureArgs += listOf("-G", plan.generator)

        logger.lifecycle("[buildNativeLib] Configure: ${configureArgs.joinToString(" ")}")
        execOperations.exec(object : Action<ExecSpec> {
            override fun execute(spec: ExecSpec) {
                spec.commandLine(configureArgs)
                spec.setWorkingDir(sourceDir)
            }
        })

        logger.lifecycle("[buildNativeLib] Building in ${buildDir.absolutePath}")
        execOperations.exec(object : Action<ExecSpec> {
            override fun execute(spec: ExecSpec) {
                spec.commandLine(cmake, "--build", buildDir.absolutePath, "--config", buildType.get())
                spec.setWorkingDir(buildDir)
            }
        })

        renameLibDlls(buildDir)
        val outputDir = if (multiTarget) {
            File(outputFolder.get().asFile, targetEntry.id)
        } else {
            outputFolder.get().asFile
        }
        copyLibraries(buildDir, outputDir)
    }

    /**
     * Resolves `jni.appleSdkPath` to a MacOSX sysroot for macos
     * targets. Returns null when unset (Zig libSystem stub route);
     * warns and ignores it for non-macOS targets.
     */
    private fun resolveAppleSdkRoot(target: String, multiTarget: Boolean): File? {
        val raw = appleSdkPath.orNull?.takeIf { it.isNotBlank() } ?: return null
        if (target != "macos") {
            // In multi-target mode the SDK belongs to the macos
            // entry; warning once per other target is just noise.
            if (!multiTarget) {
                logger.warn(
                    "[buildNativeLib] jni.appleSdkPath is set but target is $target; ignoring it."
                )
            }
            return null
        }
        return ToolchainSupport.resolveMacOsSdkRoot(File(raw))
    }

    private fun resolveJniIncludeDir(target: String): File {
        val downloaded = File(jdkDir.get().asFile, "define/$target/include")
        if (File(downloaded, "jni.h").isFile) return downloaded
        val localInclude = File(System.getProperty("java.home"), "include")
        if (File(localInclude, "jni.h").isFile) {
            logger.warn(
                "[buildNativeLib] Downloaded JDK headers not found in ${downloaded.absolutePath}; " +
                    "falling back to local JDK headers at ${localInclude.absolutePath}"
            )
            return localInclude
        }
        throw GradleException(
            "[buildNativeLib] jni.h not found in ${downloaded.absolutePath} or ${localInclude.absolutePath}. " +
                "Check the downloadTargetOsJdkArchive output / jni.jdkUrls configuration."
        )
    }

    // ------------------------------------------------------------------
    // Host x target planning
    // ------------------------------------------------------------------

    private fun planFor(host: String, target: String, arch: String, appleSdkRoot: File?): Plan {
        val zig = ToolchainSupport.findZig()
        val zigWorks = zig != null &&
            ToolchainSupport.commandWorks(execOperations, zig.absolutePath, "version")
        val ninja = ToolchainSupport.findExecutable("ninja")
        val ninjaWorks = ninja != null &&
            ToolchainSupport.commandWorks(execOperations, ninja.absolutePath, "--version")
        val zigReady = zigWorks && ninjaWorks
        logger.lifecycle(
            "[buildNativeLib] Tools: zig=${zig?.absolutePath ?: "not found"} (works=$zigWorks), " +
                "ninja=${ninja?.absolutePath ?: "not found"} (works=$ninjaWorks), forceZig=${forceZig.get()}"
        )

        fun zigViaToolchain(toolchainFileName: String): Plan {
            val toolchainFile = resolveToolchainFile(toolchainFileName)
            return Plan(
                generator = "Ninja",
                cmakeArgs = listOf(
                    "-DCMAKE_TOOLCHAIN_FILE=${toolchainFile.absolutePath.replace("\\", "/")}",
                    "-DGRADLE_ZIG_EXECUTABLE=${zig!!.absolutePath.replace("\\", "/")}",
                ),
                description = "Zig via toolchain file $toolchainFileName",
            )
        }

        fun zigDirect(): Plan {
            val triple = ToolchainSupport.zigTargetTriple(target, arch)
            val zigPath = zig!!.absolutePath.replace("\\", "/")
            return Plan(
                generator = "Ninja",
                cmakeArgs = listOf(
                    "-DCMAKE_C_COMPILER=$zigPath;cc",
                    "-DCMAKE_CXX_COMPILER=$zigPath;c++",
                    "-DCMAKE_C_COMPILER_TARGET=$triple",
                    "-DCMAKE_CXX_COMPILER_TARGET=$triple",
                ),
                description = "Zig cc/c++ -target $triple",
            )
        }

        /**
         * Windows/Linux -> macOS cross-compile. Goes through the
         * bundled toolchain-macos.cmake so CMake sees
         * CMAKE_SYSTEM_NAME=Darwin (hence the .dylib suffix and
         * Darwin platform rules) instead of guessing from the host;
         * zig cc/c++ plus the compiler target triple pick the arch.
         * With an Apple SDK sysroot the toolchain also restricts
         * find_* to the SDK; without one, Zig's bundled libSystem
         * stubs are used (plain JNI only, no Apple frameworks).
         * CMAKE_OSX_ARCHITECTURES is deliberately not set: CMake
         * would add `-arch <arch>` on top of the zig target triple.
         */
        fun zigMacosCross(): Plan {
            val toolchainFile = resolveToolchainFile("toolchain-macos.cmake")
            val triple = ToolchainSupport.zigTargetTriple("macos", arch)
            val zigPath = zig!!.absolutePath.replace("\\", "/")
            val args = mutableListOf(
                "-DCMAKE_TOOLCHAIN_FILE=${toolchainFile.absolutePath.replace("\\", "/")}",
                "-DCMAKE_C_COMPILER=$zigPath;cc",
                "-DCMAKE_CXX_COMPILER=$zigPath;c++",
                "-DCMAKE_C_COMPILER_TARGET=$triple",
                "-DCMAKE_CXX_COMPILER_TARGET=$triple",
                "-DEXTERNAL_SYSTEM_PROCESSOR=$arch",
                // Pin the deployment target to the version baked
                // into the zig triple; otherwise CMake defaults
                // can widen it to a range zig has no libc for.
                "-DCMAKE_OSX_DEPLOYMENT_TARGET=" +
                    ToolchainSupport.macosDeploymentTarget(arch),
            )
            if (appleSdkRoot != null) {
                args += "-DEXTERNAL_MACOS_SDK_PATH=" +
                    appleSdkRoot.absolutePath.replace("\\", "/")
            }
            return Plan(
                generator = "Ninja",
                cmakeArgs = args,
                description = "Zig cc/c++ -target $triple via toolchain-macos.cmake" +
                    (appleSdkRoot?.let { " (Apple SDK sysroot: ${it.absolutePath})" }
                        ?: " (Zig libSystem stubs, no Apple SDK)"),
            )
        }

        fun mingwNative(): Plan? {
            val root = ToolchainSupport.findMinGwRoot()
            val gcc = root?.let { File(File(it, "bin"), "gcc.exe") }
                ?: ToolchainSupport.findExecutable("gcc")
            if (gcc == null || !ToolchainSupport.commandWorks(execOperations, gcc.absolutePath, "--version")) {
                return null
            }
            val gpp = File(gcc.parentFile, if (host == "windows") "g++.exe" else "g++")
            return Plan(
                generator = "MinGW Makefiles",
                cmakeArgs = listOf(
                    "-DCMAKE_C_COMPILER=${gcc.absolutePath.replace("\\", "/")}",
                    "-DCMAKE_CXX_COMPILER=${gpp.absolutePath.replace("\\", "/")}",
                ),
                description = "MinGW (${gcc.absolutePath})",
            )
        }

        fun mingwCross(): Plan? {
            val gcc = ToolchainSupport.findExecutable("x86_64-w64-mingw32-gcc") ?: return null
            if (!ToolchainSupport.commandWorks(execOperations, gcc.absolutePath, "--version")) return null
            val gpp = File(gcc.parentFile, "x86_64-w64-mingw32-g++")
            return Plan(
                generator = if (host == "windows") "MinGW Makefiles" else "Unix Makefiles",
                cmakeArgs = listOf(
                    "-DCMAKE_C_COMPILER=${gcc.absolutePath.replace("\\", "/")}",
                    "-DCMAKE_CXX_COMPILER=${gpp.absolutePath.replace("\\", "/")}",
                ),
                description = "MinGW-w64 cross compiler (${gcc.absolutePath})",
            )
        }

        fun gnuOrMuslCross(): Plan? {
            for (prefix in listOf("x86_64-unknown-linux-gnu", "x86_64-linux-musl")) {
                val gcc = ToolchainSupport.findExecutable("$prefix-gcc") ?: continue
                if (!ToolchainSupport.commandWorks(execOperations, gcc.absolutePath, "--version")) continue
                val gpp = File(gcc.parentFile, "$prefix-g++")
                return Plan(
                    generator = "Unix Makefiles",
                    cmakeArgs = listOf(
                        "-DCMAKE_C_COMPILER=${gcc.absolutePath.replace("\\", "/")}",
                        "-DCMAKE_CXX_COMPILER=${gpp.absolutePath.replace("\\", "/")}",
                    ),
                    description = "GNU/musl cross compiler ($prefix)",
                )
            }
            return null
        }

        fun noCompiler(): Nothing = throw GradleException(
            "[buildNativeLib] No suitable native compiler found for host=$host -> target=$target. " +
                "Install Zig + Ninja (https://ziglang.org/download/, set ZIG_HOME or add zig to PATH) " +
                "or a MinGW-w64 / GNU / musl cross toolchain, then re-run. " +
                "zig found=${zig?.absolutePath}, ninja found=${ninja?.absolutePath}."
        )

        return when (host) {
            "windows" -> when (target) {
                "windows" -> {
                    val mingw = if (forceZig.get()) null else mingwNative()
                    when {
                        mingw != null -> mingw
                        zigReady -> zigViaToolchain("toolchain-windows-x86_64-zig.cmake")
                        else -> mingwNative() ?: noCompiler()
                    }
                }
                "linux" -> if (zigReady) {
                    zigViaToolchain("toolchain-linux-x86_64-by-zig.cmake")
                } else {
                    noCompiler()
                }
                // Original script left this branch empty; Zig fills it.
                "macos" -> if (zigReady) zigMacosCross() else noCompiler()
                else -> noCompiler()
            }

            "macos" -> when (target) {
                "macos" -> Plan(
                    generator = "Unix Makefiles",
                    cmakeArgs = listOf(
                        "-DCMAKE_C_COMPILER=clang",
                        "-DCMAKE_CXX_COMPILER=clang++",
                    ),
                    description = "Apple clang (native macOS)",
                )
                "windows" -> when {
                    zigReady && forceZig.get() -> zigDirect()
                    else -> mingwCross() ?: if (zigReady) zigDirect() else noCompiler()
                }
                "linux" -> when {
                    zigReady && forceZig.get() -> zigDirect()
                    else -> gnuOrMuslCross() ?: if (zigReady) zigDirect() else noCompiler()
                }
                else -> noCompiler()
            }

            "linux" -> when (target) {
                "linux" -> if (zigReady && forceZig.get()) {
                    zigDirect()
                } else {
                    // Original Linux-host branch set only the generator and
                    // let CMake pick the default compiler (gcc).
                    Plan(
                        generator = "Unix Makefiles",
                        cmakeArgs = emptyList(),
                        description = "Default system compiler (gcc/clang)",
                    )
                }
                // Original Linux-host cross branches were empty TODOs.
                "windows" -> when {
                    zigReady && forceZig.get() -> zigDirect()
                    else -> mingwCross() ?: if (zigReady) zigDirect() else noCompiler()
                }
                "macos" -> if (zigReady) zigMacosCross() else noCompiler()
                else -> noCompiler()
            }

            else -> throw GradleException(
                "[buildNativeLib] Unsupported host OS '$host' (os.name=${System.getProperty("os.name")}). " +
                    "Supported hosts: windows, linux, macos."
            )
        }
    }

    /**
     * Uses the consumer's own `toolchains/<name>` when present; otherwise
     * extracts the copy bundled in the plugin jar to the build directory,
     * so consumers do not have to copy the toolchains folder.
     */
    private fun resolveToolchainFile(name: String): File {
        val userFile = File(File(cmakeFolder.get().asFile, "toolchains"), name)
        if (userFile.isFile) {
            logger.lifecycle("[buildNativeLib] Using consumer toolchain file: ${userFile.absolutePath}")
            return userFile
        }
        val extractDir = toolchainExtractDir.get().asFile.apply { mkdirs() }
        val extracted = File(extractDir, name)
        val resource = javaClass.getResourceAsStream("/toolchains/$name")
            ?: throw GradleException(
                "[buildNativeLib] Toolchain file '$name' not found in ${userFile.absolutePath} " +
                    "nor bundled in the plugin jar."
            )
        resource.use { input ->
            Files.copy(input, extracted.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        logger.lifecycle("[buildNativeLib] Using bundled toolchain file: ${extracted.absolutePath}")
        return extracted
    }

    private fun renameLibDlls(buildDir: File) {
        buildDir.walkTopDown()
            .filter { it.isFile && it.name.startsWith("lib") && it.name.endsWith(".dll") }
            .forEach { file ->
                val renamed = File(file.parentFile, file.name.removePrefix("lib"))
                logger.lifecycle("[buildNativeLib] Renaming ${file.name} -> ${renamed.name}")
                Files.move(
                    file.toPath(),
                    renamed.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
    }

    private fun copyLibraries(buildDir: File, outputDir: File) {
        outputDir.mkdirs()
        val libraries = buildDir.walkTopDown()
            .filter { file ->
                file.isFile &&
                    (file.name.endsWith(".dll") || file.name.endsWith(".so") || file.name.endsWith(".dylib")) &&
                    !file.absolutePath.replace("\\", "/").contains("/CMakeFiles/")
            }
            .toList()
        if (libraries.isEmpty()) {
            throw GradleException(
                "[buildNativeLib] CMake build finished but no .dll/.so/.dylib was found under " +
                    buildDir.absolutePath
            )
        }
        for (library in libraries) {
            val destination = File(outputDir, library.name)
            Files.copy(
                library.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            logger.lifecycle("[buildNativeLib] Copied ${library.name} -> ${destination.absolutePath}")
        }
    }
}
