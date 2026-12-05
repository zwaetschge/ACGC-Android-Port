package com.acpc.port;

import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Import and export Dolphin-compatible GameCube GCI saves (card A).
 * Animal Crossing town saves are 467,008 bytes (64-byte GCI header + 0x72000 data)
 * with a GAF* game ID in the header.
 */
final class SaveManager {

    static final String SAVE_NAME = Multiplayer.SAVE_NAME;
    private static final int GCI_HEADER_SIZE = 0x40;
    private static final int GCI_DATA_SIZE = 0x72000;
    private static final int GCI_MIN_SIZE = GCI_HEADER_SIZE + GCI_DATA_SIZE; // 467,008 bytes
    private static final int MAX_READ_SIZE = 2 * 1024 * 1024;

    private SaveManager() {
    }

    static File saveFile(Context ctx) {
        return Multiplayer.cardA(ctx);
    }

    static boolean hasSave(Context ctx) {
        File f = saveFile(ctx);
        return f.isFile() && f.length() >= GCI_MIN_SIZE;
    }

    static String formattedDate(Context ctx) {
        File f = saveFile(ctx);
        if (!f.isFile()) return null;
        return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                .format(new Date(f.lastModified()));
    }

    /**
     * Validates and imports a .gci save into card_a/DobutsunomoriP_MURA.gci.
     * Any existing card_a files are backed up to save-backups/<stamp>-import/ first.
     */
    static void importSave(Context ctx, Uri uri) throws IOException {
        byte[] data = readBounded(ctx, uri);
        if (data.length < GCI_MIN_SIZE || data[0] != 'G' || data[1] != 'A' || data[2] != 'F') {
            throw new IllegalArgumentException(ctx.getString(R.string.save_invalid));
        }

        File dst = saveFile(ctx);
        File cardDir = dst.getParentFile();
        if (!cardDir.isDirectory() && !cardDir.mkdirs()) {
            throw new IOException("cannot create " + cardDir);
        }

        backupDir(ctx, cardDir, "import");

        // Remove old save and backup rotations so the imported save is guaranteed to load
        File[] existing = cardDir.listFiles();
        if (existing != null) {
            for (File f : existing) {
                if (f.isFile()) f.delete();
            }
        }

        File tmp = new File(cardDir, SAVE_NAME + ".tmp");
        Files.write(tmp.toPath(), data);
        Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** Copies the current card A save to the user-selected SAF destination. */
    static void exportSave(Context ctx, Uri uri) throws IOException {
        File src = saveFile(ctx);
        if (!src.isFile()) throw new IOException(ctx.getString(R.string.save_none));
        byte[] data = Files.readAllBytes(src.toPath());
        try (OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new IOException("cannot open destination");
            out.write(data);
        }
    }

    private static byte[] readBounded(Context ctx, Uri uri) throws IOException {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("cannot open file");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_READ_SIZE) {
                    throw new IllegalArgumentException(ctx.getString(R.string.save_invalid));
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static void backupDir(Context ctx, File dir, String label) throws IOException {
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return;
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File dst = new File(Storage.dataDir(ctx), "save-backups/" + stamp + "-" + label);
        if (!dst.mkdirs() && !dst.isDirectory()) throw new IOException("cannot create " + dst);
        for (File f : files) {
            if (f.isFile()) {
                Files.copy(f.toPath(), new File(dst, f.getName()).toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
