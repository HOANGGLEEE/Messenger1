package app.hushmessenger.extension;

import android.media.MediaDataSource;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * A file the message log keeps, sealed a part at a time, so a long video is written and played without ever being in
 * memory whole. It opens with eight bytes that mark it and a salt of its own. The parts follow, each sealed with AES-GCM
 * under a key made from one of the log's media keys ({@link MessageLogMedia}) and that salt. A part is sealed with its
 * place in the file and whether it's the last, so a file with a part changed, moved or cut off doesn't open.
 */
final class MessageLogParts {
    private MessageLogParts() {}

    /** How much is sealed at once, and how much of a file is in memory while it's written or read. */
    static final int PART_BYTES = 256 * 1024;
    /** The size of a media key. */
    static final int KEY_BYTES = 32;
    private static final int SALT_BYTES = 16;
    private static final int TAG_BYTES = 16;
    private static final int NONCE_BYTES = 12;
    private static final byte[] MARK = "HushPart".getBytes(StandardCharsets.US_ASCII);
    private static final int HEAD_BYTES = MARK.length + SALT_BYTES;
    private static final int SEALED_PART_BYTES = PART_BYTES + TAG_BYTES;

    /** Whether [file] is one of these. A file sealed whole, as all were before these, opens with a random nonce instead. */
    static boolean is(File file) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            if (in.length() < HEAD_BYTES) return false;
            byte[] mark = new byte[MARK.length];
            in.readFully(mark);
            return Arrays.equals(mark, MARK);
        }
    }

    /** The key one file's parts are sealed with. Each file has its own, so a part's nonce only has to say its place. */
    private static SecretKeySpec keyFor(byte[] mediaKey, byte[] salt) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(mediaKey, "HmacSHA256"));
        return new SecretKeySpec(mac.doFinal(salt), "AES");
    }

    private static GCMParameterSpec nonce(long index, boolean last) {
        byte[] nonce = new byte[NONCE_BYTES];
        nonce[0] = (byte) (last ? 1 : 0);
        ByteBuffer.wrap(nonce).putLong(NONCE_BYTES - 8, index);
        return new GCMParameterSpec(TAG_BYTES * 8, nonce);
    }

    /** Seals what it's given into a new file. A file closed before {@link #finish} has no last part, so it never opens. */
    static final class Writer implements Closeable {
        private final FileOutputStream out;
        private final SecretKeySpec key;
        private final Cipher cipher;
        private final byte[] part = new byte[PART_BYTES];
        private final byte[] sealed = new byte[SEALED_PART_BYTES];
        private int filled;
        private long index;

        Writer(File file, byte[] mediaKey) throws IOException, GeneralSecurityException {
            byte[] salt = new byte[SALT_BYTES];
            new SecureRandom().nextBytes(salt);
            key = keyFor(mediaKey, salt);
            cipher = Cipher.getInstance("AES/GCM/NoPadding");
            out = new FileOutputStream(file);
            boolean started = false;
            try {
                out.write(MARK);
                out.write(salt);
                started = true;
            } finally {
                if (!started) out.close();
            }
        }

        void write(byte[] from, int at, int count) throws IOException, GeneralSecurityException {
            while (count > 0) {
                // A full part waits until more comes, so the one sealed by finish is always the last.
                if (filled == part.length) seal(false);
                int some = Math.min(count, part.length - filled);
                System.arraycopy(from, at, part, filled, some);
                filled += some;
                at += some;
                count -= some;
            }
        }

        /** Seals the last part and has the phone write the file out before it counts. */
        void finish() throws IOException, GeneralSecurityException {
            seal(true);
            out.getFD().sync();
            out.close();
        }

        private void seal(boolean last) throws IOException, GeneralSecurityException {
            cipher.init(Cipher.ENCRYPT_MODE, key, nonce(index++, last));
            out.write(sealed, 0, cipher.doFinal(part, 0, filled, sealed, 0));
            filled = 0;
        }

        @Override public void close() throws IOException {
            out.close();
        }
    }

    /** Opens a file a part at a time, from any place in it. */
    static final class Reader implements Closeable {
        private final RandomAccessFile file;
        private final long size;
        private final long parts;
        /** How many bytes the file holds once opened. */
        final long length;
        private final Cipher cipher;
        private SecretKeySpec key;
        private final byte[] sealed;
        /** The part opened last, and how much of it there is. Room for a tag as well, which some providers ask for. */
        private final byte[] part;
        private int held;
        private long holding = -1;

        /** Opens [from] with whichever of [mediaKeys] it was sealed with. Throws {@link MessageLog.Damaged} when none is. */
        Reader(File from, List<byte[]> mediaKeys) throws Exception {
            file = new RandomAccessFile(from, "r");
            boolean opened = false;
            try {
                size = file.length();
                long body = size - HEAD_BYTES;
                parts = (body + SEALED_PART_BYTES - 1) / SEALED_PART_BYTES;
                if (body < TAG_BYTES || body - (parts - 1) * SEALED_PART_BYTES < TAG_BYTES) {
                    throw new MessageLog.Damaged("too short: " + size, null);
                }
                length = body - parts * TAG_BYTES;
                // A photo is one short part, and a page of them is opened at a time.
                sealed = new byte[(int) Math.min(body, SEALED_PART_BYTES)];
                part = new byte[sealed.length];
                byte[] head = new byte[HEAD_BYTES];
                file.readFully(head);
                if (!Arrays.equals(Arrays.copyOf(head, MARK.length), MARK)) throw new MessageLog.Damaged("not in parts", null);
                byte[] salt = Arrays.copyOfRange(head, MARK.length, HEAD_BYTES);
                cipher = Cipher.getInstance("AES/GCM/NoPadding");
                AEADBadTagException wrong = null;
                for (byte[] mediaKey : mediaKeys) {
                    key = keyFor(mediaKey, salt);
                    try {
                        hold(0);
                        opened = true;
                        break;
                    } catch (AEADBadTagException wrongKey) {
                        wrong = wrongKey;
                    }
                }
                if (!opened) throw new MessageLog.Damaged("doesn't open", wrong);
            } finally {
                if (!opened) file.close();
            }
        }

        private void hold(long index) throws IOException, GeneralSecurityException {
            if (holding == index) return;
            holding = -1;
            long start = HEAD_BYTES + index * SEALED_PART_BYTES;
            boolean last = index == parts - 1;
            int count = last ? (int) (size - start) : SEALED_PART_BYTES;
            file.seek(start);
            file.readFully(sealed, 0, count);
            cipher.init(Cipher.DECRYPT_MODE, key, nonce(index, last));
            held = cipher.doFinal(sealed, 0, count, part, 0);
            holding = index;
        }

        /** Fills [buffer] from [position], [count] bytes or as many as there are, or says -1 past the end. */
        synchronized int readAt(long position, byte[] buffer, int at, int count) throws IOException {
            if (count == 0) return 0;
            if (position < 0 || position >= length) return -1;
            int read = 0;
            try {
                while (read < count && position < length) {
                    hold(position / PART_BYTES);
                    int from = (int) (position % PART_BYTES);
                    int some = Math.min(count - read, held - from);
                    System.arraycopy(part, from, buffer, at + read, some);
                    read += some;
                    position += some;
                }
            } catch (GeneralSecurityException changed) {
                throw new IOException("a part of the file doesn't open", changed);
            }
            return read;
        }

        /** Everything in the file, for one that's small. Throws {@link MessageLog.Damaged} past [max] bytes. */
        byte[] readAll(long max) throws IOException, MessageLog.Damaged {
            if (length > max) throw new MessageLog.Damaged("too large: " + length, null);
            byte[] all = new byte[(int) length];
            readAt(0, all, 0, all.length);
            return all;
        }

        @Override public void close() throws IOException {
            file.close();
        }
    }

    /** A file as the player reads it. Closed by the player once it's done, or by whoever never got to hand it over. */
    static final class Source extends MediaDataSource {
        private final Reader reader;

        Source(Reader reader) {
            this.reader = reader;
        }

        @Override public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            return reader.readAt(position, buffer, offset, size);
        }

        @Override public long getSize() {
            return reader.length;
        }

        @Override public void close() throws IOException {
            reader.close();
        }
    }

    /** A clip already in memory, the same way. */
    static final class Whole extends MediaDataSource {
        private final byte[] clip;

        Whole(byte[] clip) {
            this.clip = clip;
        }

        @Override public int readAt(long position, byte[] buffer, int offset, int size) {
            if (size == 0) return 0;
            if (position < 0 || position >= clip.length) return -1;
            int read = (int) Math.min(size, clip.length - position);
            System.arraycopy(clip, (int) position, buffer, offset, read);
            return read;
        }

        @Override public long getSize() {
            return clip.length;
        }

        @Override public void close() {}
    }
}
