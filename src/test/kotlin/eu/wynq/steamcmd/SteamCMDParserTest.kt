package eu.wynq.steamcmd

import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SteamCMDParserTest {
    private val steamCmd = SteamCMD(Path.of("C:\\SteamCMD"))

    @Test
    fun `parseStatusLine maps extra update states`() {
        val reconfiguring = steamCmd.parseStatusLine("Update state (0x3) reconfiguring, progress: 0.00 (0 / 0)")
        val preallocating =
            steamCmd.parseStatusLine("Update state (0x11) preallocating, progress: 8.53 (983870089 / 11530459441)")
        val committing =
            steamCmd.parseStatusLine("Update state (0x101) committing, progress: 3.43 (395043827 / 11530459441)")

        assertIs<Reconfiguring>(reconfiguring)
        assertIs<Preallocating>(preallocating)
        assertIs<Committing>(committing)
        assertTrue(abs(reconfiguring.progress - 0.0f) < 0.0001f)
        assertTrue(abs(preallocating.progress - 8.53f) < 0.0001f)
        assertTrue(abs(committing.progress - 3.43f) < 0.0001f)
    }

    @Test
    fun `parseStatusLine maps validating and downloading regardless of casing and ANSI codes`() {
        val validating =
            steamCmd.parseStatusLine(
                "\u001B[32mUpdate state (0x5) validating, progress: 13.48 (1554089956 / 11530459441)\u001B[0m",
            )
        val downloading =
            steamCmd.parseStatusLine("Update state (0x61) DOWNLOADING, progress: 1.11 (127644881 / 11530459441)")

        assertIs<Validating>(validating)
        assertIs<Downloading>(downloading)
        assertTrue(abs(validating.progress - 13.48f) < 0.0001f)
        assertTrue(abs(downloading.progress - 1.11f) < 0.0001f)
    }

    @Test
    fun `parseStatusLine maps fully installed and already up to date`() {
        val installed = steamCmd.parseStatusLine("Success! App '2430930' fully installed.")
        val upToDate = steamCmd.parseStatusLine("Success! App '2430930' already up to date.")

        assertIs<Installed>(installed)
        assertEquals(2430930, installed.appId)
        assertIs<Installed>(upToDate)
        assertEquals(2430930, upToDate.appId)
    }

    @Test
    fun `parseStatusLine maps failure line without app id`() {
        val failed = steamCmd.parseStatusLine("Error! State is 0x402 after update job.")

        assertIs<Failed>(failed)
        assertEquals(-1, failed.appId)
        assertEquals(SteamCMDErrorCode.SteamConnectionIssue, failed.error)
    }

    @Test
    fun `parseStatusLine tolerates double is typo in failure line`() {
        val failed = steamCmd.parseStatusLine("Error! App '90' state is is 0x2 after update job.")

        assertIs<Failed>(failed)
        assertEquals(90, failed.appId)
        assertEquals(SteamCMDErrorCode.GenericState2, failed.error)
    }

    @Test
    fun `parseAppInfoOutput extracts branches and build ids from noisy stdout`() {
        val sampleLines = listOf(
            "Steam Console Client (c) Valve Corporation",
            "Loading Steam API...OK",
            "AppID : 2430930, change number : 29123456/0, token : 0",
            "\"2430930\"",
            "{",
            "    \"common\"",
            "    {",
            "        \"name\" \"ARK: Survival Ascended Dedicated Server\"",
            "    }",
            "    \"depots\"",
            "    {",
            "        \"branches\"",
            "        {",
            "            \"public\"",
            "            {",
            "                \"buildid\" \"18234567\"",
            "                \"timeupdated\" \"1760000000\"",
            "                \"timebuildupdated\" \"1759999900\"",
            "            }",
            "            \"beta\"",
            "            {",
            "                \"buildid\" \"18234999\"",
            "                \"pwdrequired\" \"1\"",
            "            }",
            "        }",
            "    }",
            "}",
            "Unloading Steam API...OK",
        )

        val info = SteamCMD.parseAppInfoOutput(2430930, sampleLines)
        assertEquals(2430930, info.appId)
        assertEquals("ARK: Survival Ascended Dedicated Server", info.name)
        assertEquals("18234567", info.latestBuildId())
        assertEquals(1760000000L, info.branches["public"]?.timeUpdated)
        assertEquals(1759999900L, info.branches["public"]?.timeBuildUpdated)
        assertFalse(info.branches["public"]?.passwordRequired ?: true)
        assertEquals("18234999", info.latestBuildId("beta"))
        assertTrue(info.branches["beta"]?.passwordRequired ?: false)
    }

    @Test
    fun `parseAppInfoOutput fails clearly when block is missing`() {
        assertFailsWith<IllegalStateException> {
            SteamCMD.parseAppInfoOutput(2430930, listOf("No app info printed"))
        }
    }

    @Test
    fun `extractAppInfoBlock ignores braces inside quoted strings`() {
        val sampleLines = listOf(
            "\"2430930\"",
            "{",
            "    \"common\"",
            "    {",
            "        \"name\" \"Test {With Braces} \\\"quoted\\\"\"",
            "    }",
            "    \"depots\"",
            "    {",
            "        \"branches\"",
            "        {",
            "            \"public\"",
            "            {",
            "                \"buildid\" \"99999999\"",
            "            }",
            "        }",
            "    }",
            "}",
            "trailing garbage",
        )

        val info = SteamCMD.parseAppInfoOutput(2430930, sampleLines)
        assertEquals("Test {With Braces} \"quoted\"", info.name)
        assertEquals("99999999", info.latestBuildId())
    }

    @Test
    fun `VdfParser unescapes backslash before quote in a single pass`() {
        val parsed = VdfParser.parse("\"k\" \"a\\\\\\\"b\\\\\"")
        assertEquals("a\\\"b\\", parsed["k"])
    }
}
