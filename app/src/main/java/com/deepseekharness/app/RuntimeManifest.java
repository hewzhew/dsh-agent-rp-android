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
    public static final String AGENT_RP_COMMIT =
            "6447d067c9dbae5b2e52cafa3b37dba3f2dab1cb";
    public static final String AGENT_RP_ASSET =
            "dsh-external-dsh-agent-rp-0.0.0-rc.151.tgz";
    public static final String AGENT_RP_SHA256 =
            "9536a5a7f565f3089fde5b48b2ef6f259a343f1d9dca58dbfe824b1f1e9791c6";

    private RuntimeManifest() {
    }
}
