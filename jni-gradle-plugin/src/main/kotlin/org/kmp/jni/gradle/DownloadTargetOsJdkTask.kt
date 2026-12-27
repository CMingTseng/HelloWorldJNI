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
        val urls = jdkUrls.get().ifEmpty { ToolchainSupport.defaultJdkUrls(version) }
        for (target in targetOsList()) {
            downloadAndExtractOne(target, version, urls)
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
    ) {
        val url = urls[target]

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
        } else {
            logger.lifecycle("[downloadTargetOsJdkArchive] Downloading JDK $version for $target from $url")
            download(url, archiveFile, version, target)
            logger.lifecycle(
                "[downloadTargetOsJdkArchive] Downloaded to ${archiveFile.absolutePath} " +
                    "(${archiveFile.length()} bytes)"
            )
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
    private fun download(url: String, destination: File, version: String, target: String) {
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
                response.body().close()
                throw GradleException(
                    "[downloadTargetOsJdkArchive] Download failed with HTTP ${response.statusCode()} for $url"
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

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
