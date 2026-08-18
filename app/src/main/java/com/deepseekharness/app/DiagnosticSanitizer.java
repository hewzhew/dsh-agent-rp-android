package com.deepseekharness.app;

import java.util.Locale;
import java.util.regex.Pattern;

/** Removes credentials and likely conversation payloads from exported startup diagnostics. */
final class DiagnosticSanitizer {

    private static final Pattern BEARER = Pattern.compile(
            "(?i)(authorization\\s*[:=]\\s*bearer\\s+)[^\\s,;]+", Pattern.MULTILINE);
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|cookie)\\s*[:=]\\s*)[^\\s,;]+",
            Pattern.MULTILINE);
    private static final Pattern URL_USER_INFO = Pattern.compile("(?i)(https?://)[^\\s/@]+@");
    private static final Pattern URL_SECRET_QUERY = Pattern.compile(
            "(?i)([?&](?:key|token|access_token|code)=)[^&#\\s]+");

    private DiagnosticSanitizer() {
    }

    /**
     * Redacts credentials and optionally removes lines likely to contain user or character text.
     *
     * @param input diagnostic text
     * @param configuredApiKey exact configured API key, which is never returned
     * @param omitUserContent whether likely request and character payload lines must be omitted
     * @return sanitized diagnostic text
     */
    static String sanitize(String input, String configuredApiKey, boolean omitUserContent) {
        if (input == null || input.isEmpty()) return "";
        String redacted = input;
        if (configuredApiKey != null && !configuredApiKey.isEmpty()) {
            redacted = redacted.replace(configuredApiKey, "<redacted>");
        }
        redacted = BEARER.matcher(redacted).replaceAll("$1<redacted>");
        redacted = SECRET_ASSIGNMENT.matcher(redacted).replaceAll("$1<redacted>");
        redacted = URL_USER_INFO.matcher(redacted).replaceAll("$1<redacted>@");
        redacted = URL_SECRET_QUERY.matcher(redacted).replaceAll("$1<redacted>");
        if (!omitUserContent) return redacted;

        StringBuilder safe = new StringBuilder();
        for (String line : redacted.split("\\R", -1)) {
            String lower = line.toLowerCase(Locale.ROOT);
            boolean payload = lower.contains("\"messages\"")
                    || lower.contains("\"prompt\"")
                    || lower.contains("\"content\"")
                    || lower.contains("first_mes")
                    || lower.contains("mes_example")
                    || lower.contains("character_book")
                    || lower.contains("[user]");
            if (payload) {
                safe.append("[可能包含会话或角色卡内容的日志行已省略]\n");
            } else if (line.length() > 1000) {
                safe.append("[过长日志行已省略]\n");
            } else {
                safe.append(line).append('\n');
            }
        }
        return safe.toString();
    }
}
