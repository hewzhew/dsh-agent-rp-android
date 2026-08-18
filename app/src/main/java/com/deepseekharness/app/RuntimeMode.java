package com.deepseekharness.app;

/** Selects the runtime boundary used by one Android product flavor. */
final class RuntimeMode {

    enum Kind {
        EMBEDDED,
        EXTERNAL_DEV,
        FIXTURE
    }

    private RuntimeMode() {
    }

    /** @return the runtime kind fixed into the current APK */
    static Kind current() {
        return parse(BuildConfig.RUNTIME_MODE);
    }

    /** Parses the Gradle-owned runtime value and fails loud on a bad build. */
    static Kind parse(String value) {
        if ("embedded".equals(value)) return Kind.EMBEDDED;
        if ("external-dev".equals(value)) return Kind.EXTERNAL_DEV;
        if ("fixture".equals(value)) return Kind.FIXTURE;
        throw new IllegalStateException("Unknown runtime mode: " + value);
    }

    /** @return whether this APK connects to a DSH process on the development host */
    static boolean isExternalDev() {
        return current() == Kind.EXTERNAL_DEV;
    }

    /** @return whether this APK owns the PRoot and DSH process lifecycle */
    static boolean isEmbedded() {
        return current() == Kind.EMBEDDED;
    }
}
