package dev.pideck.app.core;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;

/**
 * Manages the persistent file-backed CPU weight repack cache ({@code PIDECK_REPACK_CACHE_DIR}).
 *
 * <p>On first load of a model, llama.cpp repacks Q4_0/Q4_K weights into Arm i8mm/dotprod layout
 * directly into a file-backed mmap in this directory. Subsequent cold starts mmap the cached
 * repacked weights read-only without re-reading or re-repacking the GGUF.
 */
public final class RepackCacheDirectory {
    public static final String NAME = "llama-repack";
    /** Phone storage is generous; retain multiple switched models without thrashing. */
    public static final int KEEP = 6;

    private RepackCacheDirectory() {
    }

    /** Stable, filesystem-safe key binding the cache file to exact model bytes and runtime build. */
    public static String cacheKey(String modelSha256, String runtimeBuild) {
        if (modelSha256 == null || modelSha256.length() < 16
                || runtimeBuild == null || runtimeBuild.isBlank()) {
            return null;
        }
        String shaPrefix = modelSha256.substring(0, 16).replaceAll("[^a-fA-F0-9]", "");
        String safeBuild = runtimeBuild.replaceAll("[^A-Za-z0-9._-]", "_");
        if (shaPrefix.length() < 16 || safeBuild.isBlank()) return null;
        return shaPrefix + "-" + safeBuild;
    }

    /** Ensures the repack cache directory exists, cleans orphan temp files, and bounds retention. */
    public static File prepare(File cacheDir, String cacheKey) {
        if (cacheDir == null || cacheKey == null || cacheKey.isBlank()) return null;
        File directory = new File(cacheDir, NAME);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            return null;
        }
        // Clean incomplete temporary files left behind by an interrupted model load.
        File[] temps = directory.listFiles((dir, name) -> name.contains(".tmp."));
        if (temps != null) {
            for (File temp : temps) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
        File[] cached = directory.listFiles((dir, name) -> name.startsWith("repack-")
                && name.endsWith(".bin"));
        if (cached != null && cached.length > KEEP) {
            Arrays.sort(cached, Comparator.comparingLong(File::lastModified).reversed()
                    .thenComparing(File::getName));
            String activePrefix = "repack-" + cacheKey + "-";
            for (int index = 0; index < cached.length; index++) {
                if (cached[index].getName().startsWith(activePrefix)) {
                    if (index >= KEEP) {
                        Collections.swap(Arrays.asList(cached), index, KEEP - 1);
                    }
                    break;
                }
            }
            for (int index = KEEP; index < cached.length; index++) {
                //noinspection ResultOfMethodCallIgnored
                cached[index].delete();
            }
        }
        return directory;
    }
}
