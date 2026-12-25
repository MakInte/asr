package fieldvoice.core.telemetry

/**
 * The log redaction rules (10 §4.9, 08 §10). Applied in this order:
 *
 * 1. Prose: a JSON/quoted string with a space in it (`"transformer down on the main"`) → `"<text>"`,
 *    and kotlinx.serialization's `JSON input: …` echo → `JSON input: <text>`. Transcripts reach
 *    exception messages this way; free text otherwise never enters telemetry (no message parameter).
 * 2. Tokens: JWTs, `Bearer …`/`Basic …`, and `token=`/`password:`-style pairs → `<token>`.
 * 3. URLs: scheme and host stay, path and query go → `https://host/<redacted>`.
 * 4. E-mail addresses → `<email>`.
 * 5. File paths with two or more segments (Session audio paths carry IDs) → `<path>`.
 * 6. UUIDs and ULIDs (Session, shift, user, device IDs) → `<id>`.
 * 7. Long opaque strings (keys, digests, base64) of 32+ characters → `<secret>`.
 * 8. Decimal numbers with four or more decimals (latitude/longitude precision) → `<coord>`.
 */
object DefaultRedactor : Redactor {
    private val rules: List<Pair<Regex, String>> = listOf(
        Regex("\"[^\"\\n]*\\s[^\"\\n]*\"") to "\"<text>\"",
        Regex("(JSON input:).*", RegexOption.DOT_MATCHES_ALL) to "$1 <text>",
        Regex("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]*)?") to "<token>",
        Regex("(?i)\\b(bearer|basic|dpop)\\s+[A-Za-z0-9._~+/=-]+") to "$1 <token>",
        Regex(
            "(?i)\\b(access_token|refresh_token|id_token|token|code_verifier|auth_code|password|passwd|secret|client_secret|api_?key|access_?key|authorization)" +
                "(\"?\\s*[:=]\\s*\"?)[^\\s&\"',;}]+",
        ) to "$1$2<token>",
        Regex("(?i)\\b([a-z][a-z0-9+.-]*://)([^\\s/?#\"']*)[^\\s\"']*") to "$1$2/<redacted>",
        Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}") to "<email>",
        Regex("(?<![\\w:/<])(?:/[\\w.@%+=-]+){2,}/?") to "<path>",
        Regex("(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b") to "<id>",
        Regex("\\b[0-7][0-9A-HJKMNP-TV-Z]{25}\\b") to "<id>",
        Regex("\\b[A-Za-z0-9+/_-]{32,}={0,2}") to "<secret>",
        Regex("-?\\b\\d{1,3}\\.\\d{4,}") to "<coord>",
    )

    override fun scrub(s: String): String = rules.fold(s) { acc, (re, to) -> re.replace(acc, to) }
}
