package org.kmp.jni.gradle

import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.process.ExecOperations
import org.gradle.process.ExecSpec
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Host/target detection and external-tool lookup helpers.
 *
 * Everything here runs at task execution time only; nothing is probed
 * during configuration (the original script ran compiler checks while
 * the build script was being evaluated). No `org.gradle.internal.*`
 * APIs are used, so the plugin works on Gradle 8.13 and 9.x.
 */
internal object ToolchainSupport {

    /**
     * Built-in snapshot of Adoptium Temurin releases, scanned
     * 2026-12-27 from https://api.adoptium.net/v3/info/available_releases
     * (available_releases / available_lts_releases / most_recent_lts).
     *
     * This is a floor, not a gate: a main version outside this list is
     * still attempted (a newer JDK may have shipped since the scan),
     * and error guidance refreshes the list live when online. The LTS
     * entries double as rollback targets when a requested version
     * cannot be fetched. Refresh the snapshot when bumping the plugin.
     */
    val JDK_SNAPSHOT_DATE = "2026-12-27"
    val JDK_AVAILABLE_MAIN_VERSIONS =
        listOf(8, 11, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27)
    val JDK_LTS_MAIN_VERSIONS = listOf(8, 11, 17, 21, 25)
    val JDK_MOST_RECENT_LTS = 25

    /** Normalises an OS name to `windows`, `linux` or `macos`. */
    fun normalizeOs(raw: String): String {
        val os = raw.lowercase()
        return when {
            os.contains("win") -> "windows"
            os.contains("mac") || os.contains("darwin") || os.contains("osx") -> "macos"
            os.contains("linux") -> "linux"
            else -> os
        }
    }

    /** Host OS as `windows` / `linux` / `macos`, from the `os.name` system property. */
    fun hostOs(): String = normalizeOs(System.getProperty("os.name", ""))

    fun isWindowsHost(): Boolean = hostOs() == "windows"

    private fun exeName(name: String): String =
        if (isWindowsHost() && !name.endsWith(".exe")) "$name.exe" else name

    /** Searches [dirs] (in order) and then `PATH` for an executable [name]. */
    fun findExecutable(name: String, extraDirs: List<File> = emptyList()): File? {
        val candidate = exeName(name)
        for (dir in extraDirs) {
            val file = File(dir, candidate)
            if (file.isFile && file.canExecute()) return file
            val inBin = File(File(dir, "bin"), candidate)
            if (inBin.isFile && inBin.canExecute()) return inBin
        }
        val path = System.getenv("PATH") ?: return null
        for (entry in path.split(File.pathSeparator)) {
            if (entry.isBlank()) continue
            val file = File(entry, candidate)
            if (file.isFile && file.canExecute()) return file
        }
        return null
    }

    /**
     * Finds the CMake executable, in the same order as the original script:
     * Android SDK (`ANDROID_HOME` / `ANDROID_SDK_ROOT`, newest version) ->
     * `CMAKE_HOME` -> `PATH` -> well-known install locations.
     * Falls back to plain `cmake` (letting the OS resolve it) with a warning
     * surfaced by the caller when nothing was found.
     */
    fun findCMake(): File? {
        for (envName in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            val sdk = System.getenv(envName)?.takeIf { it.isNotBlank() } ?: continue
            val cmakeRoot = File(sdk, "cmake")
            if (!cmakeRoot.isDirectory) continue
            val versions = cmakeRoot.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }
                ?: continue
            for (versionDir in versions) {
                val exe = File(File(versionDir, "bin"), exeName("cmake"))
                if (exe.isFile && exe.canExecute()) return exe
            }
        }
        System.getenv("CMAKE_HOME")?.takeIf { it.isNotBlank() }?.let { home ->
            val exe = File(File(home, "bin"), exeName("cmake"))
            if (exe.isFile && exe.canExecute()) return exe
        }
        findExecutable("cmake")?.let { return it }
        val commonPaths = when (hostOs()) {
            "macos" -> listOf("/opt/homebrew/bin/cmake", "/usr/local/bin/cmake")
            "linux" -> listOf("/usr/bin/cmake", "/usr/local/bin/cmake")
            "windows" -> listOfNotNull(
                System.getenv("ProgramFiles")?.let { "$it/CMake/bin/cmake.exe" },
                System.getenv("ProgramFiles(x86)")?.let { "$it/CMake/bin/cmake.exe" },
            )
            else -> emptyList()
        }
        for (path in commonPaths) {
            val file = File(path)
            if (file.isFile && file.canExecute()) return file
        }
        return null
    }

    /** Zig executable from `ZIG_HOME` (root or `bin/`) or `PATH`. */
    fun findZig(): File? {
        val extra = System.getenv("ZIG_HOME")?.takeIf { it.isNotBlank() }
            ?.let { listOf(File(it)) } ?: emptyList()
        return findExecutable("zig", extra)
    }

    /** MinGW root from `MinGW_HOME`, if it contains a usable `gcc`. */
    fun findMinGwRoot(): File? {
        val home = System.getenv("MinGW_HOME")?.takeIf { it.isNotBlank() } ?: return null
        val root = File(home)
        val gcc = File(File(root, "bin"), exeName("gcc"))
        return if (gcc.isFile) root else null
    }

    /**
     * Runs [command] with [args] and returns true when it exits with 0.
     * Used to verify a compiler really works, not just exists.
     */
    fun commandWorks(execOperations: ExecOperations, command: String, vararg args: String): Boolean {
        return try {
            // Explicit Action object: with the kotlin-dsl
            // sam-with-receiver compiler plugin, an Action lambda is a
            // receiver lambda (no `it`, no explicit parameter).
            val result = execOperations.exec(object : Action<ExecSpec> {
                override fun execute(spec: ExecSpec) {
                    spec.commandLine(listOf(command) + args)
                    spec.setIgnoreExitValue(true)
                    spec.setStandardOutput(ByteArrayOutputStream())
                    spec.setErrorOutput(ByteArrayOutputStream())
                }
            })
            result.exitValue == 0
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Default Temurin download URLs per target OS, generated from the
     * JDK feature version (e.g. "17", "21", "25", "27"). Uses the
     * Adoptium API "latest GA" endpoint, which 307-redirects to the
     * newest GA build of that feature version, so no patch/build
     * number is hard-coded and changing `jni.jdkVersion` is enough.
     * Only `jni.h` / `jni_md.h` are extracted, so the archive arch
     * does not matter (macOS stays aarch64); note the API spells the
     * OS "mac", not "macos". Override `jni.jdkUrls` when a specific
     * build is required.
     */
    fun defaultJdkUrls(jdkVersion: String): Map<String, String> {
        val tail = "jdk/hotspot/normal/eclipse"
        // Main version ("17"): latest GA of that feature version.
        // Exact version ("17.0.11+9"): pinned release via
        // binary/version. A full version without build ("17.0.11")
        // is resolved to a build by the download task first; this
        // URL is only its fallback.
        val base = if (isMainJdkVersion(jdkVersion)) {
            "https://api.adoptium.net/v3/binary/latest/$jdkVersion/ga"
        } else {
            "https://api.adoptium.net/v3/binary/version/" +
                "jdk-" + jdkVersion.replace("+", "%2B")
        }
        return mapOf(
            "windows" to "$base/windows/x64/$tail",
            "linux" to "$base/linux/x64/$tail",
            "macos" to "$base/mac/aarch64/$tail",
        )
    }

    /** True for a bare feature version such as "17" or "21". */
    fun isMainJdkVersion(jdkVersion: String): Boolean =
        jdkVersion.trim().matches(Regex("\\d+"))

    /** Feature (major) version of any accepted form: "17.0.11+9" -> "17". */
    fun jdkMajorVersion(jdkVersion: String): String =
        jdkVersion.trim().substringBefore('.').substringBefore('+')

    /**
     * Adoptium assets API URL for [targetOs]: returns JSON whose
     * `binaries[].package` carries the direct archive `link` and its
     * sha256 `checksum`, which the binary/latest endpoint above does
     * not provide. Same OS/arch spelling as [defaultJdkUrls].
     */
    fun adoptiumAssetsUrl(jdkVersion: String, targetOs: String): String {
        val (apiOs, apiArch) = when (targetOs) {
            "windows" -> "windows" to "x64"
            "macos" -> "mac" to "aarch64"
            else -> "linux" to "x64"
        }
        return "https://api.adoptium.net/v3/assets/latest/$jdkVersion/hotspot" +
            "?architecture=$apiArch&image_type=jdk&jvm_impl=hotspot" +
            "&os=$apiOs&vendor=eclipse"
    }

    /**
     * Adoptium feature-releases API URL listing GA releases of the
     * feature version, used to resolve a full version without build
     * number ("17.0.11") to its exact build ("17.0.11+9").
     */
    fun adoptiumFeatureReleasesUrl(jdkVersion: String, targetOs: String): String {
        val (apiOs, apiArch) = when (targetOs) {
            "windows" -> "windows" to "x64"
            "macos" -> "mac" to "aarch64"
            else -> "linux" to "x64"
        }
        return "https://api.adoptium.net/v3/assets/feature_releases/" +
            "${jdkMajorVersion(jdkVersion)}/ga" +
            "?architecture=$apiArch&image_type=jdk&jvm_impl=hotspot" +
            "&os=$apiOs&vendor=eclipse&page_size=50"
    }

    /** `jni_md.h` subdirectory name inside a JDK `include/` folder for [targetOs]. */
    fun jniMdSubDir(targetOs: String): String = when (targetOs) {
        "windows" -> "win32"
        "macos" -> "darwin"
        else -> "linux"
    }

    /** CMake `CMAKE_SYSTEM_NAME` value for [targetOs]. */
    fun cmakeSystemName(targetOs: String): String = when (targetOs) {
        "windows" -> "Windows"
        "macos" -> "Darwin"
        else -> "Linux"
    }

    /** Normalises an architecture name (`arm64` -> `aarch64`). */
    fun normalizeArch(raw: String): String = when (raw.lowercase().trim()) {
        "arm64", "aarch64" -> "aarch64"
        "x86_64", "amd64", "x64" -> "x86_64"
        else -> raw.lowercase().trim()
    }

    /**
     * Zig `-target` triple for [targetOs] + [targetArch].
     *
     * macOS uses the `-none` ABI with a pinned deployment-target
     * version: zig ships no libc for the `-gnu` ABI on macOS
     * (`unable to find or provide libc for target
     * 'x86_64-macos...-gnu'`), and an unpinned version lets CMake
     * widen the target to a version range zig cannot satisfy
     * either. The pinned versions match [macosDeploymentTarget].
     */
    fun zigTargetTriple(targetOs: String, targetArch: String = "x86_64"): String {
        val arch = normalizeArch(targetArch)
        return when (targetOs) {
            "windows" -> "$arch-windows-gnu"
            "macos" -> "$arch-macos.${macosDeploymentTarget(arch)}-none"
            else -> "$arch-linux-gnu"
        }
    }

    /** Host CPU architecture as `x86_64` / `aarch64`, from `os.arch`. */
    fun hostArch(): String = normalizeArch(System.getProperty("os.arch", "x86_64"))

    /** One parsed `jni.targets` entry: normalised OS + arch. */
    data class Target(val os: String, val arch: String) {
        /** Directory / build-dir name, e.g. `macos-aarch64`. */
        val id: String get() = "$os-$arch"
    }

    /**
     * Parses `jni.targets` entries (`"os"` or `"os:arch"`) into
     * normalised [Target]s, de-duplicated in declaration order.
     * Entries without an arch use [defaultArch]. Malformed entries
     * and unknown OS names fail with a clear message instead of
     * silently building the wrong thing.
     */
    fun parseTargets(entries: List<String>, defaultArch: String): List<Target> {
        val parsed = mutableListOf<Target>()
        for (raw in entries) {
            val entry = raw.trim()
            if (entry.isEmpty()) continue
            val parts = entry.split(":")
            if (parts.size > 2 || parts.any { it.isBlank() }) {
                throw GradleException(
                    "[org.kmp.jni] Invalid jni.targets entry '$raw'; " +
                        "expected \"os\" or \"os:arch\" " +
                        "(e.g. \"windows\", \"macos:aarch64\")."
                )
            }
            val os = normalizeOs(parts[0].trim())
            if (os !in listOf("windows", "linux", "macos")) {
                throw GradleException(
                    "[org.kmp.jni] Invalid jni.targets entry '$raw': " +
                        "unsupported OS '${parts[0].trim()}'; " +
                        "supported: windows, linux, macos."
                )
            }
            val arch = normalizeArch(
                if (parts.size == 2) parts[1].trim() else defaultArch
            )
            val target = Target(os, arch)
            if (target !in parsed) parsed += target
        }
        return parsed
    }

    /** Minimum macOS version for [targetArch] (arm64 needs 11.0+). */
    fun macosDeploymentTarget(targetArch: String): String =
        if (normalizeArch(targetArch) == "aarch64") "11.0" else "10.13"

    /**
     * Resolves a user-supplied `jni.appleSdkPath` to the macOS SDK
     * sysroot directory (`MacOSX*.sdk`). Accepted shapes:
     * - the `MacOSX*.sdk` directory itself;
     * - a directory directly containing a `MacOSX*.sdk`;
     * - an `Xcode.app` directory or its `Contents/Developer`;
     * - an xtool `darwin.artifactbundle` (or any directory containing
     *   `Developer/Platforms/MacOSX.platform/Developer/SDKs/`).
     *
     * An `.xip` file is rejected with extraction instructions: the
     * SDK cannot be downloaded or reliably unpacked by the plugin
     * (Xcode.xip requires an Apple ID login to obtain, and unpacking
     * it needs xar + pbzx tooling that is not available everywhere).
     */
    fun resolveMacOsSdkRoot(path: File): File {
        if (path.name.lowercase().endsWith(".xip")) {
            throw GradleException(
                "[buildNativeLib] jni.appleSdkPath points at an Xcode archive " +
                    "(${path.absolutePath}), which the plugin cannot unpack. " +
                    "Extract the SDK first -- e.g. `xtool sdk install` with the " +
                    "Xcode.xip on Linux/WSL, or copy MacOSX.sdk out of Xcode.app " +
                    "on a Mac -- then point jni.appleSdkPath at the extracted " +
                    "SDK directory (MacOSX*.sdk, Xcode.app/Contents/Developer, " +
                    "or the xtool darwin.artifactbundle)."
            )
        }
        if (!path.exists()) {
            throw GradleException(
                "[buildNativeLib] jni.appleSdkPath does not exist: ${path.absolutePath}. " +
                    "Point it at an extracted MacOSX*.sdk directory, " +
                    "Xcode.app/Contents/Developer, or an xtool darwin.artifactbundle."
            )
        }
        if (!path.isDirectory) {
            throw GradleException(
                "[buildNativeLib] jni.appleSdkPath is not a directory: ${path.absolutePath}. " +
                    "Point it at an extracted MacOSX*.sdk directory, " +
                    "Xcode.app/Contents/Developer, or an xtool darwin.artifactbundle."
            )
        }
        val candidates = listOf(
            path,
            File(path, "Developer/Platforms/MacOSX.platform/Developer/SDKs"),
            File(path, "Contents/Developer/Platforms/MacOSX.platform/Developer/SDKs"),
            File(path, "Platforms/MacOSX.platform/Developer/SDKs"),
            File(path, "SDKs"),
        )
        for (candidate in candidates) {
            val sdk = macOsSdkIn(candidate)
            if (sdk != null) {
                if (!File(sdk, "usr/include").isDirectory &&
                    !File(sdk, "System/Library/Frameworks").isDirectory
                ) {
                    throw GradleException(
                        "[buildNativeLib] Found ${sdk.absolutePath} via jni.appleSdkPath " +
                            "but it contains neither usr/include nor " +
                            "System/Library/Frameworks; it does not look like a " +
                            "complete MacOSX SDK."
                    )
                }
                return sdk
            }
        }
        throw GradleException(
            "[buildNativeLib] No MacOSX*.sdk found under jni.appleSdkPath " +
                "(${path.absolutePath}). Accepted shapes: a MacOSX*.sdk directory, " +
                "a directory containing one, Xcode.app or Xcode.app/Contents/Developer, " +
                "or an xtool darwin.artifactbundle containing " +
                "Developer/Platforms/MacOSX.platform/Developer/SDKs/MacOSX*.sdk."
        )
    }

    /** [dir] itself or its newest `MacOSX*.sdk` child, if any. */
    private fun macOsSdkIn(dir: File): File? {
        if (!dir.isDirectory) return null
        if (isMacOsSdkName(dir.name)) return dir
        val children = dir.listFiles()?.filter {
            it.isDirectory && isMacOsSdkName(it.name)
        } ?: return null
        // Prefer the highest versioned SDK (MacOSX15.2.sdk over
        // MacOSX.sdk); plain name order does that because '.' < digit.
        return children.maxByOrNull { it.name }
    }

    private fun isMacOsSdkName(name: String): Boolean =
        name.startsWith("MacOSX") && name.endsWith(".sdk")
}
