package com.deepseekharness.app;

import org.junit.Test;

import java.io.File;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** Verifies archive link targets cannot escape the selected extraction root. */
public class TarGzipExtractorTest {

    @Test
    public void hardLinksResolveFromArchiveRoot() {
        File root = new File("build/tar-root").getAbsoluteFile();
        File output = new File(root, "nested/output");

        assertEquals(new File(root, "shared/file").toPath().normalize().toFile(),
                TarGzipExtractor.safeLinkTarget(root, output, "shared/file", true));
        assertNull(TarGzipExtractor.safeLinkTarget(root, output, "../../outside", true));
    }

    @Test
    public void symbolicLinksResolveFromTheirParent() {
        File root = new File("build/tar-root").getAbsoluteFile();
        File output = new File(root, "nested/output");

        assertEquals(new File(root, "shared/file").toPath().normalize().toFile(),
                TarGzipExtractor.safeLinkTarget(root, output, "../shared/file", false));
        assertNull(TarGzipExtractor.safeLinkTarget(root, output, "../../outside", false));
        assertNull(TarGzipExtractor.safeLinkTarget(root, output, "/outside", false));
        assertNull(TarGzipExtractor.safeLinkTarget(root, output, "", false));
    }
}
