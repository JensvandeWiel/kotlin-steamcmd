package eu.wynq.steamcmd

import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InstallerTest {
    @Test
    fun `resolveInstallEntryPath keeps files inside install dir`() {
        val installPath = Files.createTempDirectory("steamcmd-install")
        try {
            val installer = Installer(installPath)
            val resolved = installer.resolveInstallEntryPath("steamcmd.exe")
            assertTrue(resolved.startsWith(installPath.toAbsolutePath().normalize()))
        } finally {
            installPath.toFile().deleteRecursively()
        }
    }

    @Test
    fun `resolveInstallEntryPath blocks zip slip entries`() {
        val installPath = Files.createTempDirectory("steamcmd-install")
        try {
            val installer = Installer(installPath)
            assertFailsWith<SecurityException> {
                installer.resolveInstallEntryPath("..\\..\\Windows\\System32\\bad.exe")
            }
        } finally {
            installPath.toFile().deleteRecursively()
        }
    }

    @Test
    fun `extractZipSafely enforces entry count and total byte limits`() {
        val installPath = Files.createTempDirectory("steamcmd-zip-limit")
        val zipPath = Files.createTempFile("steamcmd-test", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
                repeat(4) { idx ->
                    zip.putNextEntry(ZipEntry("file-$idx.txt"))
                    zip.write("1234567890".toByteArray())
                    zip.closeEntry()
                }
            }

            val installer = Installer(installPath)
            assertFailsWith<SecurityException> {
                installer.extractZipSafely(zipPath, maxEntries = 2)
            }
            assertFailsWith<SecurityException> {
                installer.extractZipSafely(zipPath, maxTotalBytes = 25L)
            }
        } finally {
            Files.deleteIfExists(zipPath)
            installPath.toFile().deleteRecursively()
        }
    }
}
