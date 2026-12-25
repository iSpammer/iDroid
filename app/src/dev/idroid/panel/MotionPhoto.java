// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * An Android motion photo: a JPEG or HEIC with an MP4 after it. iOS keeps the two of a Live Photo
 * apart, so the clip goes to a file of its own, which iDroid Assistant pairs again.
 */
final class MotionPhoto {
    private static final List<String> MP4 = Arrays.asList("ftyp", "moov", "mdat", "free", "skip", "wide",
            "uuid", "meta", "udta", "moof", "mfra", "sidx", "styp");
    private static final int FTYP = 0x66747970;

    private MotionPhoto() { }

    /** Moves the clip out of photo into clip; false, and both untouched, if there is none. */
    static boolean split(File photo, File clip) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(photo, "rw")) {
            FileChannel in = file.getChannel();
            if (in.size() < 16 || in.size() > Integer.MAX_VALUE) return false;
            // {where the photo ends, where the clip starts, where it ends}
            long[] at = find(in.map(FileChannel.MapMode.READ_ONLY, 0, in.size()));
            if (at == null) return false;
            try (FileOutputStream out = new FileOutputStream(clip)) {
                for (long p = at[1]; p < at[2]; ) {
                    long n = in.transferTo(p, at[2] - p, out.getChannel());
                    if (n <= 0) throw new IOException("short clip");
                    p += n;
                }
            }
            file.setLength(at[0]);
            return true;
        }
    }

    private static long[] find(ByteBuffer b) {
        if (b.getInt(4) == FTYP) {  // HEIC: the clip is what its mpvd box holds
            for (long p = 0; p + 8 <= b.limit(); ) {
                long size = size(b, p);
                if (size < 8 || p + size > b.limit()) return null;
                if (type(b, p).equals("mpvd")) {
                    long start = p + (b.getInt((int) p) == 1 ? 16 : 8);
                    long end = mp4End(b, start);
                    return end < 0 ? null : new long[] {p, start, end};
                }
                p += size;
            }
            return null;
        }
        if ((b.getShort(0) & 0xffff) != 0xffd8) return null;
        for (int i = 6; i + 4 <= b.limit(); i++) {
            if (b.get(i) != 'f' || b.getInt(i) != FTYP) continue;
            long end = mp4End(b, i - 4);
            if (end >= 0) return new long[] {i - 4, i - 4, end};
        }
        return null;
    }

    /** The end of the MP4 that starts at p, -1 if none does. Samsung's own trailer follows some. */
    private static long mp4End(ByteBuffer b, long p) {
        boolean moov = false, mdat = false;
        if (p + 8 > b.limit() || !type(b, p).equals("ftyp")) return -1;
        while (p + 8 <= b.limit()) {
            String type = type(b, p);
            long size = size(b, p);
            if (!MP4.contains(type) || size < 8 || p + size > b.limit()) break;
            moov |= type.equals("moov");
            mdat |= type.equals("mdat");
            p += size;
        }
        return moov && mdat ? p : -1;
    }

    private static long size(ByteBuffer b, long at) {
        int p = (int) at;
        long size = b.getInt(p) & 0xffffffffL;
        if (size == 0) return b.limit() - at;
        return size == 1 && p + 16 <= b.limit() ? b.getLong(p + 8) : size;
    }

    private static String type(ByteBuffer b, long at) {
        byte[] name = new byte[4];
        for (int i = 0; i < 4; i++) name[i] = b.get((int) at + 4 + i);
        return new String(name, StandardCharsets.ISO_8859_1);
    }
}
