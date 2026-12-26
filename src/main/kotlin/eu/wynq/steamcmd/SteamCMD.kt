package eu.wynq.steamcmd

import com.pty4j.PtyProcessBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs SteamCMD commands, parses progress/status updates, and fetches typed app info.
 *
 * @constructor Accepts the path to the SteamCMD installation.
 */
class SteamCMD(steamCmdPath: Path) {
    private val installer: Installer = Installer(steamCmdPath)

    /**
     * Runs SteamCMD commands and emits raw lines from stdout/PTY (running on [Dispatchers.IO]).
     *
     * Handles both `\n` and `\r`-terminated progress lines and optionally strips ANSI escape sequences.
     *
     * @param commands List of SteamCMD commands (without leading `+`).
     * @param stripAnsi Whether to strip ANSI/OSC control sequences from emitted lines.
     * @throws IOException if SteamCMD is not installed.
     * @throws SteamCmdExitException if SteamCMD exits with an error code other than 0 or 7.
     */
    fun runRawAsFlow(commands: List<String>, stripAnsi: Boolean = true): Flow<String> =
        runProcessAsFlow(commands, stripAnsi = stripAnsi, usePty = true)

    private fun runProcessAsFlow(
        commands: List<String>,
        stripAnsi: Boolean,
        usePty: Boolean,
    ): Flow<String> = flow {
        if (!installer.isInstalled()) {
            throw IOException("SteamCMD is not installed at ${installer.installPath}")
        }

        val cmdList = buildCommandList(commands)
        val process = if (usePty) {
            PtyProcessBuilder()
                .setCommand(cmdList.toTypedArray())
                .setInitialColumns(DEFAULT_PTY_COLUMNS)
                .start()
        } else {
            ProcessBuilder(cmdList)
                .redirectErrorStream(true)
                .start()
        }
        try {
            process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val lineBuilder = StringBuilder()
                val charBuffer = CharArray(READ_BUFFER_SIZE)

                suspend fun flushLine() {
                    val rawLine = lineBuilder.toString()
                    lineBuilder.setLength(0)
                    val emitted = if (stripAnsi) stripAnsiSequences(rawLine) else rawLine
                    emit(emitted)
                }

                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = reader.read(charBuffer)
                    if (count == -1) break
                    for (idx in 0 until count) {
                        when (val ch = charBuffer[idx]) {
                            '\n' -> flushLine()
                            '\r' -> if (lineBuilder.isNotEmpty()) flushLine()
                            else -> lineBuilder.append(ch)
                        }
                    }
                }
                if (lineBuilder.isNotEmpty()) flushLine()
            }

            val exitCode = process.waitFor()
            // Exit code 0 means success; 7 is also emitted by SteamCMD on benign warnings/no-op updates.
            if (exitCode != 0 && exitCode != STEAMCMD_BENIGN_EXIT_CODE) {
                throw SteamCmdExitException(exitCode)
            }
        } finally {
            if (process.isAlive) {
                process.destroy()
                if (process.isAlive) {
                    process.destroyForcibly()
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Runs a list of SteamCMD commands as a coroutine flow, emitting parsed [Status] updates.
     */
    fun runAsFlow(commands: List<String>): Flow<Status> = flow {
        try {
            runRawAsFlow(commands, stripAnsi = true).collect { line ->
                parseStatusLine(line)?.let { status -> emit(status) }
            }
        } catch (ex: SteamCmdExitException) {
            emit(Error(ex.exitCode))
        }
    }

    /**
     * Fetches and parses app metadata via `steamcmd +login anonymous +app_info_update 1 +app_info_print <appId>`.
     */
    suspend fun getAppInfo(appId: Int, timeout: Duration = 60.seconds): Result<SteamAppInfo> = runCatching {
        require(appId > 0) { "appId must be positive, got $appId" }
        val lines = mutableListOf<String>()
        withTimeout(timeout) {
            // Use a plain pipe instead of ConPTY so long VDF values are never soft-wrapped or tab-expanded.
            runProcessAsFlow(
                commands = listOf(
                    "login anonymous",
                    "app_info_update 1",
                    "app_info_print $appId",
                ),
                stripAnsi = true,
                usePty = false,
            ).collect { lines.add(it) }
        }
        parseAppInfoOutput(appId, lines)
    }

    /**
     * Convenience wrapper around [getAppInfo] returning the build ID for [branch].
     */
    suspend fun getLatestBuildId(
        appId: Int,
        branch: String = "public",
        timeout: Duration = 60.seconds,
    ): Result<String> = getAppInfo(appId, timeout).mapCatching { info ->
        info.latestBuildId(branch)
            ?: throw IllegalStateException("App $appId branch '$branch' has no buildid in SteamCMD app info")
    }

    private fun buildCommandList(commands: List<String>): List<String> = buildList {
        add(installer.cmdPath.toString())
        commands.forEach { add("+$it") }
        add("+quit")
    }

    /**
     * Parses a line of SteamCMD output and returns a [Status] if recognized.
     */
    internal fun parseStatusLine(rawLine: String): Status? {
        val line = stripAnsiSequences(rawLine).trim()
        if (line.isEmpty()) return null

        STEAMCMD_UPDATING_REGEX.find(line)?.let { match ->
            val progress = match.groupValues[1].toFloatOrNull() ?: return null
            val action = match.groupValues[2]
            return if (
                action.equals("Downloading update", ignoreCase = true) ||
                action.equals("Download Complete", ignoreCase = true)
            ) {
                SteamCMDUpdating(progress)
            } else {
                null
            }
        }

        if (line.contains("[----] Installing update...")) return SteamCMDInstalling()
        if (line.contains("[----] Update complete, launching...") || line.contains("-- type 'quit' to exit --")) {
            return Preparing()
        }

        STATUS_REGEX.find(line)?.let { match ->
            val statusType = match.groupValues[1].trim().lowercase().replace(WHITESPACE_REGEX, " ")
            val progress = match.groupValues[2].toFloatOrNull() ?: return null
            return when (statusType) {
                "downloading" -> Downloading(progress)
                "verifying update", "verifying install", "validating" -> Validating(progress)
                "reconfiguring" -> Reconfiguring(progress)
                "preallocating" -> Preallocating(progress)
                "committing" -> Committing(progress)
                else -> null
            }
        }

        SUCCESS_REGEX.find(line)?.let { match ->
            val appId = match.groupValues[1].toIntOrNull() ?: return null
            return Installed(appId)
        }

        FAILURE_REGEX.find(line)?.let { match ->
            val appId = match.groupValues[1].toIntOrNull() ?: return null
            return Failed(appId, SteamCMDErrorCode.fromHexCode(match.groupValues[2]))
        }

        FAILURE_NO_APP_REGEX.find(line)?.let { match ->
            return Failed(-1, SteamCMDErrorCode.fromHexCode(match.groupValues[1]))
        }

        return null
    }

    companion object {
        private const val READ_BUFFER_SIZE = 4_096
        private const val DEFAULT_PTY_COLUMNS = 1_024
        private const val STEAMCMD_BENIGN_EXIT_CODE = 7

        private val ANSI_REGEX = Regex("""\u001B(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001B]*(?:\u0007|\u001B\\)|[@-Z\\-_])""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val STEAMCMD_UPDATING_REGEX =
            Regex(""".*\[\s*(\d+)%]\s*(Downloading update|Download Complete).*""", RegexOption.IGNORE_CASE)
        private val STATUS_REGEX =
            Regex(""".*Update state \([^)]+\)\s+([a-zA-Z ]+), progress: (\d+(?:\.\d+)?).*""", RegexOption.IGNORE_CASE)
        private val SUCCESS_REGEX =
            Regex(""".*Success!\s+App\s+'(\d+)'\s+(?:fully installed|already up to date)\..*""", RegexOption.IGNORE_CASE)
        private val FAILURE_REGEX =
            Regex(
                """^.*Error!\s+App\s+'(\d+)'\s+state\s+is(?:\s+is)?\s+(0x[0-9a-fA-F]+)\s+after update job\..*$""",
                RegexOption.IGNORE_CASE,
            )
        private val FAILURE_NO_APP_REGEX =
            Regex(""".*Error!\s+State\s+is\s+(0x[0-9a-fA-F]+)\s+after update job\..*""", RegexOption.IGNORE_CASE)

        internal fun stripAnsiSequences(input: String): String = ANSI_REGEX.replace(input, "")

        /**
         * Extracts the brace-balanced VDF block for [appId] from SteamCMD's `app_info_print` output
         * and parses it into a [SteamAppInfo].
         */
        @Suppress("UNCHECKED_CAST")
        internal fun parseAppInfoOutput(appId: Int, lines: List<String>): SteamAppInfo {
            val block = extractAppInfoBlock(appId, lines)
                ?: throw IllegalStateException("SteamCMD output did not contain app info block for app $appId")
            val parsed = VdfParser.parse(block)
            val appRoot = parsed[appId.toString()] as? Map<String, Any>
                ?: throw IllegalStateException("Parsed VDF missing root entry for app $appId")

            val common = appRoot["common"] as? Map<String, Any>
            val depots = appRoot["depots"] as? Map<String, Any>
            val rawBranches = depots?.get("branches") as? Map<String, Any>

            val branches = buildMap {
                rawBranches?.forEach { (branchName, value) ->
                    val branchMap = value as? Map<String, Any> ?: return@forEach
                    put(
                        branchName,
                        BranchInfo(
                            name = branchName,
                            buildId = branchMap["buildid"]?.toString(),
                            timeUpdated = branchMap["timeupdated"]?.toString()?.toLongOrNull(),
                            timeBuildUpdated = branchMap["timebuildupdated"]?.toString()?.toLongOrNull(),
                            passwordRequired = branchMap["pwdrequired"]?.toString() == "1",
                        ),
                    )
                }
            }

            return SteamAppInfo(
                appId = appId,
                name = common?.get("name")?.toString(),
                branches = branches,
                raw = appRoot,
            )
        }

        internal fun extractAppInfoBlock(appId: Int, lines: List<String>): String? {
            val headerRegex = Regex("""^\s*"$appId"\s*$""")
            val headerWithBraceRegex = Regex("""^\s*"$appId"\s*\{""")
            var startIndex = -1
            for (i in lines.indices.reversed()) {
                val line = lines[i]
                if (headerWithBraceRegex.containsMatchIn(line) || headerRegex.matches(line)) {
                    startIndex = i
                    break
                }
            }
            if (startIndex < 0) return null

            val builder = StringBuilder()
            var depth = 0
            var opened = false
            for (i in startIndex until lines.size) {
                val line = lines[i]
                builder.appendLine(line)
                var inQuotes = false
                var escaped = false
                for (ch in line) {
                    if (escaped) {
                        escaped = false
                        continue
                    }
                    when (ch) {
                        '\\' -> if (inQuotes) escaped = true
                        '"' -> inQuotes = !inQuotes
                        '{' -> if (!inQuotes) {
                            depth++
                            opened = true
                        }
                        '}' -> if (!inQuotes && opened) {
                            depth--
                            if (depth == 0) {
                                return builder.toString()
                            }
                        }
                    }
                }
            }
            return null
        }
    }
}

/**
 * Thrown when SteamCMD terminates with a non-zero exit code (other than benign exit code 7).
 */
class SteamCmdExitException(val exitCode: Int) : IOException("SteamCMD exited with code $exitCode")
