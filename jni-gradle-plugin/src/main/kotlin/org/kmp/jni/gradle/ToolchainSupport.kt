package org.kmp.jni.gradle

import org.gradle.api.Action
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
     * Default Temurin download URLs per target OS, generated from the JDK
     * version. Mirrors the original hard-coded 17.0.11+9 URLs; other
     * versions use the same Adoptium release layout, so override
     * `jni.jdkUrls` when a specific build is required.
     */
    fun defaultJdkUrls(jdkVersion: String): Map<String, String> {
        val base = "https://github.com/adoptium/temurin$jdkVersion-binaries/releases/download"
        val release = "jdk-$jdkVersion.0.11%2B9"
        val fileVersion = "$jdkVersion.0.11_9"
        return mapOf(
            "windows" to "$base/$release/OpenJDK${jdkVersion}U-jdk_x64_windows_hotspot_$fileVersion.zip",
            "linux" to "$base/$release/OpenJDK${jdkVersion}U-jdk_x64_linux_hotspot_$fileVersion.tar.gz",
            "macos" to "$base/$release/OpenJDK${jdkVersion}U-jdk_aarch64_mac_hotspot_$fileVersion.tar.gz",
        )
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

    /** Zig `-target` triple for [targetOs] (x86_64, as in the original script). */
    fun zigTargetTriple(targetOs: String): String = when (targetOs) {
        "windows" -> "x86_64-windows-gnu"
        "macos" -> "x86_64-macos-gnu"
        else -> "x86_64-linux-gnu"
    }
}
