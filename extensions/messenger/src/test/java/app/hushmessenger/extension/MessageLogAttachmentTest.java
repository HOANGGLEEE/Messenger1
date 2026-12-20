package app.hushmessenger.extension;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import com.facebook.messaging.model.attachment.Attachment;
import com.facebook.messaging.model.attachment.AttachmentImageMap;
import com.facebook.messaging.model.attachment.AudioData;
import com.facebook.messaging.model.attachment.ImageData;
import com.facebook.messaging.model.attachment.ImageUrl;
import com.facebook.messaging.model.attachment.VideoData;
import com.facebook.messaging.model.messages.Message;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Keeping a message's own media: finding its address, fetching it, and pointing the entry at the file. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 36})
public class MessageLogAttachmentTest {
    private static final String ADDRESS = "https://cdn.example.com/audio.mp4?oe=6A1B2C3D";
    private static final String SMALL = "https://cdn.example.com/photo-s.jpg?oe=6A1B2C3D";
    private static final String BIG = "https://cdn.example.com/photo-l.jpg?oe=6A1B2C3D";
    /** A video's own address and the thumbnail Messenger sends beside it, which look alike on the message. */
    private static final String MOVIE = "https://cdn.example.com/video.mp4?oe=6A1B2C3D";
    private static final String THUMB = "https://cdn.example.com/video-thumb.jpg?oe=6A1B2C3D";
    private static final String THREAD = "thread-7";
    private static final String ID = "mid.100";
    /** Stands in for the fetch, so no test reaches a network. */
    private static final byte[] CLIP = "ftypM4A clip bytes".getBytes(StandardCharsets.UTF_8);

    /** The message, preview and file tokens in an encrypted chat's in-app address, the order Messenger writes them in. */
    private static final String PK = "4096";
    private static final String PREVIEW_TOKEN = "preview-token";
    private static final String FILE_TOKEN = "file-token";
    private static final String QUERY = "content_type=1&is_decouple_tam=true";
    private static final byte[] PREVIEW_JPEG = bytesOf(0xFF, 0xD8, 0xFF, 0xE0, 'p', 'r', 'e', 'v');
    private static final byte[] FULL_JPEG = bytesOf(0xFF, 0xD8, 0xFF, 0xE1, 'f', 'u', 'l', 'l', 's', 'i', 'z', 'e');

    private java.util.function.Function<String, byte[]> download;
    private java.util.function.ToLongFunction<String> measure;
    private java.util.function.Function<String, byte[]> openInApp;
    private java.util.function.LongConsumer retryLater;
    private Runnable drainSoon;
    private java.util.concurrent.Executor fetchOn;
    private java.util.concurrent.Executor lookUpOn;
    private java.util.concurrent.Executor carryOn;
    private MessageLogAttachment.Opener stream;
    private java.util.function.ToLongFunction<File> room;
    private java.util.function.ObjLongConsumer<Runnable> tryAgainAfter;
    private java.util.function.ObjLongConsumer<Runnable> lookUpAfter;
    /** The tries set up for later, in order, with how long each waits. */
    private final List<Runnable> tries = new java.util.ArrayList<>();
    private final List<Long> waits = new java.util.ArrayList<>();
    private final List<String> asked = new java.util.ArrayList<>();
    private final List<String> measured = new java.util.ArrayList<>();

    @Before public void reset() {
        Settings.initialize(RuntimeEnvironment.getApplication());
        Settings.preferences.edit().clear().commit();
        Settings.activeAt.clear();
        CrashGuard.resetForTests();
        CrashGuard.onProcessStart(RuntimeEnvironment.getApplication());
        retryLater = MessageLog.retryLater;
        MessageLog.retryLater = delay -> { };
        drainSoon = MessageLog.drainSoon;
        MessageLog.drainSoon = () -> { };
        MessageLog.retry();
        MessageLog.forgetCaptures();
        MessageLogAttachment.forgetHeld();
        Settings.hookErrors.clear();
        MessageLog.vault = new MessageLogTest.SoftwareVault();
        logFile().delete();
        MessageLogMedia.deleteAll(Settings.appContext);
        download = MessageLogAttachment.download;
        measure = MessageLogAttachment.measure;
        openInApp = MessageLogAttachment.openInApp;
        fetchOn = MessageLogAttachment.fetchOn;
        lookUpOn = MessageLogAttachment.lookUpOn;
        carryOn = MessageLogAttachment.carryOn;
        MessageLogAttachment.carryOn = Runnable::run;
        stream = MessageLogAttachment.stream;
        room = MessageLogMedia.room;
        // Plenty, whatever the machine the tests run on has.
        MessageLogMedia.room = dir -> 512L << 30;
        tryAgainAfter = MessageLogAttachment.tryAgainAfter;
        lookUpAfter = MessageLogAttachment.lookUpAfter;
        tries.clear();
        waits.clear();
        MessageLogAttachment.tryAgainAfter = (task, delayMs) -> {
            tries.add(task);
            waits.add(delayMs);
        };
        TamServer.files.clear();
        TamServer.onDisk.clear();
        TamServer.opened.clear();
        Robolectric.setupContentProvider(TamServer.class, Settings.appContext.getPackageName() + ".tam-attachment");
        asked.clear();
        measured.clear();
        MessageLogAttachment.download = address -> {
            asked.add(address);
            return CLIP;
        };
        // What the server says about a video and its thumbnail, which is how the two are told apart.
        MessageLogAttachment.measure = address -> {
            measured.add(address);
            return MOVIE.equals(address) ? 2_000_000 : THUMB.equals(address) ? 40_000 : -1;
        };
        Settings.preferences.edit().putBoolean(MessageLog.KEY, true).putBoolean(MessageLog.KEEP_VOICE, true)
            .putBoolean(MessageLog.KEEP_PHOTOS, true).putBoolean(MessageLog.KEEP_VIDEOS, true).commit();
    }

    @After public void tidy() {
        MessageLogAttachment.download = download;
        MessageLogAttachment.measure = measure;
        MessageLogAttachment.openInApp = openInApp;
        MessageLogAttachment.fetchOn = fetchOn;
        MessageLogAttachment.lookUpOn = lookUpOn;
        MessageLogAttachment.carryOn = carryOn;
        MessageLogAttachment.stream = stream;
        MessageLogMedia.room = room;
        MessageLogAttachment.tryAgainAfter = tryAgainAfter;
        MessageLogAttachment.lookUpAfter = lookUpAfter;
        TamServer.files.clear();
        TamServer.onDisk.clear();
        TamServer.opened.clear();
        MessageLogAttachment.forgetHeld();
        MessageLog.retryLater = retryLater;
        MessageLog.drainSoon = drainSoon;
        logFile().delete();
        MessageLogMedia.deleteAll(Settings.appContext);
        MessageLog.vault = null;
    }

    private File logFile() {
        return new File(Settings.appContext.getFilesDir(), MessageLog.FILE);
    }

    private static Message voiceMessage() {
        return Message.with(Attachment.audio(new AudioData(Uri.parse(ADDRESS))));
    }

    private static Message photoMessage() {
        return Message.with(Attachment.image(ImageData.of(
            AttachmentImageMap.of(new ImageUrl(240, 180, SMALL)),
            AttachmentImageMap.of(new ImageUrl(1440, 1920, BIG), new ImageUrl(480, 640, SMALL)))));
    }

    private static Message videoMessage() {
        return Message.with(Attachment.video(new VideoData(Uri.parse(MOVIE), Uri.parse(THUMB))));
    }

    private static MessageLogAttachment.Found audio() {
        return new MessageLogAttachment.Found(ADDRESS, MessageLogAttachment.AUDIO);
    }

    private static MessageLogAttachment.Found photo() {
        return new MessageLogAttachment.Found(BIG, MessageLogAttachment.PHOTO);
    }

    private static MessageLogAttachment.Found video() {
        return new MessageLogAttachment.Found(new String[] {MOVIE, THUMB}, MessageLogAttachment.VIDEO);
    }

    private static String nameOf(String kind) {
        return MessageLogAttachment.name(THREAD, ID, kind);
    }

    @Test public void theAddressIsFoundThroughTheAttachmentsOwnTypes() {
        MessageLogAttachment.Found found = MessageLogAttachment.found(voiceMessage());
        assertEquals(ADDRESS, found.address());
        assertEquals(MessageLogAttachment.AUDIO, found.kind);
    }

    /** Messenger offers the same photo at several sizes, and only the biggest is worth keeping. */
    @Test public void aPhotosBiggestAddressIsTheOneFound() {
        MessageLogAttachment.Found found = MessageLogAttachment.found(photoMessage());
        assertEquals(BIG, found.address());
        assertEquals(MessageLogAttachment.PHOTO, found.kind);
    }

    /** A photo with no size against any address still gets kept, from the first address that's the message's own. */
    @Test public void aPhotoWithNoSizesStillHasAnAddress() {
        Message message = Message.with(Attachment.image(ImageData.of(null,
            AttachmentImageMap.of(new ImageUrl(0, 0, BIG)))));
        assertEquals(BIG, MessageLogAttachment.found(message).address());
    }

    /**
     * A video arrives with its own address and its thumbnail's, both the same type and neither marked, so both are
     * carried off Messenger's thread and nothing is asked over the network while the message is being logged.
     */
    @Test public void bothOfAVideosAddressesAreCarried() {
        MessageLogAttachment.Found found = MessageLogAttachment.found(videoMessage());
        assertEquals(MessageLogAttachment.VIDEO, found.kind);
        assertArrayEquals(new String[] {MOVIE, THUMB}, found.addresses);
        assertEquals(List.of(), measured);
        assertEquals(List.of(), asked);
    }

    @Test public void anotherKindOfAttachmentHasNoAddressToFind() {
        assertNull(MessageLogAttachment.found(Message.with(Attachment.video(new VideoData(null)))));
        assertNull(MessageLogAttachment.found(Message.with()));
        assertNull(MessageLogAttachment.found(Message.with(Attachment.audio(new AudioData(null)))));
        assertNull(MessageLogAttachment.found(Message.with(Attachment.image(ImageData.of(null, null)))));
        assertNull(MessageLogAttachment.found(new Object()));
        assertNull(MessageLogAttachment.found(null));
    }

    /** Only the signed address the message came with. A file already on the phone is Messenger's to hand out, not ours. */
    @Test public void anAddressThatIsntTheMessagesOwnIsLeftAlone() {
        for (String address : new String[] {"file:///data/data/com.facebook.orca/clip.mp4", "content://media/external/audio/1",
            "http://cdn.example.com/audio.mp4", "content://com.example.other.tam-attachment/4096/a/b",
            "msys://com.example.other.tam-attachment/4096/a/b", "msys://ae-media/4096/a/b"}) {
            assertNull(address, MessageLogAttachment.found(Message.with(Attachment.audio(new AudioData(Uri.parse(address))))));
            assertNull(address, MessageLogAttachment.found(Message.with(Attachment.image(ImageData.of(null,
                AttachmentImageMap.of(new ImageUrl(1440, 1920, address)))))));
        }
    }

    @Test public void nothingIsReadWithTheSwitchesOff() {
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_VOICE, false).commit();
        assertNull(MessageLogAttachment.found(voiceMessage()));
        assertEquals(BIG, MessageLogAttachment.found(photoMessage()).address());
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_VIDEOS, false).commit();
        assertNull(MessageLogAttachment.found(videoMessage()));
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_PHOTOS, false).commit();
        assertNull(MessageLogAttachment.found(photoMessage()));
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_VOICE, true).putBoolean(MessageLog.KEY, false).commit();
        assertNull(MessageLogAttachment.found(voiceMessage()));
        Settings.preferences.edit().putBoolean(MessageLog.KEY, true).putBoolean("paused", true).commit();
        assertNull(MessageLogAttachment.found(voiceMessage()));
    }

    /** The hook hands the message over before its text, and what it found waits there for the log's own call. */
    @Test public void theHookHandsTheAddressOverWithTheMessage() {
        Settings.incomingMessageMedia(voiceMessage());
        assertEquals(ADDRESS, Settings.takeIncomingMessageMedia().address());
        assertNull(Settings.takeIncomingMessageMedia());
        Settings.incomingMessageMedia(voiceMessage());
        Settings.incomingMessageMedia(Message.with());
        assertNull("a message with no media clears what the one before it left", Settings.takeIncomingMessageMedia());
    }

    /** The message stored, then its clip fetched and sealed where the log's screen plays it from. */
    @Test public void aClipIsKeptWithItsMessage() throws Exception {
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.AUDIO), MessageLogAttachment.keepNow(THREAD, ID, audio()));
        assertEquals(List.of(ADDRESS), asked);
        List<MessageLog.Entry> entries = MessageLog.entries();
        assertEquals(1, entries.size());
        MessageLog.Entry kept = entries.get(0);
        assertTrue(kept.attachment);
        assertEquals(MessageLogAttachment.AUDIO, kept.mediaType);
        assertEquals(nameOf(MessageLogAttachment.AUDIO), kept.media);
        assertArrayEquals(CLIP, MessageLogMedia.open(Settings.appContext, kept.media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A photo takes the name the notification's own preview would have, so the entry only ever has one picture. */
    @Test public void aPhotoIsKeptUnderThePicturesOwnName() throws Exception {
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(MessageLog.digest(THREAD + '\u0000' + ID), nameOf(MessageLogAttachment.PHOTO));
        assertEquals(nameOf(MessageLogAttachment.PHOTO), MessageLogAttachment.keepNow(THREAD, ID, photo()));
        assertEquals(List.of(BIG), asked);
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertEquals("", kept.mediaType);
        assertEquals(nameOf(MessageLogAttachment.PHOTO), kept.media);
        assertArrayEquals(CLIP, MessageLogMedia.open(Settings.appContext, kept.media));
    }

    /** The video, not the thumbnail beside it: the server says how big each is, and a thumbnail is a fraction of its video. */
    @Test public void theBiggerOfAVideosAddressesIsTheOneKept() throws Exception {
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.VIDEO), MessageLogAttachment.keepNow(THREAD, ID, video()));
        assertEquals(List.of(MOVIE, THUMB), measured);
        assertEquals(List.of(MOVIE), asked);
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertEquals(MessageLogAttachment.VIDEO, kept.mediaType);
        assertEquals(nameOf(MessageLogAttachment.VIDEO), kept.media);
        assertArrayEquals(CLIP, MessageLogMedia.open(Settings.appContext, kept.media));
        assertNotEquals(nameOf(MessageLogAttachment.PHOTO), kept.media);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Some servers won't answer how big a file is, and then the only way left to tell the two apart is to fetch both. */
    @Test public void bothAreFetchedWhenNothingSaysHowBigTheyAre() throws Exception {
        byte[] movie = new byte[4096];
        MessageLogAttachment.measure = address -> {
            measured.add(address);
            return -1;
        };
        MessageLogAttachment.download = address -> {
            asked.add(address);
            return MOVIE.equals(address) ? movie : CLIP;
        };
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.VIDEO), MessageLogAttachment.keepNow(THREAD, ID, video()));
        assertEquals(List.of(MOVIE, THUMB), asked);
        assertArrayEquals(movie, MessageLogMedia.open(Settings.appContext, MessageLog.entries().get(0).media));
    }

    /** A video is the largest thing the log keeps, and one past that size leaves its message logged without it. */
    @Test public void aVideoPastItsSizeIsntKept() {
        MessageLogAttachment.download = address -> {
            MessageLogAttachment.MISS.set(MessageLogAttachment.PAST);
            return null;
        };
        MessageLogAttachment.stream = address -> { throw new AssertionError("nothing this big is opened"); };
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals("", MessageLogAttachment.keepNow(THREAD, ID, video()));
        assertTrue(MessageLog.entries().get(0).media.isEmpty());
        assertEquals(List.of(), tries);
        assertEquals(100 * 1024 * 1024, MessageLogAttachment.MAX_VIDEO_BYTES);
        // Everything held in memory on its way in can be opened whole again.
        assertTrue(MessageLogAttachment.MAX_IN_MEMORY_BYTES <= MessageLogMedia.MAX_WHOLE_BYTES);
    }

    /** The clip can land while the message is still waiting to be written, and then the one write carries both. */
    @Test public void aClipThatArrivesBeforeTheWriteGoesInWithIt() throws Exception {
        MessageLog.queue(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.AUDIO), MessageLogAttachment.keepNow(THREAD, ID, audio()));
        MessageLog.drain();
        List<MessageLog.Entry> entries = MessageLog.entries();
        assertEquals(1, entries.size());
        assertEquals(MessageLogAttachment.AUDIO, entries.get(0).mediaType);
        assertArrayEquals(CLIP, MessageLogMedia.open(Settings.appContext, entries.get(0).media));
    }

    /** Messenger builds one message's notification twice, and the second fetch is the one that isn't needed. */
    @Test public void theSameClipIsFetchedOnce() {
        assertEquals(nameOf(MessageLogAttachment.AUDIO), MessageLogAttachment.keepNow(THREAD, ID, audio()));
        assertEquals(nameOf(MessageLogAttachment.AUDIO), MessageLogAttachment.keepNow(THREAD, ID, audio()));
        assertEquals(List.of(ADDRESS), asked);
    }

    @Test public void aMessageStaysLoggedWhenItsMediaCantBeFetched() {
        MessageLogAttachment.download = address -> {
            asked.add(address);
            return null;
        };
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals("", MessageLogAttachment.keepNow(THREAD, ID, audio()));
        List<MessageLog.Entry> entries = MessageLog.entries();
        assertEquals(1, entries.size());
        assertTrue(entries.get(0).media.isEmpty());
        assertEquals("", entries.get(0).mediaType);
        assertFalse(new File(Settings.appContext.getFilesDir(), MessageLogMedia.DIR).isDirectory());
    }

    /** A file past the kind's own size isn't kept, so one huge photo can't push the rest of the log out. */
    @Test public void mediaPastItsSizeIsntKept() {
        MessageLogAttachment.download = address -> new byte[MessageLogAttachment.MAX_AUDIO_BYTES + 1];
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals("", MessageLogAttachment.keepNow(THREAD, ID, audio()));
        assertTrue(MessageLog.entries().get(0).media.isEmpty());
        assertTrue(MessageLogAttachment.MAX_PHOTO_BYTES >= MessageLogAttachment.MAX_AUDIO_BYTES);
    }

    /** A picture off the notification is what the log already had for this message, so it keeps it. */
    @Test public void aPictureAlreadyKeptIsntReplaced() throws Exception {
        MessageLog.storeNow(null, THREAD, ID);
        String picture = MessageLog.digest(THREAD + '\u0000' + ID);
        File dir = new File(Settings.appContext.getFilesDir(), MessageLogMedia.DIR);
        dir.mkdirs();
        MessageLog.sealInto(dir, picture, "a picture".getBytes(StandardCharsets.UTF_8));
        assertTrue(MessageLog.attachNow(THREAD, ID, picture, ""));
        assertFalse(MessageLog.attachNow(THREAD, ID, nameOf(MessageLogAttachment.AUDIO), MessageLogAttachment.AUDIO));
        List<MessageLog.Entry> entries = MessageLog.entries();
        assertEquals(picture, entries.get(0).media);
        assertEquals("", entries.get(0).mediaType);
    }

    /** A clip whose message isn't in the log has nothing to belong to, and the next write drops the file. */
    @Test public void aClipWithNoMessageIsntKept() {
        assertFalse(MessageLog.attachNow(THREAD, ID, nameOf(MessageLogAttachment.AUDIO), MessageLogAttachment.AUDIO));
    }

    /** The kind is a column of its own, and a log written before it still reads the way it did. */
    @Test public void theKindSurvivesAWriteAndAnOlderLogStillReads() throws Exception {
        MessageLog.write(Settings.appContext, List.of(
            new MessageLog.Entry(1_700_000_000_000L, THREAD, "", "Ana", "", ID, false, true, "a".repeat(64), MessageLogAttachment.AUDIO),
            new MessageLog.Entry(1_700_000_001_000L, THREAD, "", "Ana", "", "mid.101", false, true, "b".repeat(64)),
            new MessageLog.Entry(1_700_000_002_000L, THREAD, "", "Ana", "", "mid.102", false, true, "c".repeat(64), MessageLogAttachment.VIDEO)));
        List<MessageLog.Entry> back = MessageLog.read(logFile());
        assertEquals(3, back.size());
        assertEquals(MessageLogAttachment.AUDIO, back.get(0).mediaType);
        assertEquals("a".repeat(64), back.get(0).media);
        assertEquals("", back.get(1).mediaType);
        assertEquals("b".repeat(64), back.get(1).media);
        assertEquals(MessageLogAttachment.VIDEO, back.get(2).mediaType);
        assertEquals("c".repeat(64), back.get(2).media);
    }

    /** A kind the log doesn't know reads as a picture, which is what every entry before this was. */
    @Test public void anUnknownKindReadsAsAPicture() throws Exception {
        MessageLog.sealInto(Settings.appContext.getFilesDir(), MessageLog.FILE,
            ("1700000000000\t" + THREAD + "\t\tAna\t\t" + ID + "\t\t" + "a".repeat(64) + "\tsomething\n").getBytes(StandardCharsets.UTF_8));
        List<MessageLog.Entry> back = MessageLog.read(logFile());
        assertEquals(1, back.size());
        assertEquals("", back.get(0).mediaType);
    }

    /** An unsend marks the clip's message like any other, and the clip stays with it. */
    @Test public void anUnsentVoiceMessageKeepsItsClip() {
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.AUDIO), MessageLogAttachment.keepNow(THREAD, ID, audio()));
        assertTrue(MessageLog.markNow(ID, THREAD, ""));
        MessageLog.Entry marked = MessageLog.entries().get(0);
        assertTrue(marked.unsent);
        assertEquals(MessageLogAttachment.AUDIO, marked.mediaType);
        assertEquals(nameOf(MessageLogAttachment.AUDIO), marked.media);
    }

    /** Clear takes the files with the messages, and Undo puts both back. */
    @Test public void clearAndUndoTakeTheClipAlong() throws Exception {
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.AUDIO), MessageLogAttachment.keepNow(THREAD, ID, audio()));
        MessageLog.Cleared cleared = MessageLog.clearForUndo();
        assertTrue(cleared.cleared);
        assertTrue(MessageLog.entries().isEmpty());
        assertTrue(MessageLog.restore(cleared));
        MessageLog.Entry back = MessageLog.entries().get(0);
        assertEquals(MessageLogAttachment.AUDIO, back.mediaType);
        assertArrayEquals(CLIP, MessageLogMedia.open(Settings.appContext, back.media));
    }

    private static byte[] bytesOf(int... values) {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) bytes[i] = (byte) values[i];
        return bytes;
    }

    /** An MP4's opening box, then one track handler of [handler]'s kind, with its tag eight bytes before the kind. */
    private static byte[] mp4(String... handlers) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        appendTo(out, bytesOf(0, 0, 0, 16, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 2, 0));
        for (String handler : handlers) {
            appendTo(out, bytesOf(0, 0, 0, 33, 'h', 'd', 'l', 'r', 0, 0, 0, 0, 0, 0, 0, 0));
            appendTo(out, handler.getBytes(StandardCharsets.US_ASCII));
            appendTo(out, new byte[13]);
        }
        return out.toByteArray();
    }

    private static void appendTo(ByteArrayOutputStream out, byte[] bytes) {
        out.write(bytes, 0, bytes.length);
    }

    /** Where Messenger puts an encrypted chat's picture: inside the app, the message's token, the preview's, the file's. */
    private static String inAppAddress() {
        return "content://" + Settings.appContext.getPackageName() + ".tam-attachment/" + PK + "/" + PREVIEW_TOKEN + "/"
            + FILE_TOKEN + "?" + QUERY;
    }

    /** The same address the way Messenger writes it on accounts moved to its newer media store (#239). */
    private static String msysAddress() {
        return inAppAddress().replace("content://", "msys://");
    }

    /** The same address with the file's own token alone, which is the one asked first. */
    private static String fileItselfAddress() {
        return "content://" + Settings.appContext.getPackageName() + ".tam-attachment/" + PK + "/" + FILE_TOKEN + "?" + QUERY;
    }

    /** An encrypted chat's photo or video as its notification has it: the in-app address at every size, with no sizes. */
    private static Message encryptedMessage() {
        return Message.with(Attachment.image(encryptedPicture()));
    }

    /** The picture Messenger builds for an encrypted chat's push, the in-app address at every size. */
    private static ImageData encryptedPicture() {
        String address = inAppAddress();
        return ImageData.of(AttachmentImageMap.of(new ImageUrl(0, 0, address)),
            AttachmentImageMap.of(new ImageUrl(0, 0, address), new ImageUrl(0, 0, address)));
    }

    /**
     * A clip through the encrypted chat translator the way the patched one runs it: its attachment noted, the picture
     * question answered, and the picture built for it handed back. Returns what the translator stores.
     */
    private static Object throughTheTranslator(Attachment pushed, int stockAnswer, ImageData built) {
        Settings.encryptedMediaAttachment(pushed);
        int answer = Settings.encryptedMediaAddress(stockAnswer);
        return answer == 0 ? "skipped" : Settings.encryptedMediaImage(built);
    }

    /**
     * An encrypted chat's video push gets no in-app address of its own (#239): the translator builds one only for a
     * picture. The clip is answered as one, its picture goes back as nothing so the attachment stays as Messenger made
     * it, and the address waits for the message, whose copy of the attachment says the same words.
     */
    @Test public void anEncryptedChatsVideoClipGetsThePicturesAddress() throws Exception {
        Attachment pushed = Attachment.pushed(ID, "video/mp4");
        Settings.encryptedMediaAttachment(pushed);
        assertEquals(-1, Settings.encryptedMediaAddress(0));
        assertNull(Settings.encryptedMediaImage(encryptedPicture()));
        assertNull(MessageLogAttachment.found(Message.with(Attachment.pushed("mid.other", "video/mp4"))));
        MessageLogAttachment.Found found = MessageLogAttachment.found(Message.with(Attachment.pushed(ID, "video/mp4")));
        assertNotNull(found);
        assertNull(found.kind);
        assertArrayEquals(new String[] {fileItselfAddress(), inAppAddress()}, found.addresses);
        byte[] movie = mp4("soun", "vide");
        TamServer.files.put(FILE_TOKEN, movie);
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.VIDEO), MessageLogAttachment.keepNow(THREAD, ID, found));
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertEquals(MessageLogAttachment.VIDEO, kept.mediaType);
        assertArrayEquals(movie, MessageLogMedia.open(Settings.appContext, kept.media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A voice clip takes the same road and is kept as voice, on the voice switch. */
    @Test public void anEncryptedChatsVoiceClipIsKeptAsVoice() throws Exception {
        assertNull(throughTheTranslator(Attachment.pushed(ID, "audio/mpeg"), 0, encryptedPicture()));
        MessageLogAttachment.Found found = MessageLogAttachment.found(Message.with(Attachment.pushed(ID, "audio/mpeg")));
        assertNotNull(found);
        TamServer.files.put(FILE_TOKEN, mp4("soun"));
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.AUDIO), MessageLogAttachment.keepNow(THREAD, ID, found));
        assertEquals(MessageLogAttachment.AUDIO, MessageLog.entries().get(0).mediaType);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A picture, and anything that isn't a clip, gets Messenger's own answer and keeps the picture it built. */
    @Test public void anEncryptedChatsPictureIsLeftAsMessengerBuiltIt() {
        ImageData built = encryptedPicture();
        Settings.encryptedMediaAttachment(Attachment.pushed(ID, "image/jpeg"));
        assertEquals(1, Settings.encryptedMediaAddress(1));
        assertSame(built, Settings.encryptedMediaImage(built));
        assertEquals("skipped", throughTheTranslator(Attachment.pushed(ID, "application/octet-stream"), 0, built));
        assertEquals("skipped", throughTheTranslator(Attachment.pushed(ID, null), 0, built));
        assertEquals("skipped", throughTheTranslator(null, 0, built));
        assertNull(MessageLogAttachment.found(Message.with(Attachment.pushed(ID, "image/jpeg"))));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Each clip waits on its own switch, and with the log off nothing in the translator changes. */
    @Test public void anEncryptedClipWaitsOnItsOwnSwitch() {
        ImageData built = encryptedPicture();
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_VIDEOS, false).commit();
        assertEquals("skipped", throughTheTranslator(Attachment.pushed(ID, "video/mp4"), 0, built));
        assertSame(built, Settings.encryptedMediaImage(built));
        assertNull(throughTheTranslator(Attachment.pushed(ID, "audio/mpeg"), 0, built));
        Settings.preferences.edit().putBoolean(MessageLog.KEY, false).commit();
        assertEquals("skipped", throughTheTranslator(Attachment.pushed("mid.101", "audio/mpeg"), 0, built));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * A clip whose push lacked what the address needs never reaches the picture: the patched translator skips the block.
     * The next attachment's note forgets it, so a later picture keeps the one Messenger built.
     */
    @Test public void aClipWhoseBlockWasSkippedIsForgottenAtTheNextAttachment() {
        Settings.encryptedMediaAttachment(Attachment.pushed(ID, "video/mp4"));
        assertEquals(-1, Settings.encryptedMediaAddress(0));
        ImageData built = encryptedPicture();
        Settings.encryptedMediaAttachment(Attachment.pushed("mid.101", "image/jpeg"));
        assertEquals(1, Settings.encryptedMediaAddress(1));
        assertSame(built, Settings.encryptedMediaImage(built));
        assertNull(MessageLogAttachment.found(Message.with(Attachment.pushed(ID, "video/mp4"))));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Held addresses are capped, the oldest let go first, so clips whose message never logs don't pile up. */
    @Test public void heldClipAddressesAreCapped() {
        for (int i = 0; i <= MessageLogAttachment.MAX_HELD; i++) {
            assertNull(throughTheTranslator(Attachment.pushed("mid." + i, "video/mp4"), 0, encryptedPicture()));
        }
        assertNull(MessageLogAttachment.found(Message.with(Attachment.pushed("mid.0", "video/mp4"))));
        assertNotNull(MessageLogAttachment.found(Message.with(Attachment.pushed("mid.1", "video/mp4"))));
        assertNotNull(MessageLogAttachment.found(Message.with(Attachment.pushed("mid." + MessageLogAttachment.MAX_HELD,
            "video/mp4"))));
    }

    /**
     * An encrypted chat's picture has no server address, only one inside the app, and it's carried with no kind, since
     * only the file says whether it's the photo or a video behind its preview. Nothing is read on Messenger's thread.
     */
    @Test public void anEncryptedChatsPictureIsFoundAtItsInAppAddress() {
        MessageLogAttachment.Found found = MessageLogAttachment.found(encryptedMessage());
        assertNotNull(found);
        assertNull(found.kind);
        assertArrayEquals(new String[] {fileItselfAddress(), inAppAddress()}, found.addresses);
        assertEquals(List.of(), TamServer.opened);
    }

    /** The file itself, not the preview Messenger's address names first, read through Messenger's own server. */
    @Test public void anEncryptedChatsPhotoIsKeptAtFullSize() throws Exception {
        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        TamServer.files.put(FILE_TOKEN, FULL_JPEG);
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.PHOTO),
            MessageLogAttachment.keepNow(THREAD, ID, MessageLogAttachment.found(encryptedMessage())));
        assertEquals(List.of(fileItselfAddress()), TamServer.opened);
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertEquals("", kept.mediaType);
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, kept.media));
        assertEquals(List.of(), asked);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * #239: on accounts Messenger has moved to its newer media store, the same picture's address starts msys:// rather
     * than content://, and nothing on the phone opens that. It's read at the content:// address with the same server and
     * tokens, the file itself first, and kept at full size.
     */
    @Test public void anEncryptedChatsPhotoAtItsMsysAddressIsKept() throws Exception {
        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        TamServer.files.put(FILE_TOKEN, FULL_JPEG);
        ImageData picture = ImageData.of(AttachmentImageMap.of(new ImageUrl(0, 0, msysAddress())),
            AttachmentImageMap.of(new ImageUrl(0, 0, msysAddress())));
        MessageLogAttachment.Found found = MessageLogAttachment.found(Message.with(Attachment.image(picture)));
        assertNotNull(found);
        assertArrayEquals(new String[] {fileItselfAddress(), inAppAddress()}, found.addresses);
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.PHOTO), MessageLogAttachment.keepNow(THREAD, ID, found));
        assertEquals(List.of(fileItselfAddress()), TamServer.opened);
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, MessageLog.entries().get(0).media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * #239: an encrypted chat's notification comes before Messenger has the file on the phone, so its server can't find
     * it yet. The read is asked again a few seconds later, and the file that's there by then is kept in the entry.
     */
    @Test public void anEncryptedChatsPhotoThatIsntDownloadedYetIsKeptOnALaterTry() throws Exception {
        MessageLog.storeNow(null, THREAD, ID);
        MessageLogAttachment.Found found = MessageLogAttachment.found(encryptedMessage());
        assertEquals("", MessageLogAttachment.keepNow(THREAD, ID, found));
        assertEquals("", MessageLog.entries().get(0).media);
        assertEquals(1, tries.size());
        assertEquals(Long.valueOf(MessageLogAttachment.TRY_AGAIN_MS[0]), waits.get(0));

        // Still not there on the second try, so a third is set up a little later.
        tries.remove(0).run();
        assertEquals(1, tries.size());
        assertEquals(Long.valueOf(MessageLogAttachment.TRY_AGAIN_MS[1]), waits.get(1));
        assertEquals("", MessageLog.entries().get(0).media);

        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        TamServer.files.put(FILE_TOKEN, FULL_JPEG);
        tries.remove(0).run();
        assertEquals(List.of(), tries);
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, MessageLog.entries().get(0).media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Media that never turns up stops being asked for once the tries run out, and its entry keeps the words. */
    @Test public void anEncryptedChatsMediaThatNeverTurnsUpStopsBeingAskedFor() throws Exception {
        MessageLog.storeNow(null, THREAD, ID);
        MessageLogAttachment.Found found = MessageLogAttachment.found(encryptedMessage());
        assertEquals("", MessageLogAttachment.keepNow(THREAD, ID, found));
        int ran = 0;
        while (!tries.isEmpty() && ran < 50) {
            tries.remove(0).run();
            ran++;
        }
        assertEquals(MessageLogAttachment.TRY_AGAIN_MS.length, ran);
        assertEquals(List.of(), tries);
        assertEquals("", MessageLog.entries().get(0).media);
        assertTrue(Settings.hookErrors.isEmpty());

        // A later copy of the same message can start asking again, since nothing is waiting for it now.
        assertEquals("", MessageLogAttachment.keepNow(THREAD, ID, found));
        assertEquals(1, tries.size());
    }

    /**
     * #239: a photo or video message nothing can be kept from gets a log line saying what its attachments carry, in
     * words with no address or message text in them.
     */
    @Test public void aMessagesAttachmentsAreDescribedWithoutTheirAddresses() {
        assertEquals("1 attachment(s), the first with picture at an in-app address, video no, voice no, clip held no",
            MessageLogAttachment.shapeOf(encryptedMessage()));
        ImageData msys = ImageData.of(AttachmentImageMap.of(new ImageUrl(0, 0, msysAddress())),
            AttachmentImageMap.of(new ImageUrl(0, 0, msysAddress())));
        assertEquals("1 attachment(s), the first with picture at an msys in-app address, video no, voice no, clip held no",
            MessageLogAttachment.shapeOf(Message.with(Attachment.image(msys))));
        ImageData web = ImageData.of(AttachmentImageMap.of(new ImageUrl(0, 0, "https://example.com/p.jpg?secret=1")),
            AttachmentImageMap.of(new ImageUrl(0, 0, "https://example.com/p.jpg?secret=1")));
        String said = MessageLogAttachment.shapeOf(Message.with(Attachment.image(web), Attachment.pushed("7", "image/jpeg")));
        assertEquals("2 attachment(s), the first with picture at a web address, video no, voice no, clip held no", said);
        assertFalse(said.contains("example") || said.contains("secret"));
        assertEquals(MessageLogAttachment.NO_ATTACHMENT, MessageLogAttachment.shapeOf(Message.with()));
        assertEquals("at a mxc address", MessageLogAttachment.addressKind("mxc://server/id"));
        assertEquals("at an address of no known kind", MessageLogAttachment.addressKind("/sdcard/DCIM/a.jpg"));
        assertEquals("with no address", MessageLogAttachment.addressKind(null));
        assertEquals("19 digits", MessageLogAttachment.wordShape("7532816687293407348"));
        assertEquals("a mid. id", MessageLogAttachment.wordShape("mid.$abc"));
        assertEquals("10 characters", MessageLogAttachment.wordShape("image/jpeg"));
        assertEquals("nothing", MessageLogAttachment.wordShape(null));
    }

    /** The push and the sync copy of one message both miss the file, and one wait covers the two. */
    @Test public void bothCopiesOfAnEncryptedMessageWaitOnce() throws Exception {
        MessageLog.storeNow(null, THREAD, ID);
        MessageLogAttachment.Found found = MessageLogAttachment.found(encryptedMessage());
        assertEquals("", MessageLogAttachment.keepNow(THREAD, ID, found));
        assertEquals("", MessageLogAttachment.keepNow(THREAD, ID, MessageLogAttachment.found(encryptedMessage())));
        assertEquals(1, tries.size());

        TamServer.files.put(FILE_TOKEN, FULL_JPEG);
        tries.remove(0).run();
        assertEquals(List.of(), tries);
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, MessageLog.entries().get(0).media));
    }

    /** A video arrives behind its preview picture's address, and the file read says it's a video, so it plays as one. */
    @Test public void anEncryptedChatsVideoIsKeptAsAVideo() throws Exception {
        byte[] movie = mp4("soun", "vide");
        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        TamServer.files.put(FILE_TOKEN, movie);
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.VIDEO),
            MessageLogAttachment.keepNow(THREAD, ID, MessageLogAttachment.found(encryptedMessage())));
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertEquals(MessageLogAttachment.VIDEO, kept.mediaType);
        assertArrayEquals(movie, MessageLogMedia.open(Settings.appContext, kept.media));
    }

    /** When the file itself can't be had, the address as it came still answers with the preview, and that's kept. */
    @Test public void thePreviewIsKeptWhenTheFileItselfCantBeHad() throws Exception {
        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        MessageLog.storeNow(null, THREAD, ID);
        assertEquals(nameOf(MessageLogAttachment.PHOTO),
            MessageLogAttachment.keepNow(THREAD, ID, MessageLogAttachment.found(encryptedMessage())));
        assertEquals(List.of(fileItselfAddress(), inAppAddress()), TamServer.opened);
        assertArrayEquals(PREVIEW_JPEG, MessageLogMedia.open(Settings.appContext, MessageLog.entries().get(0).media));
    }

    /** A video in an encrypted chat is kept on the video switch alone, and a photo there waits on the photo switch. */
    @Test public void anEncryptedChatsMediaWaitsOnItsOwnSwitch() throws Exception {
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_PHOTOS, false).commit();
        TamServer.files.put(FILE_TOKEN, FULL_JPEG);
        MessageLog.storeNow(null, THREAD, ID);
        MessageLogAttachment.Found found = MessageLogAttachment.found(encryptedMessage());
        assertNotNull(found);
        assertEquals("", MessageLogAttachment.keepNow(THREAD, ID, found));
        TamServer.files.put(FILE_TOKEN, mp4("vide"));
        assertEquals(nameOf(MessageLogAttachment.VIDEO), MessageLogAttachment.keepNow(THREAD, ID, found));
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_VIDEOS, false).commit();
        assertNull(MessageLogAttachment.found(encryptedMessage()));
    }

    /** Pictures, videos and voice by their opening bytes, and anything else not kept at all. */
    @Test public void theFileSaysWhatItIs() {
        assertEquals(MessageLogAttachment.PHOTO, MessageLogAttachment.kindOf(FULL_JPEG));
        assertEquals(MessageLogAttachment.PHOTO, MessageLogAttachment.kindOf(bytesOf(0x89, 'P', 'N', 'G', 0x0D, 0x0A)));
        assertEquals(MessageLogAttachment.PHOTO, MessageLogAttachment.kindOf(bytesOf('G', 'I', 'F', '8', '9', 'a')));
        assertEquals(MessageLogAttachment.PHOTO,
            MessageLogAttachment.kindOf(bytesOf('R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P')));
        assertEquals(MessageLogAttachment.PHOTO,
            MessageLogAttachment.kindOf(bytesOf(0, 0, 0, 24, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c')));
        assertEquals(MessageLogAttachment.VIDEO, MessageLogAttachment.kindOf(mp4("vide", "soun")));
        assertEquals(MessageLogAttachment.VIDEO, MessageLogAttachment.kindOf(mp4()));
        assertEquals(MessageLogAttachment.AUDIO, MessageLogAttachment.kindOf(mp4("soun")));
        assertEquals(MessageLogAttachment.VIDEO, MessageLogAttachment.kindOf(bytesOf(0x1A, 0x45, 0xDF, 0xA3, 0x9F)));
        assertEquals(MessageLogAttachment.AUDIO, MessageLogAttachment.kindOf(bytesOf('O', 'g', 'g', 'S', 0)));
        // An audio file sent as a voice message is whatever format it was.
        assertEquals(MessageLogAttachment.AUDIO, MessageLogAttachment.kindOf(SONG));
        for (int frame : new int[] {0xFB, 0xFA, 0xF3, 0xF2, 0xE3, 0xF1, 0xF9}) {
            assertEquals(MessageLogAttachment.AUDIO, MessageLogAttachment.kindOf(bytesOf(0xFF, frame, 0x90, 0x64)));
        }
        assertEquals(MessageLogAttachment.AUDIO, MessageLogAttachment.kindOf(bytesOf('f', 'L', 'a', 'C', 0)));
        assertEquals(MessageLogAttachment.AUDIO, MessageLogAttachment.kindOf(bytesOf('#', '!', 'A', 'M', 'R', '\n')));
        assertEquals(MessageLogAttachment.AUDIO,
            MessageLogAttachment.kindOf(bytesOf('R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'A', 'V', 'E')));
        for (int other : new int[] {0xFE, 0xFF, 0xD9, 0x00}) assertNull(MessageLogAttachment.kindOf(bytesOf(0xFF, other, 0, 0)));
        assertNull(MessageLogAttachment.kindOf("just some text".getBytes(StandardCharsets.UTF_8)));
        assertNull(MessageLogAttachment.kindOf(new byte[0]));
    }

    /** A row the way Messenger's attachment lookup hands one over: the message's id, the pk and both tokens, and a time. */
    static final class LookupRow {
        final String messageId;
        final Long time = 1_700_000_000_000L;
        final String pk = PK;
        final String preview = PREVIEW_TOKEN;
        final String file = FILE_TOKEN;

        LookupRow(String messageId) {
            this.messageId = messageId;
        }
    }

    /** The address Messenger's lookup builds from a row: the same in-app address its translator builds for a picture. */
    private static Uri lookedUpAddress() {
        return Uri.parse(inAppAddress());
    }

    /**
     * #239 and #70: most accounts get an encrypted chat's notification through Messenger's open sync, whose message holds
     * its words alone ("Sent a photo") and nothing to fetch. Messenger looks the message's media up right after, and the
     * address it builds from that row is kept for the entry the row names, which becomes the photo it was, at full size.
     * A row naming another message changes nothing.
     */
    @Test public void anEncryptedPhotoLookedUpAfterItsMessageIsKeptWithIt() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        TamServer.files.put(FILE_TOKEN, FULL_JPEG);
        Settings.incomingMessageId(ID);
        Settings.recordReceivedMessage("Sent a photo", THREAD);
        MessageLog.drain();
        assertTrue(MessageLog.entries().get(0).media.isEmpty());
        Settings.encryptedMediaLookedUp(new LookupRow("mid.other"), lookedUpAddress());
        assertEquals(List.of(), TamServer.opened);
        Settings.encryptedMediaLookedUp(new LookupRow(ID), lookedUpAddress());
        List<MessageLog.Entry> entries = MessageLog.entries();
        assertEquals(1, entries.size());
        MessageLog.Entry kept = entries.get(0);
        assertTrue(kept.attachment);
        assertEquals("Sent a photo", kept.text);
        assertEquals("", kept.mediaType);
        assertEquals(nameOf(MessageLogAttachment.PHOTO), kept.media);
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, kept.media));
        assertEquals(List.of(fileItselfAddress()), TamServer.opened);
        assertEquals(List.of(), asked);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** The lookup's address on an account moved to Messenger's newer media store starts msys://, and is kept all the same. */
    @Test public void anEncryptedVideoLookedUpAtItsMsysAddressIsKept() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        byte[] movie = mp4("soun", "vide");
        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        TamServer.files.put(FILE_TOKEN, movie);
        Settings.incomingMessageId(ID);
        Settings.recordReceivedMessage("Sent a video", THREAD);
        MessageLog.drain();
        Settings.encryptedMediaLookedUp(new LookupRow(ID), Uri.parse(msysAddress()));
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertTrue(kept.attachment);
        assertEquals(MessageLogAttachment.VIDEO, kept.mediaType);
        assertArrayEquals(movie, MessageLogMedia.open(Settings.appContext, kept.media));
        assertEquals(List.of(fileItselfAddress()), TamServer.opened);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** The lookup can finish before the message is logged, and then its address waits for it. A video plays as one. */
    @Test public void anEncryptedVideoLookedUpBeforeItsMessageWaitsForIt() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        byte[] movie = mp4("soun", "vide");
        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        TamServer.files.put(FILE_TOKEN, movie);
        Settings.encryptedMediaLookedUp(new LookupRow(ID), lookedUpAddress());
        assertEquals(List.of(), TamServer.opened);
        Settings.incomingMessageId(ID);
        Settings.recordReceivedMessage("Sent a video", THREAD);
        MessageLog.drain();
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertTrue(kept.attachment);
        assertEquals("Sent a video", kept.text);
        assertEquals(MessageLogAttachment.VIDEO, kept.mediaType);
        assertArrayEquals(movie, MessageLogMedia.open(Settings.appContext, kept.media));
        // Taken once: the same message logged again finds nothing waiting.
        assertNull(MessageLogAttachment.takeLookedUp(ID));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * A looked-up file's kind is only known once it's read, so with Keep voice messages the only switch on, an encrypted
     * chat's voice clip is still read from its looked-up address and kept as voice.
     */
    @Test public void anEncryptedVoiceClipLookedUpIsKeptWithOnlyVoiceOn() throws Exception {
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_PHOTOS, false).putBoolean(MessageLog.KEEP_VIDEOS, false).commit();
        MessageLogAttachment.fetchOn = Runnable::run;
        byte[] voice = mp4("soun");
        TamServer.files.put(FILE_TOKEN, voice);
        Settings.incomingMessageId(ID);
        Settings.recordReceivedMessage("Sent an audio message", THREAD);
        MessageLog.drain();
        Settings.encryptedMediaLookedUp(new LookupRow(ID), lookedUpAddress());
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertTrue(kept.attachment);
        assertEquals(MessageLogAttachment.AUDIO, kept.mediaType);
        assertArrayEquals(voice, MessageLogMedia.open(Settings.appContext, kept.media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * #70: Messenger queues an encrypted chat's attachment lookup before the message is in its store, and holds it until
     * it's next in use. With media kept the log runs the task a few times over the next half minute, never right as it's
     * queued; with nothing kept, or the log off, it's left to Messenger's queue.
     */
    @Test public void aQueuedLookupRunsAFewTimesSoonAfterWhileMediaIsKept() {
        List<Runnable> waiting = new java.util.ArrayList<>();
        List<Long> after = new java.util.ArrayList<>();
        MessageLogAttachment.lookUpAfter = (task, delayMs) -> {
            waiting.add(task);
            after.add(delayMs);
        };
        int[] runs = new int[1];
        Runnable lookup = () -> runs[0]++;
        Settings.encryptedMediaPrefetchQueued(lookup);
        assertEquals(List.of(2_000L, 8_000L, 30_000L), after);
        assertEquals(0, runs[0]);
        for (Runnable run : waiting) run.run();
        assertEquals(3, runs[0]);
        waiting.clear();
        after.clear();
        // Voice alone is enough, since a looked-up file's kind is only known once it's read.
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_PHOTOS, false).putBoolean(MessageLog.KEEP_VIDEOS, false).commit();
        Settings.encryptedMediaPrefetchQueued(lookup);
        assertEquals(3, waiting.size());
        waiting.clear();
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_VOICE, false).commit();
        Settings.encryptedMediaPrefetchQueued(lookup);
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_PHOTOS, true).putBoolean(MessageLog.KEY, false).commit();
        Settings.encryptedMediaPrefetchQueued(lookup);
        Settings.preferences.edit().putBoolean(MessageLog.KEY, true).commit();
        Settings.encryptedMediaPrefetchQueued("not a task");
        Settings.encryptedMediaPrefetchQueued(null);
        assertEquals(List.of(), waiting);
        assertEquals(3, runs[0]);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * #70 on a phone: the lookup that finds nothing because it ran too early leaves the entry waiting, and a later run that
     * finds the row pairs it by its time. A run after that one finds the same row and keeps nothing twice.
     */
    @Test public void aLaterRunOfAQueuedLookupStillKeepsTheMedia() throws Exception {
        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        TamServer.files.put(FILE_TOKEN, FULL_JPEG);
        List<Runnable> fetches = new java.util.ArrayList<>();
        MessageLogAttachment.fetchOn = fetches::add;
        List<Runnable> waiting = new java.util.ArrayList<>();
        MessageLogAttachment.lookUpAfter = (task, delayMs) -> waiting.add(task);
        int[] runs = new int[1];
        // Messenger's lookup: nothing in its store on the first run, then the message's row on each run after.
        Settings.encryptedMediaPrefetchQueued((Runnable) () -> {
            if (runs[0]++ > 0) Settings.encryptedMediaLookedUp(new StoreRow("410775001", SENT + 300L), lookedUpAddress());
        });
        waiting.get(0).run();
        Settings.incomingMessageId(PHONE_ID);
        Settings.incomingMessageMedia(Message.at(SENT));
        Settings.recordReceivedMessage("Sent a photo", THREAD);
        MessageLog.drain();
        assertTrue(MessageLog.entries().get(0).media.isEmpty());
        assertTrue(fetches.isEmpty());
        waiting.get(1).run();
        waiting.get(2).run();
        assertEquals(3, runs[0]);
        assertEquals(1, fetches.size());
        fetches.remove(0).run();
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertTrue(kept.attachment);
        assertEquals(MessageLogAttachment.name(THREAD, PHONE_ID, MessageLogAttachment.PHOTO), kept.media);
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, kept.media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A lookup that throws is reported privately and goes no further, and the next one still runs. */
    @Test public void aQueuedLookupThatFailsIsReportedPrivately() {
        MessageLogAttachment.lookUpAfter = (task, delayMs) -> task.run();
        int[] tries = new int[1];
        Settings.encryptedMediaPrefetchQueued((Runnable) () -> {
            tries[0]++;
            throw new IllegalStateException("closed");
        });
        assertEquals(3, tries[0]);
        assertTrue(Settings.hookErrors.containsKey(MessageLog.KEY));
        int[] runs = new int[1];
        Settings.encryptedMediaPrefetchQueued((Runnable) () -> runs[0]++);
        assertEquals(3, runs[0]);
    }

    /**
     * Only an address Messenger serves from inside the app or a signed https one is taken, and only while a photo, video
     * or voice switch is on. A fetch that didn't come from a lookup still leaves an entry with words of its own as it was.
     */
    @Test public void aLookupTakesOnlyInAppOrHttpsMediaOnItsSwitches() throws Exception {
        List<Runnable> fetches = new java.util.ArrayList<>();
        MessageLogAttachment.fetchOn = fetches::add;
        Settings.incomingMessageId(ID);
        Settings.recordReceivedMessage("Sent a photo", THREAD);
        MessageLog.drain();
        Settings.encryptedMediaLookedUp(new LookupRow(ID), Uri.parse("http://cdn.example.com/p.jpg"));
        Settings.encryptedMediaLookedUp(new LookupRow(ID), null);
        Settings.encryptedMediaLookedUp(null, lookedUpAddress());
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_PHOTOS, false).putBoolean(MessageLog.KEEP_VIDEOS, false)
            .putBoolean(MessageLog.KEEP_VOICE, false).commit();
        Settings.encryptedMediaLookedUp(new LookupRow(ID), lookedUpAddress());
        assertEquals(List.of(), fetches);
        assertNull(MessageLogAttachment.takeLookedUp(ID));
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_PHOTOS, true).commit();
        TamServer.files.put(FILE_TOKEN, FULL_JPEG);
        MessageLogAttachment.keepNow(THREAD, ID, MessageLogAttachment.found(encryptedMessage()));
        MessageLog.Entry entry = MessageLog.entries().get(0);
        assertFalse(entry.attachment);
        assertTrue(entry.media.isEmpty());
        // With the switch back on, the message that was waiting all along takes the next lookup.
        Settings.encryptedMediaLookedUp(new LookupRow(ID), lookedUpAddress());
        assertEquals(1, fetches.size());
        fetches.get(0).run();
        assertEquals(nameOf(MessageLogAttachment.PHOTO), MessageLog.entries().get(0).media);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Lookups whose message never logs are capped, the oldest let go first, and so are messages that never get one. */
    @Test public void lookedUpAddressesAndWaitingMessagesAreCapped() {
        List<Runnable> fetches = new java.util.ArrayList<>();
        MessageLogAttachment.fetchOn = fetches::add;
        for (int i = 0; i <= MessageLogAttachment.MAX_HELD; i++) {
            Settings.encryptedMediaLookedUp(new LookupRow("mid." + i), lookedUpAddress());
        }
        assertNull(MessageLogAttachment.takeLookedUp("mid.0"));
        assertNotNull(MessageLogAttachment.takeLookedUp("mid.1"));
        assertNotNull(MessageLogAttachment.takeLookedUp("mid." + MessageLogAttachment.MAX_HELD));
        MessageLogAttachment.forgetHeld();
        for (int i = 0; i <= MessageLogAttachment.MAX_HELD; i++) MessageLogAttachment.waitFor(THREAD, "mid." + i);
        Settings.encryptedMediaLookedUp(new LookupRow("mid.0"), lookedUpAddress());
        assertEquals(0, fetches.size());
        Settings.encryptedMediaLookedUp(new LookupRow("mid.1"), lookedUpAddress());
        assertEquals(1, fetches.size());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A message id the way a phone's encrypted chat has it, and the time it was sent. */
    private static final String PHONE_ID = "7532830352038041529";
    private static final long SENT = 1_764_400_000_000L;

    /**
     * A row the way a phone's lookup hands one over (#239): its ids are Messenger's own store's, never the message's, and
     * its message's time sits among its sizes and lengths.
     */
    static final class StoreRow {
        final String pk;
        final String preview;
        final String file;
        String type = "image/jpeg";
        /** Where Messenger put the file once it had it, which a later lookup of the same row carries. */
        final String path;
        final Long size = 52_000L;
        final Long length = 4_000L;
        final Long time;

        StoreRow(String pk, long time) {
            this(pk, time, PREVIEW_TOKEN, FILE_TOKEN, null);
        }

        StoreRow(String pk, long time, String preview, String file, String path) {
            this.pk = pk;
            this.preview = preview;
            this.file = file;
            this.path = path;
            this.time = time;
        }

        /** The same row for a file of [type]. */
        StoreRow of(String type) {
            this.type = type;
            return this;
        }

        /** The in-app address Messenger builds from this row. */
        Uri address() {
            return Uri.parse("content://" + Settings.appContext.getPackageName() + ".tam-attachment/" + pk + "/" + preview
                + "/" + file + "?" + QUERY);
        }
    }

    /** The entry of message [id], read back off the file. */
    private static MessageLog.Entry entryOf(String id) {
        for (MessageLog.Entry entry : MessageLog.entries()) if (id.equals(entry.id)) return entry;
        throw new AssertionError("no entry for " + id);
    }

    /** The message of an encrypted chat's push as 588 hands it over: words, a time, and the picture's in-app address. */
    private static Message pushedPhoto(StoreRow row) {
        String address = row.address().toString();
        Message message = Message.at(row.time);
        message.A1D.add(Attachment.image(ImageData.of(AttachmentImageMap.of(new ImageUrl(0, 0, address)),
            AttachmentImageMap.of(new ImageUrl(0, 0, address)))));
        return message;
    }

    private static void receive(String id, Message message) {
        Settings.incomingMessageId(id);
        Settings.incomingMessageMedia(message);
        Settings.recordReceivedMessage("Sent a photo", THREAD);
        MessageLog.drain();
    }

    /**
     * The order a phone's log showed for a photo that came out as its words alone: Messenger looks the row up, the push
     * hands the message over with the same address on it, the sync hands it over again with words only, and the row comes
     * back with a text changed. The photo is the message's own every time, whichever of those come and in what order.
     */
    @Test public void aPhotoWhoseAddressIsAlsoOnItsMessageIsKeptWithIt() throws Exception {
        StoreRow row = new StoreRow("410775001", SENT, "preview-1", "file-1", null);
        StoreRow again = new StoreRow("410775001", SENT, "preview-1", "file-1", "/data/media/file-1.jpg");
        Runnable look = () -> Settings.encryptedMediaLookedUp(row, row.address());
        Runnable lookAgain = () -> Settings.encryptedMediaLookedUp(again, again.address());
        Runnable push = () -> receive(PHONE_ID, pushedPhoto(row));
        Runnable sync = () -> receive(PHONE_ID, Message.at(SENT));
        MessageLogAttachment.fetchOn = Runnable::run;
        TamServer.files.put("file-1", FULL_JPEG);
        Map<String, List<Runnable>> orders = new LinkedHashMap<>();
        orders.put("as the phone had it", List.of(look, push, sync, lookAgain));
        orders.put("the push alone", List.of(look, push));
        orders.put("the push before the lookup", List.of(push, look));
        orders.put("the push, then the changed row alone", List.of(push, lookAgain));
        orders.put("the sync before the push", List.of(look, sync, push, lookAgain));
        orders.put("the sync alone", List.of(sync, look, lookAgain));
        for (Map.Entry<String, List<Runnable>> order : orders.entrySet()) {
            MessageLogAttachment.forgetHeld();
            assertTrue(MessageLog.clear());
            MessageLog.forgetCaptures();
            for (Runnable step : order.getValue()) step.run();
            assertEquals(order.getKey(), 1, MessageLog.entries().size());
            MessageLog.Entry kept = entryOf(PHONE_ID);
            assertTrue(order.getKey(), kept.attachment);
            assertEquals(order.getKey(), MessageLogAttachment.name(THREAD, PHONE_ID, MessageLogAttachment.PHOTO), kept.media);
            assertArrayEquals(order.getKey(), FULL_JPEG, MessageLogMedia.open(Settings.appContext, kept.media));
        }
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * Two photos sent together reach the phone as two messages a few seconds apart, sent a second apart. Messenger hands
     * the first photo's row over again once it has the file, with its path on it, and that's still the first photo:
     * each message ends up with its own, whether the second message came before the repeat or after it, and with the
     * address on the pushed message or not.
     */
    @Test public void twoPhotosSentTogetherEachGoWithTheirOwnMessage() throws Exception {
        String nextId = "7532830352038041530";
        byte[] other = Arrays.copyOf(FULL_JPEG, FULL_JPEG.length + 7);
        TamServer.files.put("file-1", FULL_JPEG);
        TamServer.files.put("file-2", other);
        MessageLogAttachment.fetchOn = Runnable::run;
        StoreRow first = new StoreRow("410775001", SENT, "preview-1", "file-1", null);
        StoreRow again = new StoreRow("410775001", SENT, "preview-1", "file-1", "/data/media/file-1.jpg");
        StoreRow second = new StoreRow("410775002", SENT + 1_000L, "preview-2", "file-2", null);
        for (boolean nextFirst : new boolean[] {false, true}) for (boolean pushed : new boolean[] {false, true}) {
            String order = "the repeat " + (nextFirst ? "after" : "before") + " the next message" + (pushed ? ", pushed" : "");
            MessageLogAttachment.forgetHeld();
            assertTrue(MessageLog.clear());
            MessageLog.forgetCaptures();
            if (pushed) receive(PHONE_ID, pushedPhoto(first));
            receive(PHONE_ID, Message.at(SENT));
            Settings.encryptedMediaLookedUp(first, first.address());
            if (!nextFirst) Settings.encryptedMediaLookedUp(again, again.address());
            if (pushed) receive(nextId, pushedPhoto(second));
            receive(nextId, Message.at(SENT + 1_000L));
            if (nextFirst) Settings.encryptedMediaLookedUp(again, again.address());
            assertTrue(order, entryOf(nextId).media.isEmpty());
            Settings.encryptedMediaLookedUp(second, second.address());
            assertArrayEquals(order, FULL_JPEG, MessageLogMedia.open(Settings.appContext, entryOf(PHONE_ID).media));
            assertArrayEquals(order, other, MessageLogMedia.open(Settings.appContext, entryOf(nextId).media));
        }
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A first try that read nothing doesn't end it: the changed row goes back to the message and is read again. */
    @Test public void aRowLookedUpAgainGivesItsMessageAnotherTry() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        StoreRow row = new StoreRow("410775001", SENT, "preview-1", "file-1", null);
        StoreRow again = new StoreRow("410775001", SENT, "preview-1", "file-1", "/data/media/file-1.jpg");
        receive(PHONE_ID, Message.at(SENT));
        Settings.encryptedMediaLookedUp(row, row.address());
        assertTrue(entryOf(PHONE_ID).media.isEmpty());
        TamServer.files.put("file-1", FULL_JPEG);
        Settings.encryptedMediaLookedUp(again, again.address());
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, entryOf(PHONE_ID).media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** The same media written the msys:// way or with other tokens after it is still the same media. */
    @Test public void mediaIsKnownByItsAddressWithoutItsQuery() {
        String content = "content://com.facebook.orca.tam-attachment/1/p/f";
        assertEquals(content, MessageLogAttachment.mediaKey(content + "?" + QUERY));
        assertEquals(content, MessageLogAttachment.mediaKey("msys://com.facebook.orca.tam-attachment/1/p/f?x=1"));
        assertEquals(content, MessageLogAttachment.mediaKey(content));
        assertEquals("https://cdn.example.com/p.jpg", MessageLogAttachment.mediaKey("https://cdn.example.com/p.jpg?oh=1#top"));
        // Media inside the app goes by its own token, whether its row had a preview yet or not.
        StoreRow row = new StoreRow("410775001", SENT, "preview-1", "file-1", null);
        String own = "content://" + Settings.appContext.getPackageName() + ".tam-attachment/410775001/file-1";
        assertEquals(own, MessageLogAttachment.mediaKey(row.address().toString()));
        assertEquals(own, MessageLogAttachment.mediaKey(own));
    }

    /** MP3 the way an audio file sent as a voice message comes, its tags first. */
    private static final byte[] SONG = bytesOf('I', 'D', '3', 4, 0, 0, 0, 0, 0, 0, 0xFF, 0xFB, 0x90, 0x64);

    /**
     * A voice message has no preview picture, and Messenger builds no address for a row without one. The log finds the
     * clip by the row's number and the file's own token, for an encrypted chat's message that came with its words alone.
     */
    @Test public void aVoiceMessageWithNoAddressIsFoundByItsFilesOwnToken() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_PHOTOS, false).putBoolean(MessageLog.KEEP_VIDEOS, false).commit();
        TamServer.files.put("voice-1", SONG);
        StoreRow row = new StoreRow("410775001", SENT, null, "voice-1", null).of("audio/mpeg");
        receive(PHONE_ID, Message.at(SENT));
        // A build whose hook hands over no token leaves it as it was.
        Settings.encryptedMediaLookedUp(row, null);
        Settings.encryptedMediaLookedUp(row, null, row.pk, null);
        Settings.encryptedMediaLookedUp(row, null, "not a number", row.file);
        assertEquals(List.of(), TamServer.opened);
        Settings.encryptedMediaLookedUp(row, null, row.pk, row.file);
        assertEquals(List.of("content://" + Settings.appContext.getPackageName() + ".tam-attachment/410775001/voice-1"), TamServer.opened);
        MessageLog.Entry kept = entryOf(PHONE_ID);
        assertTrue(kept.attachment);
        assertEquals(MessageLogAttachment.AUDIO, kept.mediaType);
        assertArrayEquals(SONG, MessageLogMedia.open(Settings.appContext, kept.media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A document has a token too, and a clip whose switch is off: neither is asked for. */
    @Test public void aRowWithNoAddressIsOnlyAskedForWhenItsFileWouldBeKept() {
        MessageLogAttachment.fetchOn = Runnable::run;
        receive(PHONE_ID, Message.at(SENT));
        StoreRow document = new StoreRow("410775001", SENT, null, "file-1", null).of("application/pdf");
        Settings.encryptedMediaLookedUp(document, null, document.pk, document.file);
        Settings.preferences.edit().putBoolean(MessageLog.KEEP_VOICE, false).commit();
        StoreRow voice = new StoreRow("410775002", SENT, null, "voice-1", null).of("audio/mp4");
        Settings.encryptedMediaLookedUp(voice, null, voice.pk, voice.file);
        assertEquals(List.of(), TamServer.opened);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * A video's preview picture is on the phone well before the video is. The log waits for the video rather than keep the
     * picture as all there was of it.
     */
    @Test public void aVideoThatIsntDownloadedYetIsWaitedForNotItsPreview() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        byte[] movie = mp4("soun", "vide");
        TamServer.files.put("preview-1", PREVIEW_JPEG);
        StoreRow row = new StoreRow("410775001", SENT, "preview-1", "file-1", null).of("video/mp4");
        receive(PHONE_ID, Message.at(SENT));
        Settings.encryptedMediaLookedUp(row, row.address(), row.pk, row.file);
        assertTrue(entryOf(PHONE_ID).media.isEmpty());
        tries.remove(0).run();
        assertTrue(entryOf(PHONE_ID).media.isEmpty());
        TamServer.files.put("file-1", movie);
        tries.remove(0).run();
        assertEquals(List.of(), tries);
        MessageLog.Entry kept = entryOf(PHONE_ID);
        assertEquals(MessageLogAttachment.VIDEO, kept.mediaType);
        assertArrayEquals(movie, MessageLogMedia.open(Settings.appContext, kept.media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A video unsent before it's downloaded never comes. Its preview picture, held from the first try, is kept instead. */
    @Test public void aVideoThatNeverComesLeavesItsPreview() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        TamServer.files.put("preview-1", PREVIEW_JPEG);
        StoreRow row = new StoreRow("410775001", SENT, "preview-1", "file-1", null).of("video/mp4");
        receive(PHONE_ID, Message.at(SENT));
        Settings.encryptedMediaLookedUp(row, row.address(), row.pk, row.file);
        TamServer.files.clear();
        int ran = 0;
        while (!tries.isEmpty() && ran++ < 50) tries.remove(0).run();
        // A video can take Messenger a while to download, so it's asked for over a longer time.
        assertEquals(MessageLogAttachment.VIDEO_TRY_AGAIN_MS.length, ran);
        assertTrue(java.util.Arrays.stream(MessageLogAttachment.VIDEO_TRY_AGAIN_MS).sum() > 20 * 60_000L);
        MessageLog.Entry kept = entryOf(PHONE_ID);
        assertEquals(MessageLogAttachment.PHOTO, kept.mediaType);
        assertArrayEquals(PREVIEW_JPEG, MessageLogMedia.open(Settings.appContext, kept.media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * The push's copy of a message is the one that waits for the file, and the lookup's copy leaves it to that. The entry
     * has words of its own, which only a looked-up file goes with, and it still takes the file when it comes.
     */
    @Test public void aFileThePushWaitedForGoesWithAnEntryTheLookupNamed() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        StoreRow row = new StoreRow("410775001", SENT, "preview-1", "file-1", null);
        Settings.encryptedMediaLookedUp(row, row.address(), row.pk, row.file);
        receive(PHONE_ID, pushedPhoto(row));
        receive(PHONE_ID, Message.at(SENT));
        assertEquals(1, tries.size());
        TamServer.files.put("file-1", FULL_JPEG);
        tries.remove(0).run();
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, entryOf(PHONE_ID).media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * #239 on a phone: the row Messenger looks up after an encrypted photo's notification names its store's ids, never the
     * message's, so the photo goes to the entry whose message was sent at the row's time. A row from a minute later is
     * another photo and changes nothing.
     */
    @Test public void anEncryptedPhotoLookedUpAfterItsMessageIsPairedByItsTime() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        TamServer.files.put(FILE_TOKEN, FULL_JPEG);
        Settings.incomingMessageId(PHONE_ID);
        Settings.incomingMessageMedia(Message.at(SENT));
        Settings.recordReceivedMessage("Sent a photo", THREAD);
        MessageLog.drain();
        assertTrue(MessageLog.entries().get(0).media.isEmpty());
        Settings.encryptedMediaLookedUp(new StoreRow("410775002", SENT + 60_000L), lookedUpAddress());
        assertEquals(List.of(), TamServer.opened);
        Settings.encryptedMediaLookedUp(new StoreRow("410775001", SENT + 300L), lookedUpAddress());
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertTrue(kept.attachment);
        assertEquals("Sent a photo", kept.text);
        assertEquals(MessageLogAttachment.name(THREAD, PHONE_ID, MessageLogAttachment.PHOTO), kept.media);
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, kept.media));
        assertEquals(List.of(fileItselfAddress()), TamServer.opened);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * A group chat that isn't end-to-end encrypted on the account gets its notification from the open sync too, words
     * only, and Messenger's lookup gives the photo's address on its server rather than inside the app. That address is
     * downloaded and the photo goes with the message sent at the row's time, the same as an in-app one.
     */
    @Test public void aGroupPhotoLookedUpAtItsServerAddressIsDownloadedAndKept() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        MessageLogAttachment.download = address -> {
            asked.add(address);
            return FULL_JPEG;
        };
        Settings.incomingMessageId(PHONE_ID);
        Settings.incomingMessageMedia(Message.at(SENT));
        Settings.recordReceivedMessage("Sent a photo", THREAD);
        MessageLog.drain();
        assertTrue(MessageLog.entries().get(0).media.isEmpty());
        Settings.encryptedMediaLookedUp(new StoreRow("410775001", SENT + 300L), Uri.parse(BIG));
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertTrue(kept.attachment);
        assertEquals("Sent a photo", kept.text);
        assertEquals(MessageLogAttachment.name(THREAD, PHONE_ID, MessageLogAttachment.PHOTO), kept.media);
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, kept.media));
        assertEquals(List.of(BIG), asked);
        assertEquals(List.of(), TamServer.opened);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A server's address that doesn't answer yet is asked again later, like in-app media that isn't there yet. */
    @Test public void aGroupPhotoWhoseServerDoesntAnswerYetIsKeptOnALaterTry() throws Exception {
        byte[][] answer = {null};
        MessageLogAttachment.download = address -> {
            asked.add(address);
            return answer[0];
        };
        MessageLogAttachment.Found found = new MessageLogAttachment.Found(new String[] {BIG}, null, true);
        MessageLog.storeNow("Sent a photo", THREAD, ID);
        assertEquals("", MessageLogAttachment.keepNow(THREAD, ID, found));
        assertEquals(1, tries.size());
        answer[0] = FULL_JPEG;
        tries.remove(0).run();
        assertEquals(List.of(), tries);
        assertEquals(List.of(BIG, BIG), asked);
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertTrue(kept.attachment);
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, kept.media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** The lookup can come first, and then its address waits for the message sent at its time. A video plays as one. */
    @Test public void anEncryptedVideoLookedUpBeforeItsMessageIsPairedByItsTime() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        byte[] movie = mp4("soun", "vide");
        TamServer.files.put(PREVIEW_TOKEN, PREVIEW_JPEG);
        TamServer.files.put(FILE_TOKEN, movie);
        Settings.encryptedMediaLookedUp(new StoreRow("410775001", SENT), Uri.parse(msysAddress()));
        assertEquals(List.of(), TamServer.opened);
        Settings.incomingMessageId(PHONE_ID);
        Settings.incomingMessageMedia(Message.at(SENT + 1_500L));
        Settings.recordReceivedMessage("Sent a video", THREAD);
        MessageLog.drain();
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertTrue(kept.attachment);
        assertEquals(MessageLogAttachment.VIDEO, kept.mediaType);
        assertArrayEquals(movie, MessageLogMedia.open(Settings.appContext, kept.media));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /**
     * Messenger looks a row up again each time it draws the notification. Once its photo went with its message, the
     * repeat doesn't wait around for the next photo a second later, which takes its own row. A message with no time to
     * compare never takes a row by time.
     */
    @Test public void aRowLookedUpAgainAfterItsPhotoWasKeptIsNotHeldForTheNext() {
        List<Runnable> fetches = new java.util.ArrayList<>();
        MessageLogAttachment.fetchOn = fetches::add;
        Settings.incomingMessageId(PHONE_ID);
        Settings.incomingMessageMedia(Message.at(SENT));
        Settings.recordReceivedMessage("Sent a photo", THREAD);
        Settings.encryptedMediaLookedUp(new StoreRow("410775001", SENT), lookedUpAddress());
        assertEquals(1, fetches.size());
        Settings.encryptedMediaLookedUp(new StoreRow("410775001", SENT), lookedUpAddress());
        Settings.incomingMessageId("7532830352038041530");
        Settings.incomingMessageMedia(Message.at(SENT + 1_000L));
        Settings.recordReceivedMessage("Sent a photo", THREAD);
        assertEquals(1, fetches.size());
        StoreRow next = new StoreRow("410775009", SENT + 1_000L, "preview-9", "file-9", null);
        Settings.encryptedMediaLookedUp(next, next.address());
        assertEquals(2, fetches.size());
        Settings.incomingMessageId("7532830352038041531");
        Settings.recordReceivedMessage("Sent a photo", THREAD);
        StoreRow timeless = new StoreRow("410775010", SENT + 1_000L, "preview-10", "file-10", null);
        Settings.encryptedMediaLookedUp(timeless, timeless.address());
        assertEquals(2, fetches.size());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A film of [size] bytes with its tracks listed at the very end, where a phone's camera puts them. */
    private static byte[] film(int size, String... handlers) {
        byte[] tracks = mp4(handlers);
        byte[] film = new byte[size];
        new java.util.Random(size).nextBytes(film);
        // Nothing in the picture reads as a track.
        for (int i = 0; i < size; i++) if (film[i] == 'h') film[i] = 'i';
        System.arraycopy(tracks, 0, film, 0, 16);
        System.arraycopy(tracks, 16, film, size - (tracks.length - 16), tracks.length - 16);
        return film;
    }

    /** What the player reads for [entry], from its first byte to its last, in reads of an odd size. */
    private static byte[] played(MessageLog.Entry entry) throws Exception {
        try (android.media.MediaDataSource source = MessageLogMedia.source(Settings.appContext, entry.media)) {
            byte[] all = new byte[(int) source.getSize()];
            int at = 0;
            while (at < all.length) at += source.readAt(at, all, at, Math.min(70_001, all.length - at));
            assertEquals(-1, source.readAt(all.length, new byte[1], 0, 1));
            return all;
        }
    }

    private static void assertNothingOnItsWay() {
        String[] left = new File(Settings.appContext.getFilesDir(), MessageLogMedia.INCOMING).list();
        assertEquals(0, left == null ? 0 : left.length);
    }

    private static final int BIG_FILM = 20 * 1024 * 1024 + 13;

    /**
     * A video too big to hold in memory goes into the log a part at a time, on a thread of its own: a photo that comes in
     * while it's on its way is kept without waiting for it. The player reads it back the same way.
     */
    @Test public void aVideoTooBigToHoldIsCarriedInAPartAtATime() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        List<Runnable> carried = new java.util.ArrayList<>();
        MessageLogAttachment.carryOn = carried::add;
        byte[] movie = film(BIG_FILM, "soun", "vide");
        TamServer.files.put("preview-1", PREVIEW_JPEG);
        TamServer.files.put("file-1", movie);
        TamServer.files.put("file-2", FULL_JPEG);
        StoreRow row = new StoreRow("410775001", SENT, "preview-1", "file-1", null).of("video/mp4");
        receive(PHONE_ID, Message.at(SENT));
        Settings.encryptedMediaLookedUp(row, row.address(), row.pk, row.file);
        assertEquals(1, carried.size());
        assertTrue(entryOf(PHONE_ID).media.isEmpty());

        String nextId = "7532830352038041530";
        StoreRow photo = new StoreRow("410775002", SENT + 60_000L, "preview-2", "file-2", null);
        receive(nextId, Message.at(SENT + 60_000L));
        Settings.encryptedMediaLookedUp(photo, photo.address(), photo.pk, photo.file);
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, entryOf(nextId).media));

        carried.remove(0).run();
        MessageLog.Entry kept = entryOf(PHONE_ID);
        assertEquals(MessageLogAttachment.VIDEO, kept.mediaType);
        assertTrue(kept.attachment);
        assertArrayEquals(movie, played(kept));
        assertArrayEquals(FULL_JPEG, MessageLogMedia.open(Settings.appContext, entryOf(nextId).media));
        assertNothingOnItsWay();
        assertEquals(List.of(), tries);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** One from a server comes in the same way, in a message that carried its address. */
    @Test public void aBigVideoFromAServerIsCarriedInToo() throws Exception {
        byte[] movie = film(BIG_FILM, "vide");
        MessageLogAttachment.download = address -> {
            asked.add(address);
            MessageLogAttachment.MISS.set(MessageLogAttachment.BIG);
            return null;
        };
        MessageLogAttachment.stream = address -> {
            assertEquals(MOVIE, address);
            return new java.io.ByteArrayInputStream(movie);
        };
        MessageLog.storeNow(null, THREAD, ID);
        MessageLogAttachment.keepNow(THREAD, ID, video());
        assertEquals(List.of(MOVIE), asked);
        MessageLog.Entry kept = MessageLog.entries().get(0);
        assertEquals(MessageLogAttachment.VIDEO, kept.mediaType);
        assertArrayEquals(movie, played(kept));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A video past what the log keeps, or past what the phone has room for, leaves its preview picture without more tries. */
    @Test public void aVideoPastWhatsKeptLeavesItsPreviewAtOnce() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        MessageLogAttachment.stream = address -> { throw new AssertionError("nothing this big is opened"); };
        for (boolean full : new boolean[] {false, true}) {
            MessageLogAttachment.forgetHeld();
            assertTrue(MessageLog.clear());
            MessageLog.forgetCaptures();
            // A tenth of what's left, or 32 MB, is the most the log takes of a phone that's nearly full.
            if (full) MessageLogMedia.room = dir -> 200L << 20;
            File huge = File.createTempFile("huge", null, Settings.appContext.getCacheDir());
            try {
                try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(huge, "rw")) {
                    file.setLength(full ? 40L << 20 : MessageLogAttachment.MAX_VIDEO_BYTES + 1L);
                }
                TamServer.files.put("preview-1", PREVIEW_JPEG);
                TamServer.onDisk.put("file-1", huge);
                StoreRow row = new StoreRow("410775001", SENT, "preview-1", "file-1", null).of("video/mp4");
                receive(PHONE_ID, Message.at(SENT));
                Settings.encryptedMediaLookedUp(row, row.address(), row.pk, row.file);
                assertEquals(List.of(), tries);
                MessageLog.Entry kept = entryOf(PHONE_ID);
                assertEquals(MessageLogAttachment.PHOTO, kept.mediaType);
                assertArrayEquals(PREVIEW_JPEG, MessageLogMedia.open(Settings.appContext, kept.media));
                assertTrue(Settings.hookErrors.isEmpty());
            } finally {
                huge.delete();
            }
        }
    }

    /** A file that big that isn't a video, a huge photo or a long song, is never kept, and its preview is when it has one. */
    @Test public void aBigFileThatIsntAVideoLeavesItsPreview() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        byte[] photo = film(9 * 1024 * 1024, "vide");
        System.arraycopy(FULL_JPEG, 0, photo, 0, FULL_JPEG.length);
        byte[] song = film(9 * 1024 * 1024, "soun");
        for (byte[] file : new byte[][] {photo, song}) {
            MessageLogAttachment.forgetHeld();
            assertTrue(MessageLog.clear());
            MessageLog.forgetCaptures();
            TamServer.files.put("preview-1", PREVIEW_JPEG);
            TamServer.files.put("file-1", file);
            StoreRow row = new StoreRow("410775001", SENT, "preview-1", "file-1", null);
            receive(PHONE_ID, Message.at(SENT));
            Settings.encryptedMediaLookedUp(row, row.address(), row.pk, row.file);
            assertEquals(List.of(), tries);
            MessageLog.Entry kept = entryOf(PHONE_ID);
            assertEquals(MessageLogAttachment.PHOTO, kept.mediaType);
            assertArrayEquals(PREVIEW_JPEG, MessageLogMedia.open(Settings.appContext, kept.media));
            assertNothingOnItsWay();
        }
        // A voice message that says it's one isn't even opened.
        MessageLogAttachment.stream = address -> { throw new AssertionError("a voice message this big isn't kept"); };
        TamServer.files.put("voice-1", song);
        StoreRow voice = new StoreRow("410775003", SENT + 60_000L, null, "voice-1", null).of("audio/mp4");
        receive("7532830352038041530", Message.at(SENT + 60_000L));
        Settings.encryptedMediaLookedUp(voice, null, voice.pk, voice.file);
        assertTrue(entryOf("7532830352038041530").media.isEmpty());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Reads [bytes] up to [until], then runs [then], which may throw. */
    private static java.io.InputStream cutAt(byte[] bytes, int until, java.util.concurrent.Callable<?> then) {
        return new java.io.InputStream() {
            private int at;
            private boolean ran;

            @Override public int read() { throw new AssertionError("read a byte at a time"); }

            @Override public int read(byte[] buffer, int offset, int count) throws IOException {
                if (at >= until && !ran) {
                    ran = true;
                    try {
                        then.call();
                    } catch (IOException stopped) {
                        throw stopped;
                    } catch (Exception unexpected) {
                        throw new AssertionError(unexpected);
                    }
                }
                if (at >= bytes.length) return -1;
                int some = Math.min(count, bytes.length - at);
                System.arraycopy(bytes, at, buffer, offset, some);
                at += some;
                return some;
            }
        };
    }

    /** A download that stops part of the way leaves nothing behind, and the video is asked for again a little later. */
    @Test public void aBigVideoThatStopsPartOfTheWayIsAskedForAgain() throws Exception {
        byte[] movie = film(BIG_FILM, "vide");
        MessageLogAttachment.download = address -> {
            MessageLogAttachment.MISS.set(MessageLogAttachment.BIG);
            return null;
        };
        int[] opens = new int[1];
        MessageLogAttachment.stream = address -> opens[0]++ < 2
            ? cutAt(movie, 9 * 1024 * 1024, () -> { throw new IOException("the network went away"); })
            : new java.io.ByteArrayInputStream(movie);
        MessageLog.storeNow(null, THREAD, ID);
        MessageLogAttachment.keepNow(THREAD, ID, video());
        for (int again = 0; again < 2; again++) {
            assertTrue(MessageLog.entries().get(0).media.isEmpty());
            assertNothingOnItsWay();
            assertEquals(1, tries.size());
            assertEquals(Long.valueOf(MessageLogAttachment.VIDEO_TRY_AGAIN_MS[again]), waits.get(again));
            tries.remove(0).run();
        }
        assertEquals(List.of(), tries);
        assertEquals(3, opens[0]);
        assertArrayEquals(movie, played(MessageLog.entries().get(0)));
        assertNothingOnItsWay();
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Clearing the log while a video is on its way in takes that video too, finished or not. */
    @Test public void aBigVideoStillComingInWhenTheLogIsClearedIsntKept() throws Exception {
        byte[] movie = film(BIG_FILM, "vide");
        MessageLogAttachment.download = address -> {
            MessageLogAttachment.MISS.set(MessageLogAttachment.BIG);
            return null;
        };
        MessageLogAttachment.stream = address -> cutAt(movie, 9 * 1024 * 1024, () -> {
            assertTrue(MessageLog.clear());
            return null;
        });
        MessageLog.storeNow(null, THREAD, ID);
        MessageLogAttachment.keepNow(THREAD, ID, video());
        assertEquals(List.of(), MessageLog.entries());
        assertEquals(List.of(), tries);
        assertNothingOnItsWay();
        assertFalse(new File(Settings.appContext.getFilesDir(), MessageLogMedia.DIR).exists());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** A message that's logged while the video it names is on its way doesn't take the video's place. */
    @Test public void aBigVideoSurvivesTheLogBeingWrittenWhileItComesIn() throws Exception {
        byte[] movie = film(BIG_FILM, "vide");
        MessageLogAttachment.download = address -> {
            MessageLogAttachment.MISS.set(MessageLogAttachment.BIG);
            return null;
        };
        MessageLogAttachment.stream = address -> cutAt(movie, 9 * 1024 * 1024, () -> {
            MessageLog.storeNow("hi", THREAD, "mid.200");
            return null;
        });
        MessageLog.storeNow(null, THREAD, ID);
        MessageLogAttachment.keepNow(THREAD, ID, video());
        assertArrayEquals(movie, played(entryOf(ID)));
        MessageLog.storeNow("again", THREAD, "mid.201");
        assertArrayEquals(movie, played(entryOf(ID)));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** The push's copy and the lookup's both name a big video, and it's carried in once, for an entry with words too. */
    @Test public void bothCopiesOfABigVideoBringItOnce() throws Exception {
        MessageLogAttachment.fetchOn = Runnable::run;
        List<Runnable> carried = new java.util.ArrayList<>();
        MessageLogAttachment.carryOn = carried::add;
        byte[] movie = film(BIG_FILM, "vide");
        TamServer.files.put("preview-1", PREVIEW_JPEG);
        TamServer.files.put("file-1", movie);
        MessageLogAttachment.Opener open = MessageLogAttachment.stream;
        int[] opens = new int[1];
        MessageLogAttachment.stream = address -> {
            opens[0]++;
            return open.open(address);
        };
        StoreRow row = new StoreRow("410775001", SENT, "preview-1", "file-1", null).of("video/mp4");
        Settings.encryptedMediaLookedUp(row, row.address(), row.pk, row.file);
        receive(PHONE_ID, pushedPhoto(row));
        assertEquals(2, carried.size());
        for (Runnable each : carried) each.run();
        assertEquals(1, opens[0]);
        assertArrayEquals(movie, played(entryOf(PHONE_ID)));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** What goes by in pieces of any size is told a video the way the whole file is. */
    @Test public void aVideoIsToldByItsTracksWhereverTheyreCut() {
        byte[] webm = bytesOf(0x1A, 0x45, 0xDF, 0xA3, 0x9F, 0, 0, 0, 0, 0, 0, 0);
        byte[] heic = bytesOf(0, 0, 0, 24, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c', 0, 0, 0, 0);
        for (byte[] file : new byte[][] {mp4("soun", "vide"), mp4("vide"), mp4("soun"), mp4(), film(5_000, "vide", "soun"),
                film(5_000, "soun"), webm, heic, FULL_JPEG, SONG}) {
            for (int size : new int[] {1, 2, 5, 11, 12, 15, 16, 17, 31, 4_096, MessageLogAttachment.Tracks.MOST}) {
                MessageLogAttachment.Tracks tracks = new MessageLogAttachment.Tracks();
                for (int at = 0; at < file.length; at += size) {
                    byte[] piece = Arrays.copyOfRange(file, at, Math.min(file.length, at + size));
                    tracks.add(piece, piece.length);
                }
                assertEquals(MessageLogAttachment.VIDEO.equals(MessageLogAttachment.kindOf(file)), tracks.video());
                assertTrue(tracks.started());
            }
        }
    }

    /**
     * Messenger's own server for an encrypted chat's media: it answers a typed open with the first of the address's
     * tokens it holds a file for, and refuses a plain open, the way Messenger's does.
     */
    public static class TamServer extends ContentProvider {
        static final Map<String, byte[]> files = new HashMap<>();
        /** Files handed over as they are, for ones too big to make in memory. */
        static final Map<String, File> onDisk = new HashMap<>();
        static final List<String> opened = new java.util.ArrayList<>();

        @Override public boolean onCreate() { return true; }

        @Override public AssetFileDescriptor openTypedAssetFile(Uri uri, String mimeTypeFilter, Bundle opts)
                throws FileNotFoundException {
            opened.add(uri.toString());
            List<String> path = uri.getPathSegments();
            for (int i = 1; i < path.size(); i++) {
                File there = onDisk.get(path.get(i));
                if (there != null) {
                    return new AssetFileDescriptor(ParcelFileDescriptor.open(there, ParcelFileDescriptor.MODE_READ_ONLY), 0,
                        AssetFileDescriptor.UNKNOWN_LENGTH);
                }
                byte[] bytes = files.get(path.get(i));
                if (bytes == null) continue;
                File file = new File(getContext().getCacheDir(), "tam-" + path.get(i));
                try {
                    Files.write(file.toPath(), bytes);
                } catch (IOException unwritable) {
                    throw new FileNotFoundException(unwritable.toString());
                }
                return new AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0,
                    AssetFileDescriptor.UNKNOWN_LENGTH);
            }
            throw new FileNotFoundException("Can't locate file when resolving content token");
        }

        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            throw new FileNotFoundException("No files supported by provider");
        }

        @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
            throw new FileNotFoundException("No files supported by provider");
        }

        @Override public String getType(Uri uri) { return null; }
        @Override public Cursor query(Uri uri, String[] columns, String selection, String[] arguments, String order) { return null; }
        @Override public Uri insert(Uri uri, ContentValues values) { return null; }
        @Override public int delete(Uri uri, String selection, String[] arguments) { return 0; }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] arguments) { return 0; }
    }
}
