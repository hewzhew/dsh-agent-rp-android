package com.deepseekharness.app;

/** Immutable artifact versions and digests used by the Android runtime bootstrap. */
public final class RuntimeManifest {

    public static final String ROOTFS_VERSION = "ubuntu-base-24.04.4-arm64";
    public static final String ROOTFS_SHA256 =
            "04207713ece899c3740823d33690441ad3a7f0ded1101aca744e2b0f37ac7ff2";

    public static final String NODE_VERSION = "24.19.0";
    public static final String NODE_SHA256 =
            "01443c1e1a29e531ccad5a46fefa6df490d2189c49f7955904aecdbb0fe86fdc";

    public static final String DSH_VERSION = "0.1.0-rc.7";
    public static final String DSH_NPM_SPEC = "@deepseek-ai/dsh@" + DSH_VERSION;
    public static final String NATIVE_HOST_SOURCE_COMMIT =
            "68b3830f20d2066f28359a20c050266b0941bdf4";
    public static final String NATIVE_HOST_PACKAGE_VERSION = "0.0.1-rc.1";
    public static final String NATIVE_HOST_ASSET =
            "dsh-native-host-0.0.1-rc.1.tgz";
    public static final String NATIVE_HOST_SHA256 =
            "ab21fd34d5296319420e3a3d97564d28024aeeba0e2bc207779e9d4c93fbdcf0";
    public static final String NATIVE_HOST_HTTP_ASSET =
            "dsh-native-host-http-0.0.1-rc.1.tgz";
    public static final String NATIVE_HOST_HTTP_SHA256 =
            "497f0af2dae417d0307e0002067e1e5557407a1fc432b1c3e34938f43a76bd92";
    public static final String NATIVE_HOST_SHELL_ENV_ADAPTER_VERSION = "0.1.0-rc.7.1";
    public static final String NATIVE_HOST_SHELL_ENV_ADAPTER_ASSET =
            "dsh-mobile-native-host-shell-env-rc7-0.1.0-rc.7.1.tgz";
    public static final String NATIVE_HOST_SHELL_ENV_ADAPTER_SHA256 =
            "57b380b0f76e4dda9dfdf3d50b25f3b2588826b2bc3d3543a77d8559f33d807f";
    public static final String NATIVE_HOST_PATCH_ASSET = "native-host.cordis.patch.yml";
    public static final String NATIVE_HOST_PATCH_SHA256 =
            "759f7030b1286d1a2be827860d08ab862c09701acc2f4a72d8b903f1727ca9e7";
    public static final String BUNDLED_PROFILE_ASSET_DIR =
            "/root/.dsh/profiles/web/.dsha-artifacts";
    public static final String NATIVE_HOST_PATCH_GUEST =
            "/root/.dsh/profiles/web/native-host.cordis.patch.yml";
    public static final String AGENT_RP_COMMIT =
            "a29e7b9e2ac2709f9ec836e761de61650c707ef4";
    public static final String AGENT_RP_PACKAGE_VERSION = "0.0.0-rc.156";
    public static final String AGENT_RP_ASSET =
            "dsh-external-dsh-agent-rp-0.0.0-rc.156.tgz";
    public static final String AGENT_RP_SHA256 =
            "89e635a673a7fd42f29e0ce369ceb811f3c5dc852803ef38338a50916992bb1e";

    private RuntimeManifest() {
    }
}
