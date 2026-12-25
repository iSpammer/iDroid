// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;

public final class MotionPhotoTest {
    public static void main(String[] args) throws IOException {
        byte[] jpeg = join(new byte[] {(byte) 0xff, (byte) 0xd8}, "Exif ftyp not a box".getBytes(), new byte[] {(byte) 0xff, (byte) 0xd9});
        byte[] mp4 = join(box("ftyp", 16), box("moov", 40), box("mdat", 100));
        byte[] heic = join(box("ftyp", 16), box("meta", 30), box("mdat", 50));

        check(join(jpeg, mp4), jpeg, mp4);
        check(join(jpeg, mp4, "SEFH trailer SEFT".getBytes()), jpeg, mp4);
        check(join(heic, wrap("mpvd", mp4)), heic, mp4);
        check(jpeg, jpeg, null);
        check(heic, heic, null);
        check(mp4, mp4, null);
        byte[] cut = Arrays.copyOf(join(jpeg, mp4), jpeg.length + mp4.length - 5);  // mdat not whole
        check(cut, cut, null);
        check(new byte[3], new byte[3], null);
        byte[] huge = join(box("ftyp", 16), new byte[] {0, 0, 0, 1, 'm', 'd', 'a', 't', -1, -1, -1, -1, -1, -1, -1, -1});
        check(huge, huge, null);
        System.out.println("MotionPhotoTest: ok");
    }

    private static void check(byte[] in, byte[] photo, byte[] clip) throws IOException {
        File p = File.createTempFile("motion", ".jpg"), c = new File(p + ".live");
        try {
            Files.write(p.toPath(), in);
            if (MotionPhoto.split(p, c) != (clip != null)) throw new AssertionError("found: " + (clip == null));
            if (!Arrays.equals(photo, Files.readAllBytes(p.toPath()))) throw new AssertionError("photo");
            if (clip == null ? c.exists() : !Arrays.equals(clip, Files.readAllBytes(c.toPath()))) throw new AssertionError("clip");
        } finally {
            p.delete();
            c.delete();
        }
    }

    private static byte[] box(String type, int payload) { return wrap(type, new byte[payload]); }

    private static byte[] wrap(String type, byte[] payload) {
        return ByteBuffer.allocate(8 + payload.length).putInt(8 + payload.length).put(type.getBytes()).put(payload).array();
    }

    private static byte[] join(byte[]... parts) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part);
        return out.toByteArray();
    }
}
