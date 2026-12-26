package eu.wynq.steamcmd

/**
 * Minimal Valve Data Format (VDF / ACF) parser for SteamCMD `app_info_print` output
 * and `appmanifest_*.acf` files.
 */
object VdfParser {
    private val TOKEN_REGEX = Regex("""\"((?:\\.|[^\"\\])*)\"|([{}])""")

    fun parse(input: String): Map<String, Any> {
        val tokens = tokenize(input).iterator()
        return parseObject(tokens)
    }

    private fun tokenize(input: String): List<String> =
        TOKEN_REGEX.findAll(input).mapNotNull { match ->
            match.groups[1]?.value?.let(::unescape) ?: match.groups[2]?.value
        }.toList()

    private fun unescape(raw: String): String {
        if ('\\' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                val next = raw[i + 1]
                when (next) {
                    '\\', '"' -> {
                        out.append(next)
                        i += 2
                        continue
                    }
                }
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun parseObject(tokens: Iterator<String>): Map<String, Any> {
        val map = linkedMapOf<String, Any>()
        var currentKey: String? = null

        while (tokens.hasNext()) {
            val token = tokens.next()
            when (token) {
                "}" -> return map
                "{" -> {
                    val key = currentKey
                        ?: throw IllegalArgumentException("Malformed VDF: found '{' without a preceding key.")
                    map[key] = parseObject(tokens)
                    currentKey = null
                }
                else -> {
                    if (currentKey == null) {
                        currentKey = token
                    } else {
                        map[currentKey] = token
                        currentKey = null
                    }
                }
            }
        }
        return map
    }
}

/**
 * Branch metadata from SteamCMD `app_info_print`.
 */
data class BranchInfo(
    val name: String,
    val buildId: String?,
    val timeUpdated: Long? = null,
    val timeBuildUpdated: Long? = null,
    val passwordRequired: Boolean = false,
)

/**
 * Structured app info parsed from SteamCMD `app_info_print <appId>`.
 */
data class SteamAppInfo(
    val appId: Int,
    val name: String?,
    val branches: Map<String, BranchInfo>,
    val raw: Map<String, Any>,
) {
    fun latestBuildId(branch: String = "public"): String? = branches[branch]?.buildId
}
