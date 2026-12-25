// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Makes an MP4 that iOS Photos takes of a video it does not (WebM, MKV, VP9, AV1, Opus). A track
 * whose codec iOS knows is copied as it is; the others become H.264 and AAC.
 */
final class IosVideo {
    private static final List<String> VIDEO = Arrays.asList("video/avc", "video/hevc", "video/mp4v-es", "video/dolby-vision");
    private static final List<String> AUDIO = Arrays.asList("audio/mp4a-latm", "audio/mpeg", "audio/ac3", "audio/eac3", "audio/raw", "audio/alac");
    /** Of those, what MediaMuxer writes to an MP4. */
    private static final List<String> COPIED = Arrays.asList("video/avc", "video/hevc", "video/mp4v-es", "audio/mp4a-latm");
    private static final long STALLED_MS = 20_000;

    private IosVideo() { }

    /** Whether iOS cannot take it as it is, and Android can read it. */
    static boolean foreign(File file) {
        boolean mp4;
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            in.readInt();
            int type = in.readInt();
            mp4 = type == 0x66747970 /* ftyp */ || type == 0x6d6f6f76 /* moov */ || type == 0x77696465 /* wide */
                    || type == 0x6d646174 /* mdat */ || type == 0x66726565 /* free */ || type == 0x736b6970 /* skip */;
        } catch (IOException e) {
            return false;
        }
        MediaExtractor source = new MediaExtractor();
        try {
            source.setDataSource(file.getPath());
            boolean video = false, known = true;
            for (int i = 0; i < source.getTrackCount(); i++) {
                String mime = mime(source.getTrackFormat(i));
                video |= mime.startsWith("video/");
                known &= mime.startsWith("video/") ? VIDEO.contains(mime) : !mime.startsWith("audio/") || AUDIO.contains(mime);
            }
            return video && !(mp4 && known);
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            source.release();
        }
    }

    static void convert(File in, File out) throws IOException {
        List<Track> tracks = new ArrayList<>();
        MediaMuxer muxer = null;
        try {
            int rotation = 0;
            MediaExtractor probe = new MediaExtractor();
            try {
                probe.setDataSource(in.getPath());
                boolean video = false, audio = false;
                for (int i = 0; i < probe.getTrackCount(); i++) {
                    MediaFormat format = probe.getTrackFormat(i);
                    String mime = mime(format);
                    boolean picture = mime.startsWith("video/");
                    if (picture ? video : audio || !mime.startsWith("audio/")) continue;  // the first of each
                    if (picture) {
                        video = true;
                        rotation = integer(format, MediaFormat.KEY_ROTATION, 0);
                    } else audio = true;
                    tracks.add(COPIED.contains(mime) ? new Copy(in, i) : picture ? new Video(in, i) : new Audio(in, i));
                }
            } finally {
                probe.release();
            }
            muxer = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            muxer.setOrientationHint(rotation);
            boolean started = false;
            long progress = SystemClock.elapsedRealtime();
            while (true) {
                // The track that is behind goes next, so that neither piles up; first, any the muxer
                // cannot be started without.
                Track next = null;
                for (Track t : tracks)
                    if (!t.done && (next == null || (t.format == null) != (next.format == null) ? next == null || t.format == null
                            : t.at < next.at)) next = t;
                if (next == null) break;
                if (next.step()) progress = SystemClock.elapsedRealtime();
                else if (SystemClock.elapsedRealtime() - progress > STALLED_MS) throw new IOException("codec stalled");
                if (!started) {
                    boolean ready = true;
                    for (Track t : tracks) ready &= t.format != null;
                    if (!ready) {
                        if (next.done) throw new IOException("a track without a sample");
                        continue;
                    }
                    for (Track t : tracks) t.index = muxer.addTrack(t.format);
                    muxer.start();
                    started = true;
                }
                for (Track t : tracks)
                    for (Sample s; (s = t.ready.poll()) != null; ) muxer.writeSampleData(t.index, s.data, s.info);
            }
            if (!started) throw new IOException("nothing to convert");
            muxer.stop();
        } catch (RuntimeException e) {  // MediaCodec's and MediaMuxer's ways to say no
            throw new IOException(e);
        } finally {
            for (Track t : tracks) t.close();
            if (muxer != null) try { muxer.release(); } catch (RuntimeException ignored) { }
        }
    }

    private static String mime(MediaFormat format) {
        String mime = format.getString(MediaFormat.KEY_MIME);
        return mime == null ? "" : mime;
    }

    private static int integer(MediaFormat format, String key, int otherwise) {
        return format.containsKey(key) ? format.getInteger(key) : otherwise;
    }

    private static final class Sample {
        final ByteBuffer data;
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

        Sample(ByteBuffer from, int offset, int size, long time, int flags) {
            ByteBuffer d = from.duplicate();
            d.limit(offset + size).position(offset);
            data = ByteBuffer.allocateDirect(size);
            data.put(d).flip();
            info.set(0, size, time, flags);
        }
    }

    private abstract static class Track {
        final MediaExtractor source = new MediaExtractor();
        final MediaFormat input;
        final ArrayDeque<Sample> ready = new ArrayDeque<>();
        MediaFormat format;  // as it is written, once known
        long at;             // the time of what was written last
        int index;
        boolean done;

        Track(File file, int track) throws IOException {
            source.setDataSource(file.getPath());
            source.selectTrack(track);
            input = source.getTrackFormat(track);
        }

        /** Takes it a little further; whether anything moved. */
        abstract boolean step();

        void add(ByteBuffer data, int offset, int size, long time, int flags) {
            ready.add(new Sample(data, offset, size, time, flags));
            at = Math.max(at, time);
        }

        void close() { source.release(); }
    }

    private static final class Copy extends Track {
        private final ByteBuffer buffer;

        Copy(File file, int track) throws IOException {
            super(file, track);
            format = input;
            boolean video = mime(input).startsWith("video/");
            buffer = ByteBuffer.allocateDirect(Math.max(integer(input, MediaFormat.KEY_MAX_INPUT_SIZE, 0), video ? 8 << 20 : 1 << 20));
        }

        @Override
        boolean step() {
            int n = source.readSampleData(buffer, 0);
            if (n < 0) done = true;
            else {
                add(buffer, 0, n, source.getSampleTime(),
                        (source.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                source.advance();
            }
            return true;
        }
    }

    /** Decoded and encoded again. */
    private abstract static class Codec extends Track {
        final MediaCodec decoder;
        final MediaCodec.BufferInfo decoded = new MediaCodec.BufferInfo();
        private final MediaCodec.BufferInfo encoded = new MediaCodec.BufferInfo();
        MediaCodec encoder;
        int held = -1;  // the decoder's buffer that is being taken
        private boolean fed, drained;

        Codec(File file, int track) throws IOException {
            super(file, track);
            decoder = MediaCodec.createDecoderByType(mime(input));
        }

        /** The encoder for what the decoder gives. */
        abstract MediaCodec encoder(MediaFormat decoded) throws IOException;

        /** Puts (a part of) the held buffer into the encoder's; whether all of it is in. */
        abstract boolean fill(int to);

        @Override
        boolean step() {
            boolean moved = false;
            if (!fed) {
                int i = decoder.dequeueInputBuffer(0);
                if (i >= 0) {
                    int n = source.readSampleData(decoder.getInputBuffer(i), 0);
                    fed = n < 0;
                    decoder.queueInputBuffer(i, 0, Math.max(n, 0), fed ? 0 : source.getSampleTime(),
                            fed ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    source.advance();
                    moved = true;
                }
            }
            if (held < 0 && !drained) {
                held = decoder.dequeueOutputBuffer(decoded, encoder == null ? 5_000 : 0);
                if (held >= 0 && encoder == null) {
                    try {
                        encoder = encoder(decoder.getOutputFormat(held));
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                    encoder.start();
                }
            }
            if (held >= 0) {
                int to = encoder.dequeueInputBuffer(0);
                if (to >= 0) {
                    moved = true;
                    boolean end = (decoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (decoded.size == 0) {
                        encoder.queueInputBuffer(to, 0, 0, decoded.presentationTimeUs, end ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        drained = end;
                        release();
                    } else if (fill(to)) {
                        // An end that came with data still has to be said, in a buffer of its own.
                        if (end) decoded.size = 0;
                        else release();
                    }
                }
            }
            if (encoder != null) {
                int i = encoder.dequeueOutputBuffer(encoded, moved ? 0 : 5_000);
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    format = encoder.getOutputFormat();
                    moved = true;
                } else if (i >= 0) {
                    if (encoded.size > 0 && (encoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0)
                        add(encoder.getOutputBuffer(i), encoded.offset, encoded.size, encoded.presentationTimeUs,
                                encoded.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME);
                    encoder.releaseOutputBuffer(i, false);
                    done = (encoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    moved = true;
                }
            }
            return moved;
        }

        private void release() {
            decoder.releaseOutputBuffer(held, false);
            held = -1;
        }

        @Override
        void close() {
            super.close();
            decoder.release();
            if (encoder != null) encoder.release();
        }
    }

    /**
     * Through the CPU: a flexible YUV image is the one form every decoder and encoder shares.
     * shortcut: 8-bit SDR up to what the phone's H.264 encoder takes; HDR and larger need the GPU.
     */
    private static final class Video extends Codec {
        Video(File file, int track) throws IOException {
            super(file, track);
            input.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            decoder.configure(input, null, null, 0);
            decoder.start();
        }

        @Override
        MediaCodec encoder(MediaFormat from) throws IOException {
            Image image = decoder.getOutputImage(held);
            if (image == null || image.getFormat() != ImageFormat.YUV_420_888) throw new IOException("not 8-bit video");
            int w = image.getCropRect().width() & ~1, h = image.getCropRect().height() & ~1;
            int rate = Math.min(Math.max(integer(input, MediaFormat.KEY_FRAME_RATE, 30), 1), 120);
            MediaFormat to = MediaFormat.createVideoFormat("video/avc", w, h);
            to.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            to.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.min(Math.max((long) w * h * rate / 8, 1_000_000), 40_000_000));
            to.setInteger(MediaFormat.KEY_FRAME_RATE, rate);
            to.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            for (String key : new String[] {MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_RANGE, MediaFormat.KEY_COLOR_TRANSFER})
                if (from.containsKey(key)) to.setInteger(key, from.getInteger(key));
            MediaCodec codec = MediaCodec.createEncoderByType("video/avc");
            try {
                codec.configure(to, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (RuntimeException e) {
                codec.release();
                throw e;
            }
            return codec;
        }

        @Override
        boolean fill(int to) {
            int size = encoder.getInputBuffer(to).capacity();
            Image from = decoder.getOutputImage(held), image = encoder.getInputImage(to);
            if (from == null || image == null) throw new IllegalStateException("no image");
            Rect crop = from.getCropRect();
            for (int p = 0; p < 3; p++) {
                int half = p == 0 ? 1 : 2;
                copy(from.getPlanes()[p], crop.left / half, crop.top / half, image.getPlanes()[p],
                        (crop.width() & ~1) / half, (crop.height() & ~1) / half);
            }
            encoder.queueInputBuffer(to, 0, size, decoded.presentationTimeUs, 0);
            return true;
        }

        private static void copy(Image.Plane from, int left, int top, Image.Plane to, int w, int h) {
            ByteBuffer in = from.getBuffer(), out = to.getBuffer();
            int inStep = from.getPixelStride(), outStep = to.getPixelStride();
            byte[] a = new byte[(w - 1) * inStep + 1], b = new byte[(w - 1) * outStep + 1];
            for (int y = 0; y < h; y++) {
                in.position((top + y) * from.getRowStride() + left * inStep);
                in.get(a);
                int at = y * to.getRowStride();
                if (outStep == 1 && inStep == 1) {
                    out.position(at);
                    out.put(a);
                    continue;
                }
                if (outStep != 1) {  // the bytes between are the other chroma plane's
                    out.position(at);
                    out.get(b);
                }
                for (int x = 0; x < w; x++) b[x * outStep] = a[x * inStep];
                out.position(at);
                out.put(b);
            }
        }
    }

    private static final class Audio extends Codec {
        private int taken, rate, channels;

        Audio(File file, int track) throws IOException {
            super(file, track);
            decoder.configure(input, null, null, 0);
            decoder.start();
        }

        @Override
        MediaCodec encoder(MediaFormat from) throws IOException {
            if (integer(from, MediaFormat.KEY_PCM_ENCODING, 2 /* 16 bit */) != 2) throw new IOException("not 16-bit sound");
            rate = from.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            channels = from.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            MediaFormat to = MediaFormat.createAudioFormat("audio/mp4a-latm", rate, channels);
            to.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            to.setInteger(MediaFormat.KEY_BIT_RATE, 80_000 * channels);
            MediaCodec codec = MediaCodec.createEncoderByType("audio/mp4a-latm");
            try {
                codec.configure(to, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (RuntimeException e) {
                codec.release();
                throw e;
            }
            return codec;
        }

        @Override
        boolean fill(int to) {
            ByteBuffer in = decoder.getOutputBuffer(held), out = encoder.getInputBuffer(to);
            int n = Math.min(decoded.size - taken, out.remaining());
            in.limit(decoded.offset + taken + n).position(decoded.offset + taken);
            out.put(in);
            encoder.queueInputBuffer(to, 0, n, decoded.presentationTimeUs + taken * 500_000L / channels / rate, 0);
            taken += n;
            if (taken < decoded.size) return false;
            taken = 0;
            return true;
        }
    }
}
