package dev.pideck.app.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;

public class RepackCacheDirectoryTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void buildsSafeCacheKeyAndRejectsMalformedInput() {
        assertEquals(
                "a247afd6414918ea-b13159",
                RepackCacheDirectory.cacheKey(
                        "a247afd6414918eac8e520a9e6137dc271235461ecbe1180462221d5b8d40b03",
                        "b13159"
                )
        );
        assertNull(RepackCacheDirectory.cacheKey("short", "b13159"));
        assertNull(RepackCacheDirectory.cacheKey("a".repeat(64), ""));
    }

    @Test
    public void removesOrphanTempFilesAndBoundsRetentionProtectingActiveModel() throws Exception {
        File cache = temporary.getRoot();
        File directory = new File(cache, RepackCacheDirectory.NAME);
        assertTrue(directory.mkdirs());
        File orphanTemp = new File(directory, "repack-old-1234.bin.tmp.999");
        Files.write(orphanTemp.toPath(), new byte[]{1});

        File activeOlder = new File(directory, "repack-active1234567890-b13159-aaaa.bin");
        Files.write(activeOlder.toPath(), new byte[]{2});
        assertTrue(activeOlder.setLastModified(1_000L));

        for (int i = 0; i < RepackCacheDirectory.KEEP + 2; i++) {
            File other = new File(directory, "repack-other" + i + "-b13159-bbbb.bin");
            Files.write(other.toPath(), new byte[]{3});
            assertTrue(other.setLastModified(10_000L + i * 1_000L));
        }

        assertEquals(directory, RepackCacheDirectory.prepare(cache, "active1234567890-b13159"));
        assertFalse(orphanTemp.exists());
        assertTrue(activeOlder.isFile());
        assertEquals(RepackCacheDirectory.KEEP, directory.listFiles().length);
    }
}
