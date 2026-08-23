package com.deepseekharness.app;

/** Immutable artifact versions and digests used by the Android runtime bootstrap. */
public final class RuntimeManifest {

    public static final String ROOTFS_VERSION = "ubuntu-base-24.04.4-arm64";
    public static final String ROOTFS_SHA256 =
            "04207713ece899c3740823d33690441ad3a7f0ded1101aca744e2b0f37ac7ff2";

    public static final String NODE_VERSION = "24.19.0";
    public static final String NODE_SHA256 =
            "01443c1e1a29e531ccad5a46fefa6df490d2189c49f7955904aecdbb0fe86fdc";

    public static final String PNPM_VERSION = "11.19.0";

    public static final String DSH_VERSION = "0.1.1-rc.2";
    public static final String DSH_NPM_SPEC = "@deepseek-ai/dsh@" + DSH_VERSION;
    public static final String DSH_RUNTIME_GUEST = "/root/.dsha/runtime/dsh";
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
    public static final String NATIVE_HOST_PATCH_ASSET = "native-host.cordis.patch.yml";
    public static final String NATIVE_HOST_PATCH_SHA256 =
            "60d1555ec9fef96f92e331c8530f3f35f35d945c942eb0e538de87c6dac38236";
    public static final String BUNDLED_PROFILE_ASSET_DIR =
            "/root/.dsh/profiles/web/.dsha-artifacts";
    public static final String NATIVE_HOST_PATCH_GUEST =
            "/root/.dsh/profiles/web/native-host.cordis.patch.yml";
    public static final String AGENT_RP_COMMIT =
            "edefee4d46f3997aaff1975c26534b4d671b0af8";
    public static final String AGENT_RP_PACKAGE_VERSION = "0.0.0-rc.240";
    public static final String AGENT_RP_ASSET =
            "dsh-external-dsh-agent-rp-0.0.0-rc.240.tgz";
    public static final String AGENT_RP_SHA256 =
            "0a741e41eb6f2a8fd707f4236fea3a44165bd1b41b8bfb7ed321d9d21bd08dc3";

    private RuntimeManifest() {
    }
}
