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
    public static final String DSH_RUNTIME_GUEST = "/root/.dsha/runtime/dsh";
    public static final String AGENT_HOST_RUNNER_VERSION = "0.1.1-rc.2.1";
    public static final String AGENT_HOST_SOURCE_COMMIT =
            "ed6f11dc2c1d7dd8c1dd7488a9615df93c5594c6";
    public static final String AGENT_HOST_PACKAGE_ASSET =
            "agent-rp-host-runner-package.json";
    public static final String AGENT_HOST_PACKAGE_SHA256 =
            "0fd3a7b3e127254c41733e4619164137b5d1c11029dcd29167fa1aa437de6a1e";
    public static final String AGENT_HOST_LOCK_ASSET =
            "agent-rp-host-runner-pnpm-lock.yaml";
    public static final String AGENT_HOST_LOCK_SHA256 =
            "fe58cb9a9c3bc065015f672bba763f10212d7e076a068811fccfd9a6da276428";
    public static final String AGENT_HOST_WORKSPACE_ASSET =
            "agent-rp-host-runner-pnpm-workspace.yaml";
    public static final String AGENT_HOST_WORKSPACE_SHA256 =
            "8834158de154350cc1f98d6ea42767877df5090eaa8ac7046c1c0cfc795e4b2e";
    public static final String AGENT_HOST_SESSION_PATCH_ASSET =
            "agent-rp-host-runner-dsh-session.patch";
    public static final String AGENT_HOST_SESSION_PATCH_SHA256 =
            "c66e309e5ebdf5831b340b390e8deb85bbc95c9c49745fdc10ce2c3aad35532b";
    public static final String AGENT_HOST_PACKAGE_GUEST =
            DSH_RUNTIME_GUEST + "/package.json";
    public static final String AGENT_HOST_LOCK_GUEST =
            DSH_RUNTIME_GUEST + "/pnpm-lock.yaml";
    public static final String AGENT_HOST_WORKSPACE_GUEST =
            DSH_RUNTIME_GUEST + "/pnpm-workspace.yaml";
    public static final String AGENT_HOST_SESSION_PATCH_GUEST = DSH_RUNTIME_GUEST
            + "/patches/@deepseek-ai__dsh-session@0.1.1-rc.2.patch";
    public static final String AGENT_HOST_CAPABILITY_MARKER_GUEST =
            DSH_RUNTIME_GUEST + "/.agent-rp-host-capability";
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
            "64ee3224f7118f9365bbeaf1f9c302347c33d858";
    public static final String AGENT_RP_PACKAGE_VERSION = "0.0.0-rc.243";
    public static final String AGENT_RP_ASSET =
            "dsh-external-dsh-agent-rp-0.0.0-rc.243.tgz";
    public static final String AGENT_RP_SHA256 =
            "91b0045fc99baac501e9b0fabd583deb0dd137468ed9fffbe44ae524c95b3ea4";

    private RuntimeManifest() {
    }
}
