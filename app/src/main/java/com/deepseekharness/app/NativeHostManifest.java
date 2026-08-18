package com.deepseekharness.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Objects;

/** Versioned, read-only description of the native host available to DSH. */
public final class NativeHostManifest {

    public static final String PROTOCOL_ID = "dsh.native-host";
    public static final int PROTOCOL_VERSION = 1;
    public static final String ENV_ENDPOINT = "DSH_NATIVE_HOST_ENDPOINT";

    private final String packageName;
    private final String appVersion;
    private final String runtimeFlavor;
    private final String dshVersion;

    /**
     * Creates the manifest published by one Android host process.
     *
     * @param packageName installed Android application id
     * @param appVersion installed Android application version
     * @param runtimeFlavor runtime flavor, currently {@code real} or {@code mock}
     * @param dshVersion pinned DSH version launched by the host
     */
    public NativeHostManifest(String packageName, String appVersion, String runtimeFlavor,
                              String dshVersion) {
        this.packageName = Objects.requireNonNull(packageName, "packageName");
        this.appVersion = Objects.requireNonNull(appVersion, "appVersion");
        this.runtimeFlavor = Objects.requireNonNull(runtimeFlavor, "runtimeFlavor");
        this.dshVersion = Objects.requireNonNull(dshVersion, "dshVersion");
    }

    /**
     * Serializes the stable discovery response consumed by a DSH host provider.
     *
     * @return protocol manifest JSON
     */
    public String toJson() {
        try {
            JSONObject host = new JSONObject()
                    .put("platform", "android")
                    .put("packageName", packageName)
                    .put("appVersion", appVersion)
                    .put("runtimeFlavor", runtimeFlavor)
                    .put("dshVersion", dshVersion);
            JSONObject hostInfo = new JSONObject()
                    .put("id", "host.info")
                    .put("version", 1)
                    .put("access", "read-only");
            return new JSONObject()
                    .put("protocol", PROTOCOL_ID)
                    .put("version", PROTOCOL_VERSION)
                    .put("host", host)
                    .put("capabilities", new JSONArray().put(hostInfo))
                    .toString();
        } catch (JSONException e) {
            throw new IllegalStateException("Native host manifest serialization failed", e);
        }
    }
}
