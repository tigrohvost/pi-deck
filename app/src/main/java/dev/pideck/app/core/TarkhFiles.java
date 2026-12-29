package dev.pideck.app.core;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.IntConsumer;

/** Only the reviewed M-Compact pair is supported. No remote filename is used as a path. */
public final class TarkhFiles {
    public static final String ID = "qwen4-tarkh";
    public static final String MODEL = "Qwen4-35B-A3B-Tarkh-v2-M.tarkh";
    public static final String MODEL_SHA = "40df844620a50790f3983e105ff438803292861cb5e63d3a58d6c293631d3993";
    public static final String PLE_SHA = "5dccc2778d45451fe3a7ec5ee056842afcf6d999b380b71a5b4f96f6f7234b23";
    public static final long WEIGHTS = 8_544_550_912L;
    public static final long PLE = 5_440_180_992L;
    public static final long TOTAL = WEIGHTS + PLE;

    public static final int DEFAULT_CONTEXT = 16384;
    public static final int MAX_CONTEXT = 65536;
    public static final List<Integer> CONTEXTS = Collections.unmodifiableList(
            Arrays.asList(4096, 8192, 12288, DEFAULT_CONTEXT, 32768, MAX_CONTEXT));

    public static boolean supportsContext(int context) {
        return CONTEXTS.contains(context);
    }

    private TarkhFiles() {}

    static File sidecar(File main) {
        return new File(main.getParentFile(), main.getName() + ".ple");
    }

    static boolean sidecarPresent(File main) {
        File ple = sidecar(main);
        return ple.isFile() && ple.length() == PLE;
    }

    static int modelIndex(long first, long second) throws IOException {
        if (first == WEIGHTS && second == PLE) return 0;
        if (first == PLE && second == WEIGHTS) return 1;
        throw new IOException("Tarkh needs M-Compact (8544550912 bytes) and qwen4_ple.tarkh (5440180992 bytes).");
    }

    private static long length(ContentResolver resolver, Uri uri) throws IOException {
        if (uri == null || !"content".equals(uri.getScheme())) throw new IOException("Expected a document URI");
        try (ParcelFileDescriptor f = resolver.openFileDescriptor(uri, "r")) {
            return f == null ? -1L : f.getStatSize();
        }
    }

    static void importPair(ContentResolver resolver, File main, Uri first, Uri second, IntConsumer progress)
            throws IOException, NoSuchAlgorithmException {
        int index = modelIndex(length(resolver, first), length(resolver, second));
        File dir = main.getParentFile();
        if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) throw new IOException("No private model folder");
        File ple = sidecar(main);
        File weightsPart = new File(dir, main.getName() + ".partial");
        File plePart = new File(dir, ple.getName() + ".partial");
        try {
            copy(resolver, index == 0 ? first : second, weightsPart, WEIGHTS, MODEL_SHA, 0L, progress);
            copy(resolver, index == 0 ? second : first, plePart, PLE, PLE_SHA, WEIGHTS, progress);
            // Publish only verified, read-only files. The preference is committed after directory fsync.
            Files.move(plePart.toPath(), ple.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            Files.move(weightsPart.toPath(), main.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            weightsPart.delete();
            plePart.delete();
        }
    }

    private static void copy(ContentResolver resolver, Uri uri, File part, long size, String sha,
                             long offset, IntConsumer progress) throws IOException, NoSuchAlgorithmException {
        Files.deleteIfExists(part.toPath());
        try (InputStream in = resolver.openInputStream(uri); FileOutputStream out = new FileOutputStream(part)) {
            if (in == null) throw new IOException("Could not open selected document");
            verifiedCopy(in, out, size, sha, offset, progress);
            out.getFD().sync();
        }
        if (!part.setReadOnly()) throw new IOException("Could not protect model file");
    }

    static void verifiedCopy(InputStream in, java.io.OutputStream out, long size, String sha,
                             long offset, IntConsumer progress) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[2 * 1024 * 1024];
        long copied = 0;
        int last = -1;
        for (int n; (n = in.read(buf)) != -1;) {
            if (n <= 0 || n > size - copied) throw new IOException("Tarkh file size mismatch");
            out.write(buf, 0, n);
            digest.update(buf, 0, n);
            copied += n;
            int pct = (int) ((offset + copied) * 100L / TOTAL);
            if (pct != last) progress.accept(pct);
            last = pct;
        }
        if (copied != size) throw new IOException("Incomplete Tarkh file");
        byte[] hash = digest.digest();
        for (int i = 0; i < hash.length; i++) {
            if ((hash[i] & 255) != Integer.parseInt(sha.substring(2*i, 2*i+2), 16)) {
                throw new IOException("Tarkh SHA-256 mismatch");
            }
        }
    }
}
