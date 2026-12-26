package eu.wynq.steamcmd

import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Handles downloading and installing SteamCMD to a specified directory.
 *
 * @property installPath The path where SteamCMD will be installed.
 */
class Installer(
    val installPath: Path = defaultInstallPath(),
    private val connectTimeout: Duration = 15.seconds,
    private val readTimeout: Duration = 60.seconds,
) {
    private val isWindows: Boolean
        get() = System.getProperty("os.name").lowercase().contains("win")

    private val downloadUrl: String
        get() = if (isWindows) {
            WINDOWS_DOWNLOAD_URL
        } else {
            throw UnsupportedOperationException("Unsupported operating system: ${System.getProperty("os.name")}")
        }

    private val commandName: String
        get() = if (isWindows) {
            "steamcmd.exe"
        } else {
            throw UnsupportedOperationException("Unsupported operating system: ${System.getProperty("os.name")}")
        }

    val cmdPath: Path
        get() = installPath.resolve(commandName)

    internal fun resolveInstallEntryPath(entryName: String): Path {
        val normalizedInstallPath = installPath.toAbsolutePath().normalize()
        val resolvedPath = normalizedInstallPath.resolve(entryName).normalize()
        if (!resolvedPath.startsWith(normalizedInstallPath)) {
            throw SecurityException("Blocked zip entry outside install directory: $entryName")
        }
        return resolvedPath
    }

    internal fun extractZipSafely(
        zipPath: Path,
        maxEntries: Int = MAX_ZIP_ENTRIES,
        maxTotalBytes: Long = MAX_ZIP_TOTAL_BYTES,
    ) {
        var entryCount = 0
        var totalBytesWritten = 0L
        val buffer = ByteArray(COPY_BUFFER_SIZE)

        ZipFile(zipPath.toFile()).use { zipFile ->
            val entries = zipFile.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                entryCount++
                if (entryCount > maxEntries) {
                    throw SecurityException("Zip archive exceeds maximum allowed entry count ($maxEntries)")
                }

                val outputPath = resolveInstallEntryPath(entry.name)
                if (entry.isDirectory) {
                    Files.createDirectories(outputPath)
                } else {
                    Files.createDirectories(outputPath.parent)
                    zipFile.getInputStream(entry).use { input ->
                        Files.newOutputStream(outputPath).use { output ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                totalBytesWritten += read.toLong()
                                if (totalBytesWritten > maxTotalBytes) {
                                    throw SecurityException(
                                        "Zip archive exceeds maximum allowed decompressed size ($maxTotalBytes bytes)",
                                    )
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                }
            }
        }
    }

    /** Checks if SteamCMD is already installed. */
    fun isInstalled(): Boolean = cmdPath.exists()

    /**
     * Installs SteamCMD by downloading and extracting it if not already installed.
     * @return [Result] indicating success or failure.
     */
    fun install(): Result<Boolean> {
        if (isInstalled()) {
            return Result.success(true)
        }

        val tempFile = try {
            Files.createDirectories(installPath)
            Files.createTempFile("steamcmd", ".zip")
        } catch (e: Exception) {
            return Result.failure(e)
        }

        return try {
            downloadTo(tempFile)
            extractZipSafely(tempFile)
            if (isInstalled()) {
                Result.success(true)
            } else {
                Result.failure(
                    IllegalStateException("Installation failed, command not found at: ${cmdPath.toAbsolutePath()}"),
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            try {
                Files.deleteIfExists(tempFile)
            } catch (_: Exception) {
                // Best-effort temp archive cleanup.
            }
        }
    }

    private fun downloadTo(destination: Path) {
        val connection = (URI(downloadUrl).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = this@Installer.connectTimeout.inWholeMilliseconds.toInt()
            readTimeout = this@Installer.readTimeout.inWholeMilliseconds.toInt()
            instanceFollowRedirects = true
        }
        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IllegalStateException("Failed to download SteamCMD archive: HTTP $status")
            }
            connection.inputStream.use { input ->
                Files.newOutputStream(destination).use { output ->
                    input.copyTo(output)
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val WINDOWS_DOWNLOAD_URL = "https://steamcdn-a.akamaihd.net/client/installer/steamcmd.zip"
        internal const val MAX_ZIP_ENTRIES = 1_000
        internal const val MAX_ZIP_TOTAL_BYTES = 256L * 1024L * 1024L
        private const val COPY_BUFFER_SIZE = 8_192

        fun defaultInstallPath(): Path =
            Path.of(System.getProperty("user.home"), "AppData", "Local", "SteamCMD")
    }
}
