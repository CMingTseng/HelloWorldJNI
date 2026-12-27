package org.kmp.jni.gradle

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property

/**
 * Configuration for the `org.kmp.jni` plugin.
 *
 * Every property corresponds to a top-level variable of the original
 * inline `app/build.gradle.kts` logic:
 *
 * ```
 * jni {
 *     cmakeFolder.set(layout.projectDirectory.dir("src/main/jni")) // settingCmakeFolder
 *     buildType.set("Release")                                     // cmakeBuildType
 *     outputFolder.set(layout.projectDirectory.dir("native"))      // jniOutputFolder
 *     targetOs.set("linux")                                        // targetOsForJni
 *     targetArch.set("aarch64")                                    // macOS cross only
 *     targets.set(listOf("windows", "linux", "macos:aarch64"))    // multi-target
 *     appleSdkPath.set(file("/path/to/MacOSX.sdk"))                // optional, macOS only
 *     jdkVersion.set("17")                                         // targetJdkVersion
 *     jdkUrls.put("linux", "https://...")                          // settingJDKUrls
 *     forceZig.set(true)                                           // isForceUseZig
 *     androidCmakeVersion.set("3.22.1")                            // Android only
 * }
 * ```
 */
abstract class JniExtension {

    /** Directory containing the JNI `CMakeLists.txt`. Default: `src/main/jni`. */
    abstract val cmakeFolder: DirectoryProperty

    /** CMake build type passed as `CMAKE_BUILD_TYPE`. Default: `Release`. */
    abstract val buildType: Property<String>

    /**
     * Directory the built `.dll` / `.so` / `.dylib` files are copied to
     * (flattened). Default: `<project>/native`.
     */
    abstract val outputFolder: DirectoryProperty

    /**
     * Target OS for the native library: `windows`, `linux` or `macos`.
     * Default: auto-detected from the host OS (the original script
     * hard-coded `"linux"` with host detection commented out).
     */
    abstract val targetOs: Property<String>

    /**
     * Target CPU architecture. Default: `x86_64`. For `macos` targets
     * `aarch64` (alias `arm64`, Apple Silicon) is also supported when
     * cross-compiling from Windows/Linux with Zig; other targets are
     * currently x86_64-only. Can be overridden without editing the
     * build script via `-Pjni.targetArch=aarch64` (an explicit
     * `jni { }` value wins over the Gradle property).
     */
    abstract val targetArch: Property<String>

    /**
     * Multi-target build: produce the native library for several
     * OS/arch combinations in one `buildNativeLib` run. Each entry
     * is `"os"` or `"os:arch"` (e.g. `"windows"`, `"linux"`,
     * `"macos:aarch64"`, `"macos:x86_64"`; an entry without an arch
     * uses [targetArch]). When empty (the default) the single
     * [targetOs] / [targetArch] target is built exactly as before,
     * with the product flattened into [outputFolder]. When set,
     * each product goes to `outputFolder/<os>-<arch>/` so same-named
     * libraries do not overwrite each other, and [targetOs] is
     * ignored.
     *
     * Skip rule: in multi-target mode a `macos` entry is skipped
     * (with a warning, without failing the build) when
     * [appleSdkPath] is not set -- the remaining targets still
     * build. Set [appleSdkPath] to include macOS in a multi-target
     * build, or build macOS on its own via `targetOs=macos`, which
     * keeps using Zig's libSystem stubs without an SDK.
     *
     * Can also be set from the command line / CI via
     * `-Pjni.targets=windows,linux,macos:aarch64` (an explicit
     * `jni { }` value wins).
     */
    abstract val targets: ListProperty<String>

    /**
     * Optional path to an extracted Apple (macOS) SDK, used as the
     * CMake sysroot (`CMAKE_OSX_SYSROOT`) for `macos` targets so the
     * native code can use real Apple framework headers. The SDK
     * cannot be downloaded automatically (Xcode.xip requires an
     * Apple ID login), so the user supplies the path. Accepted
     * shapes: a `MacOSX*.sdk` directory itself, a directory
     * containing one, an `Xcode.app` / `Contents/Developer`
     * directory, or an xtool `darwin.artifactbundle` directory.
     * Pointing this at an `.xip` file fails with instructions to
     * extract it first. When unset (the default), macOS
     * cross-compiles use Zig's bundled libSystem stubs, which is
     * enough for plain JNI C++ but cannot use Apple frameworks.
     * Can also be set via `-Pjni.appleSdkPath=/path/to/sdk`.
     */
    abstract val appleSdkPath: DirectoryProperty

    /**
     * JDK feature version whose headers (`jni.h` / `jni_md.h`) are
     * downloaded for the target OS, e.g. `17`, `21`, `25`, `27`.
     * The newest GA Temurin build of that version is fetched via the
     * Adoptium API, so changing the number is enough. Default: `17`.
     * Can also be set via `-Pjni.jdkVersion=21`.
     */
    abstract val jdkVersion: Property<String>

    /**
     * Optional per-OS download URL overrides for the target JDK archive,
     * keyed by `windows` / `linux` / `macos`. When empty (the default),
     * Temurin URLs are generated from [jdkVersion].
     */
    abstract val jdkUrls: MapProperty<String, String>

    /**
     * Prefer the Zig compiler (`zig cc` / `zig c++`) over MinGW / GNU /
     * musl cross compilers when both are available. Default: `true`.
     * (In the original script `isForceUseZig` was declared but never
     * actually consulted; the plugin honours it.)
     */
    abstract val forceZig: Property<Boolean>

    /**
     * CMake version AGP should use for `externalNativeBuild.cmake` in
     * Android projects (must be installed in the Android SDK).
     * Default: `3.22.1`. Ignored on desktop JVM projects, and ignored
     * when the user sets `android.externalNativeBuild.cmake.version`
     * explicitly.
     */
    abstract val androidCmakeVersion: Property<String>
}
