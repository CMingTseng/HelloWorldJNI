package org.kmp.jni.gradle

import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.CopySpec
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileCopyDetails
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RelativePath
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.Locale
import javax.inject.Inject

/**
 * Downloads the target-OS JDK archive(s) and extracts only their
 * `include/` folder to `build/JDK<version>/define/<targetOs>/include`,
 * so CMake can compile against the target's `jni.h` / `jni_md.h` when
 * cross-compiling. In multi-target mode (`jni.targets`) one archive is
 * fetched per distinct target OS; a `macos` entry without
 * `jni.appleSdkPath` is skipped here too (buildNativeLib warns and
 * skips producing it), so no macOS JDK is downloaded for nothing.
 *
 * Replaces the original `de.undercouch.download` task: the download is
 * done with the JDK [HttpClient] (streamed to disk, redirects followed,
 * `https.proxyHost` system properties honoured), so the plugin has no
 * external dependencies.
 */
abstract class DownloadTargetOsJdkTask @Inject constructor(
    private val archiveOperations: ArchiveOperations,
    private val fileSystemOperations: FileSystemOperations,
) : DefaultTask() {

    @get:Input
    abstract val targetOs: Property<String>

    /** Multi-target entries (`jni.targets`); empty = single [targetOs]. */
    @get:Input
    abstract val targets: ListProperty<String>

    /** Default arch for `jni.targets` entries without one. */
    @get:Input
    abstract val targetArch: Property<String>

    /**
     * `jni.appleSdkPath` as a plain path string, only used to decide
     * whether a multi-target `macos` entry will actually be built.
     */
    @get:Input
    @get:Optional
    abstract val appleSdkPath: Property<String>

    @get:Input
    abstract val jdkVersion: Property<String>

    @get:Input
    abstract val jdkUrls: MapProperty<String, String>

    /** `build/JDK<version>` — holds `download/` and `define/<targetOs>/include`. */
    @get:OutputDirectory
    abstract val jdkDir: DirectoryProperty

    @TaskAction
    fun downloadAndExtract() {
        val version = jdkVersion.get()
        val customUrls = jdkUrls.get()
        val urls = customUrls.ifEmpty { ToolchainSupport.defaultJdkUrls(version) }
        for (target in targetOsList()) {
            downloadAndExtractOne(target, version, urls, customUrls.isEmpty())
        }
    }

    /**
     * Distinct target OSes whose JDK headers are needed. Single-target
     * mode: just [targetOs]. Multi-target mode: every OS in [targets],
     * except `macos` when `jni.appleSdkPath` is unset (that entry is
     * skipped by buildNativeLib, so its headers are not needed).
     */
    private fun targetOsList(): List<String> {
        val entries = targets.get()
        if (entries.isEmpty()) {
            return listOf(ToolchainSupport.normalizeOs(targetOs.get()))
        }
        val parsed = ToolchainSupport.parseTargets(entries, targetArch.get())
        val macosSkipped = appleSdkPath.orNull.isNullOrBlank()
        return parsed.map { it.os }.distinct().filter { os ->
            if (os == "macos" && macosSkipped) {
                logger.lifecycle(
                    "[downloadTargetOsJdkArchive] Skipping macOS JDK download: " +
                        "multi-target build without jni.appleSdkPath " +
                        "(macOS output will be skipped by buildNativeLib)."
                )
                false
            } else {
                true
            }
        }
    }

    private fun downloadAndExtractOne(
        target: String,
        version: String,
        urls: Map<String, String>,
        useAdoptiumAssets: Boolean,
    ) {
        var url = urls[target]
        var expectedChecksum: String? = null
        if (useAdoptiumAssets && !url.isNullOrBlank()) {
            // Default route: ask the Adoptium assets API for the
            // direct archive link + sha256 checksum so the download
            // can be verified. Custom jni.jdkUrls skip this entirely
            // (direct download, no checksum).
            val resolved = resolveAdoptiumAsset(version, target)
            if (resolved != null) {
                url = resolved.first
                expectedChecksum = resolved.second
            }
            // resolved == null: assets lookup failed non-fatally and
            // already warned; fall back to the binary/latest URL.
        }

        val baseDir = jdkDir.get().asFile
        val includeDir = File(baseDir, "define/$target/include")
        includeDir.mkdirs()

        if (url.isNullOrBlank()) {
            logger.warn(
                "[downloadTargetOsJdkArchive] No JDK download URL for target OS '$target'; " +
                    "skipping. buildNativeLib will fall back to the local JDK headers."
            )
            return
        }

        // The Adoptium API latest endpoint has no file extension in
        // the URL (it 307-redirects to the real archive), so fall
        // back to the target OS convention: Windows JDKs ship as
        // .zip, Linux/macOS as .tar.gz.
        val archiveExtension = when {
            url.endsWith(".zip") -> "zip"
            url.endsWith(".tar.gz") || url.endsWith(".tgz") -> "tar.gz"
            target == "windows" -> "zip"
            else -> "tar.gz"
        }
        val downloadDir = File(baseDir, "download").apply { mkdirs() }
        val archiveFile = File(downloadDir, "$target.$archiveExtension")

        if (archiveFile.isFile && archiveFile.length() > 0) {
            logger.lifecycle(
                "[downloadTargetOsJdkArchive] Reusing downloaded JDK archive: ${archiveFile.absolutePath}"
            )
            verifyChecksum(archiveFile, expectedChecksum, version, target)
        } else {
            logger.lifecycle("[downloadTargetOsJdkArchive] Downloading JDK $version for $target from $url")
            download(url, archiveFile, version, target, useAdoptiumAssets)
            logger.lifecycle(
                "[downloadTargetOsJdkArchive] Downloaded to ${archiveFile.absolutePath} " +
                    "(${archiveFile.length()} bytes)"
            )
            verifyChecksum(archiveFile, expectedChecksum, version, target)
        }

        // Re-extract from scratch so a changed URL/version cannot leave
        // stale headers behind (same as the original deleteRecursively).
        val defineDir = File(baseDir, "define/$target")
        if (defineDir.exists()) defineDir.deleteRecursively()
        includeDir.mkdirs()

        logger.lifecycle(
            "[downloadTargetOsJdkArchive] Extracting 'include' folder to ${includeDir.absolutePath}"
        )
        val archiveTree = when (archiveExtension) {
            "zip" -> archiveOperations.zipTree(archiveFile)
            else -> archiveOperations.tarTree(archiveOperations.gzip(archiveFile))
        }
        fileSystemOperations.copy(object : Action<CopySpec> {
            override fun execute(spec: CopySpec) {
                spec.from(archiveTree)
                spec.include("**/include/**")
                spec.exclude("**/include/demo/**")
                spec.setIncludeEmptyDirs(false)
                spec.eachFile(object : Action<FileCopyDetails> {
                    override fun execute(details: FileCopyDetails) {
                        val segments = details.relativePath.segments.toList()
                        val includeIndex = segments.lastIndexOf("include")
                        if (includeIndex < 0) {
                            details.exclude()
                        } else {
                            val rest = segments.drop(includeIndex + 1)
                            if (rest.isEmpty()) {
                                details.exclude()
                            } else {
                                details.setRelativePath(
                                    RelativePath(true, *rest.toTypedArray())
                                )
                            }
                        }
                    }
                })
                spec.into(includeDir)
            }
        })

        val jniHeader = File(includeDir, "jni.h")
        if (!jniHeader.isFile) {
            throw GradleException(
                "[downloadTargetOsJdkArchive] Extraction finished but jni.h was not found at " +
                    "${jniHeader.absolutePath}. Check the JDK archive URL for target '$target': $url"
            )
        }
        logger.lifecycle("[downloadTargetOsJdkArchive] Verified jni.h at ${jniHeader.absolutePath}")
    }

    /**
     * Streams the archive to a `.part` file, logging progress every
     * 10% when the server reports a Content-Length (the Adoptium API
     * 307-redirects to the real archive, whose response carries one).
     * Without a Content-Length no percentage is printed, only the
     * final size.
     */
    private fun download(
        url: String,
        destination: File,
        version: String,
        target: String,
        guidanceOn404: Boolean,
    ) {
        val client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.ALWAYS)
            .connectTimeout(Duration.ofMinutes(2))
            .build()
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMinutes(30))
            .header("User-Agent", "org.kmp.jni-gradle-plugin")
            .GET()
            .build()
        val tempFile = File(destination.parentFile, destination.name + ".part")
        try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            if (response.statusCode() !in 200..299) {
                val status = response.statusCode()
                response.body().close()
                if (status == 404 && guidanceOn404) {
                    throw unknownJdkVersion(version, target)
                }
                throw GradleException(
                    "[downloadTargetOsJdkArchive] Download failed with HTTP $status for $url"
                )
            }
            val totalBytes = response.headers()
                .firstValueAsLong("Content-Length").orElse(-1L)
            var downloadedBytes = 0L
            var nextPercentToReport = 10
            response.body().use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        if (totalBytes > 0) {
                            val percent = (downloadedBytes * 100 / totalBytes).toInt()
                            while (nextPercentToReport <= 100 &&
                                percent >= nextPercentToReport
                            ) {
                                logger.lifecycle(
                                    "[downloadTargetOsJdkArchive] Downloading JDK $version " +
                                        "for $target: $nextPercentToReport% " +
                                        "(${formatMb(downloadedBytes)} / ${formatMb(totalBytes)})"
                                )
                                nextPercentToReport += 10
                            }
                        }
                    }
                }
            }
            if (totalBytes <= 0) {
                logger.lifecycle(
                    "[downloadTargetOsJdkArchive] Downloaded JDK $version for $target: " +
                        formatMb(downloadedBytes) + " (Content-Length unknown)"
                )
            }
            Files.move(
                tempFile.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: GradleException) {
            tempFile.delete()
            throw e
        } catch (e: Exception) {
            tempFile.delete()
            throw GradleException(
                "[downloadTargetOsJdkArchive] Failed to download JDK archive from $url: ${e.message}",
                e,
            )
        }
    }

    /**
     * Resolves the default Adoptium route for [version] / [target]
     * to (package link, sha256 checksum). Accepted version forms:
     * main version "17" (latest GA, via assets/latest), exact
     * "17.0.11+9" (pinned, via assets/version with binary/version
     * fallback), and full "17.0.11" (build number resolved through
     * assets/feature_releases; never guessed).
     *
     * A version that does not exist fails with dynamic guidance
     * (see [unknownJdkVersion]). Other lookup failures only warn
     * and return null, so the caller falls back to the
     * binary/latest or binary/version endpoint without checksum
     * verification instead of failing the whole download.
     */
    private fun resolveAdoptiumAsset(
        version: String,
        target: String,
    ): Pair<String, String?>? {
        val trimmed = version.trim()
        return when {
            ToolchainSupport.isMainJdkVersion(trimmed) ->
                resolveFromAssets(
                    ToolchainSupport.adoptiumAssetsUrl(trimmed, target),
                    version, target, failOn404 = true,
                )
            trimmed.contains('+') ->
                resolveFromAssets(
                    "https://api.adoptium.net/v3/assets/version/jdk-" +
                        trimmed.replace("+", "%2B") +
                        "?architecture=" + adoptiumArch(target) +
                        "&image_type=jdk&jvm_impl=hotspot" +
                        "&os=" + adoptiumOs(target) + "&vendor=eclipse",
                    version, target, failOn404 = false,
                )
            else -> resolveFullVersionWithoutBuild(trimmed, target)
        }
    }

    private fun adoptiumOs(target: String): String = when (target) {
        "windows" -> "windows"
        "macos" -> "mac"
        else -> "linux"
    }

    private fun adoptiumArch(target: String): String =
        if (target == "macos") "aarch64" else "x64"

    /**
     * Fetches an Adoptium assets JSON document and extracts the
     * first package link/checksum. With [failOn404], a 404 or empty
     * result means the version does not exist and fails with
     * guidance; otherwise it warns and returns null (fallback).
     */
    private fun resolveFromAssets(
        assetsUrl: String,
        version: String,
        target: String,
        failOn404: Boolean,
    ): Pair<String, String?>? {
        val fetched = httpGet(assetsUrl)
        if (fetched == null) {
            logger.warn(
                "[downloadTargetOsJdkArchive] Could not query the Adoptium " +
                    "assets API for JDK $version ($target); falling back " +
                    "to the binary endpoint without checksum verification."
            )
            return null
        }
        val (status, body) = fetched
        if (status == 404 || body.isBlank() || body.trim() == "[]") {
            if (failOn404) throw unknownJdkVersion(version, target)
            logger.warn(
                "[downloadTargetOsJdkArchive] Adoptium assets API has no " +
                    "entry for JDK $version ($target); falling back to " +
                    "the binary endpoint without checksum verification."
            )
            return null
        }
        if (status !in 200..299) {
            logger.warn(
                "[downloadTargetOsJdkArchive] Adoptium assets API returned " +
                    "HTTP $status for JDK $version ($target); falling back " +
                    "to the binary endpoint without checksum verification."
            )
            return null
        }
        // Minimal extraction, no JSON dependency: the package object
        // ("binary": { "package": { ... } }) holds "link"/"checksum".
        val packageIndex = body.indexOf("\"package\"")
        val link = jsonStringField(body, "link", packageIndex)
        val checksum = jsonStringField(body, "checksum", packageIndex)
        if (link.isNullOrBlank()) {
            logger.warn(
                "[downloadTargetOsJdkArchive] Could not parse the Adoptium " +
                    "assets API response for JDK $version ($target); " +
                    "falling back to the binary endpoint without " +
                    "checksum verification."
            )
            return null
        }
        if (checksum.isNullOrBlank()) {
            logger.warn(
                "[downloadTargetOsJdkArchive] Adoptium assets API gave no " +
                    "checksum for JDK $version ($target); downloading " +
                    "without checksum verification."
            )
        }
        return link to checksum
    }

    /**
     * Resolves "17.0.11" (no build number) by looking the exact
     * build up in assets/feature_releases, then resolving that
     * exact version. If the build cannot be determined, fails with
     * guidance instead of guessing a build number.
     */
    private fun resolveFullVersionWithoutBuild(
        version: String,
        target: String,
    ): Pair<String, String?>? {
        val url = ToolchainSupport.adoptiumFeatureReleasesUrl(version, target)
        val fetched = httpGet(url)
        if (fetched != null && fetched.first in 200..299) {
            val buildPattern = Regex(
                "\"" + Regex.escape(version) + "\\+(\\d+)\""
            )
            val match = buildPattern.find(fetched.second)
            if (match != null) {
                val exact = version + "+" + match.groupValues[1]
                logger.lifecycle(
                    "[downloadTargetOsJdkArchive] Resolved JDK $version " +
                        "to exact build $exact via Adoptium " +
                        "feature_releases."
                )
                val resolved = resolveAdoptiumAsset(exact, target)
                if (resolved != null) return resolved
                // Assets lookup for the exact build failed; hand the
                // caller the pinned binary/version URL directly.
                val fallback = ToolchainSupport.defaultJdkUrls(exact)[target]
                if (fallback != null) return fallback to null
            }
        }
        throw GradleException(
            "[downloadTargetOsJdkArchive] Could not resolve JDK version " +
                "'$version' to an exact Adoptium build (no build number " +
                "given and feature_releases lookup found none). Use a " +
                "main version such as \"17\" for the latest GA, or an " +
                "exact version with build such as \"17.0.11+9\" to pin " +
                "a release; set it in jni { jdkVersion } or pass " +
                "-Pjni.jdkVersion=17."
        )
    }

    /** GET [url]; (status, body), or null on network failure. */
    private fun httpGet(url: String): Pair<Int, String>? {
        return try {
            val client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofMinutes(2))
                .build()
            val request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(2))
                .header("User-Agent", "org.kmp.jni-gradle-plugin")
                .header("Accept", "application/json")
                .GET()
                .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            response.statusCode() to response.body()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Guidance for a non-existent JDK version. Starts from the
     * built-in snapshot in [ToolchainSupport] (scanned
     * 2026-12-27) so the list shows even offline, then overrides
     * it with the live Adoptium list (info/available_releases)
     * when reachable, so future feature versions appear without
     * a plugin update. Includes an LTS rollback suggestion: the
     * nearest LTS at or below the requested main version, else
     * the most recent LTS.
     */
    private fun unknownJdkVersion(version: String, target: String): GradleException {
        var releases = ToolchainSupport.JDK_AVAILABLE_MAIN_VERSIONS
        var lts = ToolchainSupport.JDK_LTS_MAIN_VERSIONS
        var source = "built-in snapshot " +
            ToolchainSupport.JDK_SNAPSHOT_DATE
        val fetched = httpGet("https://api.adoptium.net/v3/info/available_releases")
        if (fetched != null && fetched.first in 200..299) {
            val liveReleases = jsonIntArray(fetched.second, "available_releases")
            val liveLts = jsonIntArray(fetched.second, "available_lts_releases")
            if (liveReleases.isNotEmpty()) {
                releases = liveReleases
                if (liveLts.isNotEmpty()) {
                    lts = liveLts
                }
                source = "live from Adoptium"
            }
        }
        val requestedMain = version.substringBefore('.')
            .substringBefore('+').toIntOrNull()
        val rollback = if (requestedMain != null) {
            lts.filter { it <= requestedMain }.maxOrNull()
                ?: lts.maxOrNull()
                ?: ToolchainSupport.JDK_MOST_RECENT_LTS
        } else {
            lts.maxOrNull() ?: ToolchainSupport.JDK_MOST_RECENT_LTS
        }
        return GradleException(
            "[downloadTargetOsJdkArchive] JDK version '$version' was not " +
                "found on Adoptium for target '$target' (no GA Temurin " +
                "build). Available main versions (" + source + "): " +
                releases.joinToString(", ") +
                " (LTS: " + lts.joinToString(", ") + ")." +
                " Rollback suggestion: use the nearest LTS, " +
                "-Pjni.jdkVersion=" + rollback +
                " (or set jdkVersion.set(\"" + rollback + "\"))." +
                " A main version resolves to that version's latest " +
                "(or final) stable GA: LTS versions keep receiving " +
                "security updates, non-LTS versions stop at their " +
                "final stable and are no longer updated, so prefer " +
                "an LTS (currently " +
                ToolchainSupport.JDK_MOST_RECENT_LTS +
                ") for production use." +
                " jni.jdkVersion accepts a main version such as \"17\" " +
                "(latest GA of that version), a full version such as " +
                "\"17.0.11\", or an exact version with build such as " +
                "\"17.0.11+9\" (pinned). Fix jni.jdkVersion in the " +
                "jni { } block or pass -Pjni.jdkVersion=17, or override " +
                "jni.jdkUrls with a direct archive URL."
        )
    }

    /** Ints of the first `"field": [ ... ]` array in [body]. */
    private fun jsonIntArray(body: String, field: String): List<Int> {
        val match = Regex(
            "\"" + Regex.escape(field) + "\"\\s*:\\s*\\[([^\\]]*)\\]"
        ).find(body) ?: return emptyList()
        return match.groupValues[1]
            .split(',')
            .mapNotNull { it.trim().toIntOrNull() }
    }

    /** Value of the first `"field": "..."` at or after [fromIndex]. */
    private fun jsonStringField(body: String, field: String, fromIndex: Int): String? {
        val start = if (fromIndex >= 0) fromIndex else 0
        val match = Regex(
            "\"" + Regex.escape(field) + "\"\\s*:\\s*\"([^\"]*)\""
        ).find(body, start) ?: return null
        return match.groupValues[1]
    }

    /**
     * Verifies [archiveFile] against the Adoptium sha256
     * [expectedChecksum]; a mismatch deletes the file and fails, so
     * a corrupt or tampered archive is never extracted and the next
     * run re-downloads. No-op when no checksum is available (custom
     * jni.jdkUrls or assets-API fallback).
     */
    private fun verifyChecksum(
        archiveFile: File,
        expectedChecksum: String?,
        version: String,
        target: String,
    ) {
        if (expectedChecksum.isNullOrBlank()) return
        val digest = MessageDigest.getInstance("SHA-256")
        archiveFile.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expectedChecksum.trim(), ignoreCase = true)) {
            archiveFile.delete()
            throw GradleException(
                "[downloadTargetOsJdkArchive] SHA-256 checksum mismatch for " +
                    "JDK $version ($target) archive ${archiveFile.name}: " +
                    "expected $expectedChecksum but got $actual. The file " +
                    "was deleted; re-run to download it again."
            )
        }
        logger.lifecycle(
            "[downloadTargetOsJdkArchive] SHA-256 checksum verified for " +
                "JDK $version ($target)."
        )
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
