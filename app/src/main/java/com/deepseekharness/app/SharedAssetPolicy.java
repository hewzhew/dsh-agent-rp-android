package com.deepseekharness.app;

import java.util.Locale;

/** File-name and media-type policy for Android shares handed to WebView file inputs. */
final class SharedAssetPolicy {

    private static final String[] EXTENSIONS = {".png", ".json", ".jsonl", ".charx"};

    private SharedAssetPolicy() {
    }

    static boolean supports(String name, String mediaType) {
        String normalizedName = normalize(name);
        for (String extension : EXTENSIONS) {
            if (normalizedName.endsWith(extension)) return true;
        }
        String normalizedType = normalize(mediaType);
        return "image/png".equals(normalizedType)
                || "application/json".equals(normalizedType)
                || "application/x-ndjson".equals(normalizedType)
                || "application/jsonl".equals(normalizedType);
    }

    static boolean matchesFileInput(String name, String mediaType, String[] acceptTypes) {
        if (!supports(name, mediaType)) return false;
        if (acceptTypes == null || acceptTypes.length == 0) return true;
        String normalizedName = normalize(name);
        String normalizedType = normalize(mediaType);
        boolean declared = false;
        for (String group : acceptTypes) {
            if (group == null) continue;
            for (String raw : group.split(",")) {
                String accept = normalize(raw.trim());
                if (accept.isEmpty()) continue;
                declared = true;
                if ("*/*".equals(accept)
                        || (accept.startsWith(".") && normalizedName.endsWith(accept))
                        || (accept.endsWith("/*")
                        && normalizedType.startsWith(accept.substring(0, accept.length() - 1)))
                        || accept.equals(normalizedType)) return true;
            }
        }
        return !declared;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
