package com.deepseekharness.app;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SharedAssetPolicyTest {

    @Test
    public void admitsOnlySupportedRoleplayAssetShapes() {
        assertTrue(SharedAssetPolicy.supports("card.PNG", "application/octet-stream"));
        assertTrue(SharedAssetPolicy.supports("world.json", "application/json"));
        assertTrue(SharedAssetPolicy.supports("history.jsonl", "application/x-ndjson"));
        assertTrue(SharedAssetPolicy.supports("bundle.charx", "application/zip"));
        assertFalse(SharedAssetPolicy.supports("archive.zip", "application/zip"));
        assertFalse(SharedAssetPolicy.supports("notes.txt", "text/plain"));
    }

    @Test
    public void preservesTheChosenBrowserImportType() {
        assertTrue(SharedAssetPolicy.matchesFileInput(
                "card.png", "image/png", new String[]{".png,.json,.charx"}));
        assertTrue(SharedAssetPolicy.matchesFileInput(
                "preset.json", "application/json", new String[]{"application/json"}));
        assertFalse(SharedAssetPolicy.matchesFileInput(
                "world.json", "application/json", new String[]{"image/png,.charx"}));
        assertFalse(SharedAssetPolicy.matchesFileInput(
                "card.png", "image/png", new String[]{"application/json"}));
    }
}
