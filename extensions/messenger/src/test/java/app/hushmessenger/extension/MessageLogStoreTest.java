package app.hushmessenger.extension;

import android.content.Context;
import android.media.MediaDataSource;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/**
 * Where the message log keeps its photos, videos and voice messages: how much room they take, what Clear does with them,
 * what Undo brings back, and what's left when the process ends in the middle of something.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 36})
public class MessageLogStoreTest {
    private static final String THREAD = "GROUP:77";
    private Context context;
    private java.util.function.LongConsumer retryLater;
    private Runnable drainSoon;
    private java.util.function.Consumer<Runnable> takenLater;
    private java.util.function.ToLongFunction<File> room;
    /** What each Clear set up to drop later. */
    private final List<Runnable> drops = new ArrayList<>();

    @Before public void reset() {
        context = RuntimeEnvironment.getApplication();
        Settings.initialize(RuntimeEnvironment.getApplication());
        Settings.preferences.edit().clear().commit();
        Settings.activeAt.clear();
        CrashGuard.resetForTests();
        CrashGuard.onProcessStart(RuntimeEnvironment.getApplication());
        retryLater = MessageLog.retryLater;
        MessageLog.retryLater = delay -> { };
        drainSoon = MessageLog.drainSoon;
        MessageLog.drainSoon = () -> { };
        takenLater = MessageLog.takenLater;
        drops.clear();
        MessageLog.takenLater = drops::add;
        room = MessageLogMedia.room;
        MessageLogMedia.room = dir -> 512L << 30;
        MessageLog.retry();
        MessageLog.forgetCaptures();
        Settings.hookErrors.clear();
        MessageLog.vault = new MessageLogTest.SoftwareVault();
        assertTrue(MessageLog.clear());
        Settings.preferences.edit().putBoolean(MessageLog.KEY, true).commit();
    }

    @After public void tidy() {
        assertTrue(MessageLog.clear());
        MessageLog.retryLater = retryLater;
        MessageLog.drainSoon = drainSoon;
        MessageLog.takenLater = takenLater;
        MessageLogMedia.room = room;
        MessageLog.vault = null;
    }

    private File home(String name) {
        return new File(context.getFilesDir(), name);
    }

    private static byte[] bytes(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }

    /** Logs message [id] and keeps [file] with it. */
    private String keep(String id, byte[] file, String kind) throws Exception {
        MessageLog.storeNow("Sent something", THREAD, id);
        String name = MessageLogAttachment.name(THREAD, id, kind);
        assertTrue(MessageLogMedia.put(context, name, file, () -> MessageLog.attachLookedUp(THREAD, id, name, kind)));
        assertEquals(name, entry(id).media);
        return name;
    }

    /** The same for a file sealed whole with the log's own key, the way all of them were before there were parts. */
    private String keepWhole(String id, byte[] file, String kind) throws Exception {
        MessageLog.storeNow("Sent something", THREAD, id);
        String name = MessageLogAttachment.name(THREAD, id, kind);
        File dir = home(MessageLogMedia.DIR);
        assertTrue(dir.isDirectory() || dir.mkdirs());
        MessageLog.sealInto(dir, name, file);
        assertTrue(MessageLog.attachLookedUp(THREAD, id, name, kind));
        return name;
    }

    private static MessageLog.Entry entry(String id) {
        for (MessageLog.Entry entry : MessageLog.entries()) if (id.equals(entry.id)) return entry;
        throw new AssertionError("no entry for " + id);
    }

    private byte[] played(String name) throws Exception {
        try (MediaDataSource source = MessageLogMedia.source(context, name)) {
            byte[] all = new byte[(int) source.getSize()];
            for (int at = 0; at < all.length; ) at += source.readAt(at, all, at, all.length - at);
            return all;
        }
    }

    @Test public void theLogTakesATenthOfTheRoomThereIs() {
        long gb = 1L << 30;
        MessageLogMedia.room = dir -> 20 * gb;
        assertEquals(2 * gb, MessageLogMedia.limit(context, 0));
        // What it has already counts as room, so it doesn't shrink as it fills.
        MessageLogMedia.room = dir -> 18 * gb;
        assertEquals(2 * gb, MessageLogMedia.limit(context, 2 * gb));
        // However much there is, and however little.
        MessageLogMedia.room = dir -> 400 * gb;
        assertEquals(5 * gb, MessageLogMedia.limit(context, 0));
        MessageLogMedia.room = dir -> 0;
        assertEquals(32L << 20, MessageLogMedia.limit(context, 0));
    }

    @Test public void theOldestFilesGoFirstPastTheLimit() throws Exception {
        File dir = home(MessageLogMedia.DIR);
        assertTrue(dir.mkdirs());
        List<MessageLog.Entry> entries = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String name = MessageLogAttachment.name(THREAD, "mid." + i, MessageLogAttachment.VIDEO);
            try (RandomAccessFile file = new RandomAccessFile(new File(dir, name), "rw")) {
                file.setLength(30L << 20);
            }
            entries.add(new MessageLog.Entry(1_000 + i, THREAD, "", "", "", "mid." + i, false, true, name, MessageLogAttachment.VIDEO));
        }
        // 1 GB of room with the 150 MB the files take: a tenth is 100 MB and a bit, which holds three of them.
        MessageLogMedia.room = room -> (1L << 30) - (150L << 20) + (10L << 20);
        MessageLogMedia.tidy(context, entries);
        for (int i = 0; i < 5; i++) assertEquals("file " + i, i >= 2, new File(dir, entries.get(i).media).isFile());
        // With room again, nothing more goes.
        MessageLogMedia.room = room -> 512L << 30;
        MessageLogMedia.tidy(context, entries);
        assertEquals(3, dir.list().length);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void aFileKeptBeforeThereWerePartsStillOpensAndPlays() throws Exception {
        byte[] photo = bytes(5_000), video = bytes(9 * 1024 * 1024);
        String whole = keepWhole("mid.1", photo, MessageLogAttachment.PHOTO);
        String film = keepWhole("mid.2", video, MessageLogAttachment.VIDEO);
        String parts = keep("mid.3", photo, MessageLogAttachment.PHOTO);
        assertFalse(MessageLogParts.is(MessageLogMedia.file(context, whole)));
        assertTrue(MessageLogParts.is(MessageLogMedia.file(context, parts)));
        assertArrayEquals(photo, MessageLogMedia.open(context, whole));
        assertArrayEquals(video, played(film));
        assertArrayEquals(photo, MessageLogMedia.open(context, parts));
        assertArrayEquals(photo, played(parts));
        assertNull(MessageLogMedia.open(context, MessageLogAttachment.name(THREAD, "mid.4", "")));
        assertNull(MessageLogMedia.source(context, MessageLogAttachment.name(THREAD, "mid.4", "")));
        assertNull(MessageLogMedia.source(context, "../" + MessageLog.FILE));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Undo brings back files of any size, old and new, under new keys, beside what came in since the Clear. */
    @Test public void undoBringsEveryFileBack() throws Exception {
        byte[] video = bytes(20 * 1024 * 1024), photo = bytes(5_000), old = bytes(6_000), since = bytes(7_000);
        String film = keep("mid.1", video, MessageLogAttachment.VIDEO);
        String picture = keep("mid.2", photo, MessageLogAttachment.PHOTO);
        String whole = keepWhole("mid.3", old, MessageLogAttachment.PHOTO);
        for (boolean newer : new boolean[] {false, true}) {
            MessageLog.Cleared cleared = MessageLog.clearForUndo();
            assertTrue(cleared.cleared);
            assertEquals(List.of(), MessageLog.entries());
            assertFalse(home(MessageLogMedia.DIR).exists());
            assertFalse(home(MessageLogMedia.KEYS).exists());
            for (String name : new String[] {film, picture, whole}) assertNull(MessageLogMedia.open(context, name));
            String next = newer ? keep("mid.4", since, MessageLogAttachment.PHOTO) : null;
            assertTrue(MessageLog.restore(cleared));
            assertFalse(home(MessageLogMedia.TAKEN).exists());
            assertEquals(newer ? 4 : 3, MessageLog.entries().size());
            assertArrayEquals(video, played(film));
            assertArrayEquals(photo, MessageLogMedia.open(context, picture));
            assertArrayEquals(old, MessageLogMedia.open(context, whole));
            if (newer) assertArrayEquals(since, MessageLogMedia.open(context, next));
            // A write after it keeps them all, and so do new files.
            String more = keep(newer ? "mid.6" : "mid.5", since, MessageLogAttachment.PHOTO);
            assertArrayEquals(video, played(film));
            assertArrayEquals(since, MessageLogMedia.open(context, more));
            if (!newer) assertTrue(MessageLog.entries().size() == 4);
            MessageLog.Entry gone = entry(newer ? "mid.6" : "mid.5");
            assertFalse(gone.media.isEmpty());
            // Its turn to be dropped comes after it was brought back, and takes nothing.
            for (Runnable drop : drops) drop.run();
            assertArrayEquals(video, played(film));
            if (!newer) {
                // Back to three for the second round.
                List<MessageLog.Entry> three = new ArrayList<>(MessageLog.entries());
                three.removeIf(entry -> entry.id.equals("mid.5"));
                java.util.Collections.reverse(three);
                MessageLog.write(context, three);
            }
        }
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Once Undo is over what it held goes off the phone, and the messages come back without their files if it's late. */
    @Test public void whatClearTookGoesOnceUndoIsOver() throws Exception {
        String film = keep("mid.1", bytes(1_000_000), MessageLogAttachment.VIDEO);
        MessageLog.Cleared first = MessageLog.clearForUndo();
        assertTrue(home(MessageLogMedia.TAKEN).isDirectory());
        String next = keep("mid.2", bytes(2_000), MessageLogAttachment.PHOTO);
        MessageLog.Cleared second = MessageLog.clearForUndo();
        assertEquals(2, drops.size());
        // The first one's turn leaves the second one's files alone.
        drops.get(0).run();
        assertEquals(1, home(MessageLogMedia.TAKEN).list().length);
        assertTrue(MessageLog.restore(second));
        assertArrayEquals(bytes(2_000), MessageLogMedia.open(context, next));
        assertTrue(MessageLog.restore(first));
        assertNull(MessageLogMedia.open(context, film));

        MessageLog.Cleared third = MessageLog.clearForUndo();
        assertTrue(home(MessageLogMedia.TAKEN).isDirectory());
        drops.get(2).run();
        assertFalse(home(MessageLogMedia.TAKEN).exists());
        assertTrue(MessageLog.restore(third));
        assertEquals(2, MessageLog.entries().size());
        assertNull(MessageLogMedia.open(context, next));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** With the keys gone, a file copied off the phone before the Clear doesn't open again when it's put back. */
    @Test public void aClearedFileNeverOpensAgain() throws Exception {
        byte[] photo = bytes(5_000);
        String name = keep("mid.1", photo, MessageLogAttachment.PHOTO);
        byte[] copy = Files.readAllBytes(MessageLogMedia.file(context, name).toPath());
        MessageLog.clearForUndo();
        assertTrue(MessageLog.clear());
        assertFalse(home(MessageLogMedia.TAKEN).exists());
        assertFalse(home(MessageLogMedia.KEYS).exists());
        keep("mid.2", photo, MessageLogAttachment.PHOTO);
        Files.write(MessageLogMedia.file(context, name).toPath(), copy);
        assertThrows(MessageLog.Damaged.class, () -> MessageLogMedia.open(context, name));
        assertThrows(MessageLog.Damaged.class, () -> MessageLogMedia.source(context, name));
    }

    /** A process that ended in the middle of a file, or with an Undo showing, leaves something for the next one to drop. */
    @Test public void whatAnEndedProcessLeftIsDroppedAtTheNextStart() throws Exception {
        keep("mid.1", bytes(5_000), MessageLogAttachment.PHOTO);
        File incoming = home(MessageLogMedia.INCOMING);
        assertEquals("nothing is left of a file that went in", 0, incoming.list().length);
        assertTrue(new File(incoming, "file123.tmp").createNewFile());
        MessageLog.clearForUndo();
        assertTrue(incoming.mkdirs() || incoming.isDirectory());
        assertTrue(new File(incoming, "file456.tmp").createNewFile());
        try (MessageLogMedia.Incoming writing = MessageLogMedia.incoming(context)) {
            writing.write(bytes(100), 0, 100);
            MessageLog.expireNow();
            // This process took those files and is writing that one, so both stay.
            assertTrue(home(MessageLogMedia.TAKEN).isDirectory());
            assertEquals(1, incoming.list().length);
        }
        assertEquals(0, incoming.list().length);
        MessageLogMedia.takes = 0;
        MessageLog.expireNow();
        assertFalse(home(MessageLogMedia.TAKEN).exists());
        assertFalse(incoming.exists());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A repatch without the log clears whatever there is of it, a video half in and an Undo included. */
    @Test public void anythingLeftOfTheLogIsALeftover() throws Exception {
        assertNull(MessageLog.dropLeftovers(context));
        for (String name : new String[] {MessageLogMedia.DIR, MessageLogMedia.INCOMING, MessageLogMedia.TAKEN}) {
            assertTrue(home(name).mkdirs());
            assertTrue(new File(home(name), "file").createNewFile());
            MessageLog.dropLeftovers(context).get();
            assertFalse(name, home(name).exists());
        }
        assertTrue(home(MessageLogMedia.KEYS).createNewFile());
        MessageLog.dropLeftovers(context).get();
        assertFalse(home(MessageLogMedia.KEYS).exists());
        assertNull(MessageLog.dropLeftovers(context));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Keys the log's key no longer opens are started over: what they were for is gone, and what comes next is kept. */
    @Test public void keysThatNoLongerOpenAreStartedOver() throws Exception {
        String name = keep("mid.1", bytes(5_000), MessageLogAttachment.PHOTO);
        byte[] kept = Files.readAllBytes(home(MessageLogMedia.KEYS).toPath());
        kept[kept.length - 1] ^= 1;
        Files.write(home(MessageLogMedia.KEYS).toPath(), kept);
        assertThrows(MessageLog.Damaged.class, () -> MessageLogMedia.open(context, name));
        String next = keep("mid.2", bytes(6_000), MessageLogAttachment.PHOTO);
        assertArrayEquals(bytes(6_000), MessageLogMedia.open(context, next));
    }

    /** A keystore that's only busy costs one file, and neither the keys nor anything kept with them. */
    @Test public void aBusyKeystoreLosesNothingKept() throws Exception {
        byte[] photo = bytes(5_000);
        String name = keep("mid.1", photo, MessageLogAttachment.PHOTO);
        MessageLog.Vault working = MessageLog.vault;
        byte[] keys = Files.readAllBytes(home(MessageLogMedia.KEYS).toPath());
        MessageLog.vault = new MessageLog.Vault() {
            @Override public byte[] seal(byte[] plain) throws Exception { throw new IOException("busy"); }
            @Override public byte[] open(byte[] blob) throws Exception { throw new IOException("busy"); }
            @Override public void forget() {}
        };
        String next = MessageLogAttachment.name(THREAD, "mid.2", "");
        assertThrows(IOException.class, () -> MessageLogMedia.put(context, next, photo, () -> fail("nothing was kept")));
        MessageLog.vault = working;
        assertArrayEquals(keys, Files.readAllBytes(home(MessageLogMedia.KEYS).toPath()));
        assertArrayEquals(photo, MessageLogMedia.open(context, name));
        String[] left = home(MessageLogMedia.INCOMING).list();
        assertEquals(0, left == null ? 0 : left.length);
        assertTrue(MessageLogMedia.put(context, next, photo, () -> {}));
        assertArrayEquals(photo, MessageLogMedia.open(context, next));
    }

    /** A file can be in before its message is written, and another chat's write in between leaves it alone. */
    @Test public void aWaitingMessagesFileSurvivesAnotherWrite() throws Exception {
        keep("mid.1", bytes(100), MessageLogAttachment.PHOTO);
        MessageLog.queue("Sent a photo", THREAD, "mid.2");
        String name = MessageLogAttachment.name(THREAD, "mid.2", "");
        assertTrue(MessageLogMedia.put(context, name, bytes(5_000),
            () -> assertTrue(MessageLog.attachLookedUp(THREAD, "mid.2", name, MessageLogAttachment.PHOTO))));
        assertTrue(MessageLog.markNow("mid.1", THREAD, null));
        assertTrue(MessageLogMedia.file(context, name).isFile());
        MessageLog.drain();
        assertArrayEquals(bytes(5_000), MessageLogMedia.open(context, entry("mid.2").media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A file that never finished, or whose name isn't one of the log's, leaves nothing. */
    @Test public void aFileThatIsntPlacedLeavesNothing() throws Exception {
        try (MessageLogMedia.Incoming file = MessageLogMedia.incoming(context)) {
            file.write(bytes(1_000), 0, 1_000);
        }
        try (MessageLogMedia.Incoming file = MessageLogMedia.incoming(context)) {
            file.write(bytes(1_000), 0, 1_000);
            assertThrows(IOException.class, () -> file.place("../escape", () -> fail("nothing was kept")));
        }
        assertEquals(0, home(MessageLogMedia.INCOMING).list().length);
        assertFalse(home(MessageLogMedia.DIR).exists());
        assertTrue(Arrays.stream(context.getFilesDir().list()).noneMatch(name -> name.contains("escape")));
    }
}
