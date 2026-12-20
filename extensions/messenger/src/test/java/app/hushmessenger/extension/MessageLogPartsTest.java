package app.hushmessenger.extension;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** A file sealed in parts opens from any place in it, and one with anything changed, moved or cut off doesn't. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 36})
public class MessageLogPartsTest {
    private static final int PART = MessageLogParts.PART_BYTES;
    /** The mark and the salt a file opens with, and what sealing adds to a part. */
    private static final int HEAD = 24, TAG = 16;

    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final byte[] key = new byte[MessageLogParts.KEY_BYTES];

    private static byte[] bytes(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }

    private File sealed(byte[] plain, byte[] with, int step) throws Exception {
        File file = folder.newFile();
        try (MessageLogParts.Writer writer = new MessageLogParts.Writer(file, with)) {
            for (int at = 0; at < plain.length; at += step) writer.write(plain, at, Math.min(step, plain.length - at));
            writer.finish();
        }
        return file;
    }

    private static MessageLogParts.Reader open(File file, byte[]... keys) throws Exception {
        return new MessageLogParts.Reader(file, List.of(keys));
    }

    @Test public void whatGoesInComesOutWholeAndFromAnyPlace() throws Exception {
        Random random = new Random(7);
        for (int size : new int[] {1, 16, PART - 1, PART, PART + 1, 2 * PART, 3 * PART + 5}) {
            byte[] plain = bytes(size);
            for (int step : new int[] {size, 64 * 1024, 1_000_003}) {
                File file = sealed(plain, key, step);
                long parts = (size + PART - 1) / PART;
                assertEquals(HEAD + size + parts * TAG, file.length());
                assertTrue(MessageLogParts.is(file));
                try (MessageLogParts.Reader reader = open(file, key)) {
                    assertEquals(size, reader.length);
                    assertArrayEquals(plain, reader.readAll(size));
                    for (int i = 0; i < 40; i++) {
                        int from = random.nextInt(size);
                        byte[] some = new byte[1 + random.nextInt(2 * PART)];
                        int read = reader.readAt(from, some, 0, some.length);
                        assertEquals(Math.min(some.length, size - from), read);
                        assertArrayEquals(Arrays.copyOfRange(plain, from, from + read), Arrays.copyOf(some, read));
                    }
                    // Into the middle of a buffer, nothing beside it touched.
                    byte[] middle = new byte[12];
                    assertEquals(1, reader.readAt(size - 1, middle, 5, 4));
                    assertEquals(plain[size - 1], middle[5]);
                    middle[5] = 0;
                    assertArrayEquals(new byte[12], middle);
                    assertEquals(0, reader.readAt(0, middle, 0, 0));
                    assertEquals(-1, reader.readAt(size, middle, 0, 1));
                    assertEquals(-1, reader.readAt(-1, middle, 0, 1));
                }
            }
        }
    }

    @Test public void nothingOfTheFileIsLeftReadableOnDisk() throws Exception {
        byte[] plain = new byte[PART + 100];
        Arrays.fill(plain, (byte) 'a');
        byte[] onDisk = Files.readAllBytes(sealed(plain, key, plain.length).toPath());
        assertFalse(new String(onDisk, java.nio.charset.StandardCharsets.ISO_8859_1).contains("aaaaaaaa"));
        // The same file sealed again shares nothing with it past the mark.
        byte[] again = Files.readAllBytes(sealed(plain, key, plain.length).toPath());
        assertFalse(Arrays.equals(Arrays.copyOfRange(onDisk, 8, 64), Arrays.copyOfRange(again, 8, 64)));
        assertFalse(Arrays.equals(Arrays.copyOfRange(onDisk, HEAD, HEAD + 64), Arrays.copyOfRange(again, HEAD, HEAD + 64)));
    }

    @Test public void itOpensWithWhicheverKeyItWasSealedWith() throws Exception {
        byte[] other = bytes(MessageLogParts.KEY_BYTES), third = bytes(MessageLogParts.KEY_BYTES + 1);
        byte[] plain = bytes(PART + 9);
        File file = sealed(plain, other, plain.length);
        try (MessageLogParts.Reader reader = open(file, key, other)) {
            assertArrayEquals(plain, reader.readAll(plain.length));
        }
        for (byte[][] keys : new byte[][][] {{}, {key}, {key, third}}) {
            assertThrows(MessageLog.Damaged.class, () -> open(file, keys).close());
        }
        // A file that didn't open is let go of, so it can be deleted.
        assertTrue(file.delete());
    }

    /** What's left of [file] with its bytes put together again as [pieces], each from one place to another. */
    private File pieces(File file, int[]... pieces) throws IOException {
        byte[] all = Files.readAllBytes(file.toPath());
        File cut = folder.newFile();
        try (RandomAccessFile out = new RandomAccessFile(cut, "rw")) {
            for (int[] piece : pieces) out.write(all, piece[0], piece[1] - piece[0]);
        }
        return cut;
    }

    private void assertChanged(String how, File file) {
        assertThrows(how, Exception.class, () -> {
            try (MessageLogParts.Reader reader = open(file, key)) {
                byte[] buffer = new byte[PART];
                for (long at = 0; at < reader.length; at += PART) reader.readAt(at, buffer, 0, PART);
            }
        });
    }

    @Test public void aFileWithAPartChangedMovedOrCutOffDoesntOpen() throws Exception {
        byte[] plain = bytes(3 * PART + 50);
        File file = sealed(plain, key, plain.length);
        int part = PART + TAG, one = HEAD + part, two = one + part, three = two + part, end = (int) file.length();
        try (MessageLogParts.Reader reader = open(pieces(file, new int[] {0, end}), key)) {
            assertArrayEquals(plain, reader.readAll(plain.length));
        }
        assertChanged("cut at the end of a part", pieces(file, new int[] {0, three}));
        assertChanged("cut inside a part", pieces(file, new int[] {0, three - 100}));
        assertChanged("the last part short of its tag", pieces(file, new int[] {0, three + 10}));
        assertChanged("nothing but the opening", pieces(file, new int[] {0, HEAD}));
        assertChanged("two parts swapped", pieces(file, new int[] {0, one}, new int[] {two, three}, new int[] {one, two}, new int[] {three, end}));
        assertChanged("a part left out", pieces(file, new int[] {0, one}, new int[] {two, end}));
        assertChanged("a part twice", pieces(file, new int[] {0, two}, new int[] {one, end}));
        for (int at : new int[] {0, 8, HEAD, HEAD + 5, one - 1, two + 77, end - 1}) {
            File changed = pieces(file, new int[] {0, end});
            try (RandomAccessFile out = new RandomAccessFile(changed, "rw")) {
                out.seek(at);
                int was = out.read();
                out.seek(at);
                out.write(was ^ 1);
            }
            assertChanged("a bit changed at " + at, changed);
        }
    }

    /** A process that ends while a file is being written leaves one that never opens, rather than half of it. */
    @Test public void aFileThatWasntFinishedDoesntOpen() throws Exception {
        File file = folder.newFile();
        try (MessageLogParts.Writer writer = new MessageLogParts.Writer(file, key)) {
            writer.write(bytes(2 * PART + 1), 0, 2 * PART + 1);
        }
        assertEquals(HEAD + 2L * (PART + TAG), file.length());
        assertChanged("no last part", file);
    }

    @Test public void onlyAFileSealedInPartsIsTakenForOne() throws Exception {
        File file = folder.newFile();
        assertFalse(MessageLogParts.is(file));
        Files.write(file.toPath(), bytes(500));
        assertFalse(MessageLogParts.is(file));
        assertThrows(MessageLog.Damaged.class, () -> open(file, key).close());
    }

    @Test public void aFileTooBigToReadWholeSaysSo() throws Exception {
        File file = sealed(bytes(1_000), key, 1_000);
        try (MessageLogParts.Reader reader = open(file, key)) {
            assertEquals(1_000, reader.readAll(1_000).length);
            assertThrows(MessageLog.Damaged.class, () -> reader.readAll(999));
        }
    }

    /** What the player is handed: the same reads, and a source already in memory answers them the same way. */
    @Test public void thePlayerReadsEitherKindTheSameWay() throws Exception {
        byte[] plain = bytes(PART + 10);
        try (MessageLogParts.Source sealed = new MessageLogParts.Source(open(sealed(plain, key, plain.length), key));
             MessageLogParts.Whole whole = new MessageLogParts.Whole(plain)) {
            for (android.media.MediaDataSource source : new android.media.MediaDataSource[] {sealed, whole}) {
                assertEquals(plain.length, source.getSize());
                byte[] end = new byte[64];
                assertEquals(30, source.readAt(plain.length - 30, end, 2, 60));
                assertArrayEquals(Arrays.copyOfRange(plain, plain.length - 30, plain.length), Arrays.copyOfRange(end, 2, 32));
                assertEquals(-1, source.readAt(plain.length, end, 0, 1));
                assertEquals(0, source.readAt(0, end, 0, 0));
            }
            // The player closes it as it's released, and the log does too.
            sealed.close();
            sealed.close();
            assertThrows(IOException.class, () -> sealed.readAt(0, new byte[PART * 2], 0, PART * 2));
        }
    }
}
