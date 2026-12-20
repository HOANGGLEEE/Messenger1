package app.hushmessenger.extension;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaDataSource;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The files the message log keeps with media messages: the preview Messenger put on the message's notification line,
 * copied while the notification is still up, or whatever {@link MessageLogAttachment} fetched for the message. Each one
 * is sealed in parts ({@link MessageLogParts}) with a media key, and the media keys are sealed with the log's own. So the
 * log's key is asked for once however big a file is, and dropping the keys is enough to make every file unreadable. A file
 * goes when its message leaves the log, and the oldest go first once they pass {@link #limit}. The callers hold the log's
 * lock, except where they say otherwise.
 */
final class MessageLogMedia {
    private MessageLogMedia() {}

    static final String DIR = "hush_message_log_media";
    /** The media keys, newest first, sealed with the log's key. New files are sealed with the first. */
    static final String KEYS = "hush_message_log_media_keys.bin";
    /** Files on their way in. One that nothing is writing was left by a process that ended. */
    static final String INCOMING = "hush_message_log_incoming";
    /** The files the last Clear took, until its Undo is over. The keys to them are only in memory. */
    static final String TAKEN = "hush_message_log_media_taken";
    /** A preview bigger than this isn't kept. Messenger's previews are made for a notification, so they're far smaller. */
    static final int MAX_BYTES = 1024 * 1024;
    /** The largest file read into memory at once. Bigger ones are videos, which the player reads a part at a time. */
    static final int MAX_WHOLE_BYTES = 16 * 1024 * 1024;
    /** All the files together, on a phone with plenty of room ({@link #limit}). */
    static final long MAX_TOTAL_BYTES = 5L * 1024 * 1024 * 1024;
    /** All the files together, however full the phone is. */
    static final long MIN_TOTAL_BYTES = 32L * 1024 * 1024;
    /** More keys than this would take as many Clears each undone after new files came in. The oldest goes first. */
    private static final int MAX_KEYS = 16;
    /** How much room the phone has where the files are, so a test can say. */
    static java.util.function.ToLongFunction<File> room = File::getUsableSpace;
    /** Files being written now, which {@link #sweep} and Clear leave to whoever is writing them. */
    private static final Set<File> WRITING = Collections.synchronizedSet(new HashSet<>());
    /** How many Clears have taken files since this process started. None means what's set aside is an earlier one's. */
    static int takes;
    /** A name is the digest of the message's chat and id, so nothing in it can point outside the folder. */
    private static final Pattern NAME = Pattern.compile("[0-9a-f]{64}");
    /** What sealing a file whole added to it, as it was done before files were sealed in parts: a nonce and a tag. */
    private static final int SEAL_BYTES = 12 + 16;

    static File file(Context context, String name) {
        if (name == null || !NAME.matcher(name).matches()) return null;
        return new File(new File(context.getFilesDir(), DIR), name);
    }

    /**
     * Copies the picture at [data] for message [id] in [thread]. Returns the name it's kept under, or "" when the line
     * carries no picture or it can't be copied, in which case the message is still logged, without it.
     */
    static String keep(Context context, String thread, String id, Uri data, String type) {
        if (context == null || data == null || type == null || !type.startsWith("image/") || id == null || id.isEmpty()) return "";
        String name = MessageLog.digest(thread + '\u0000' + id);
        try {
            byte[] picture;
            try (InputStream in = context.getContentResolver().openInputStream(data)) {
                if (in == null) return "";
                picture = readUpTo(in, MAX_BYTES);
            }
            if (picture == null || picture.length == 0) return "";
            return put(context, name, picture, () -> {}) ? name : "";
        } catch (Exception failure) {
            // The words still make it into the log; only the picture is missing.
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't keep a photo in the message log", failure);
            return "";
        }
    }

    /**
     * What the log's files may take together, with [used] of it taken already: a tenth of the room there'd be without
     * them, so the log gives way as the phone fills up.
     */
    static long limit(Context context, long used) {
        long free = Math.max(0, room.applyAsLong(context.getFilesDir()));
        return Math.max(MIN_TOTAL_BYTES, Math.min(MAX_TOTAL_BYTES, (free + used) / 10));
    }

    /** The media keys, newest first, or none. Throws {@link MessageLog.Damaged} when the log's key doesn't open them. */
    private static List<byte[]> keys(Context context) throws Exception {
        byte[] plain = MessageLog.open(new File(context.getFilesDir(), KEYS), MAX_KEYS * MessageLogParts.KEY_BYTES + SEAL_BYTES);
        List<byte[]> keys = new ArrayList<>();
        for (int at = 0; plain != null && at + MessageLogParts.KEY_BYTES <= plain.length; at += MessageLogParts.KEY_BYTES) {
            keys.add(Arrays.copyOfRange(plain, at, at + MessageLogParts.KEY_BYTES));
        }
        return keys;
    }

    private static void saveKeys(Context context, List<byte[]> keys) throws Exception {
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        for (byte[] key : keys.subList(0, Math.min(keys.size(), MAX_KEYS))) plain.write(key);
        MessageLog.sealInto(context.getFilesDir(), KEYS, plain.toByteArray());
    }

    private static boolean holds(List<byte[]> keys, byte[] key) {
        for (byte[] each : keys) if (Arrays.equals(each, key)) return true;
        return false;
    }

    /**
     * The keys to write with, at least one. A keys file the log's key doesn't open any more is started over, since no file
     * it was for can be read either. A keystore that's only busy throws instead, and nothing is lost to it.
     */
    private static List<byte[]> keysToWrite(Context context) throws Exception {
        List<byte[]> keys;
        try {
            keys = keys(context);
        } catch (MessageLog.Damaged unreadable) {
            keys = new ArrayList<>();
        }
        if (keys.isEmpty()) {
            byte[] fresh = new byte[MessageLogParts.KEY_BYTES];
            new SecureRandom().nextBytes(fresh);
            keys.add(fresh);
            saveKeys(context, keys);
        }
        return keys;
    }

    /**
     * A file on its way into the log, sealed as it's written, beside the log's files rather than among them, where the next
     * write would find no message pointing at it and delete it. Closed without {@link #place} it leaves nothing behind.
     */
    static final class Incoming implements Closeable {
        private final Context context;
        private final File file;
        private final byte[] key;
        private final MessageLogParts.Writer out;

        private Incoming(Context context, File file, byte[] key) throws IOException, GeneralSecurityException {
            this.context = context;
            this.file = file;
            this.key = key;
            out = new MessageLogParts.Writer(file, key);
        }

        void write(byte[] from, int at, int count) throws IOException, GeneralSecurityException {
            out.write(from, at, count);
        }

        /**
         * Moves the finished file in as [name] and runs [attach], which points its message at it, in one step, so a write
         * of the log can't come in between. False when the log was cleared since this file was started: its key went with
         * the rest, and the file goes too.
         */
        boolean place(String name, Runnable attach) throws Exception {
            File target = MessageLogMedia.file(context, name);
            if (target == null) throw new IOException("not a file's name");
            out.finish();
            synchronized (MessageLog.LOCK) {
                List<byte[]> keys;
                try {
                    keys = keys(context);
                } catch (MessageLog.Damaged replaced) {
                    return false;
                }
                if (!holds(keys, key)) return false;
                File dir = target.getParentFile();
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("can't make " + DIR);
                Files.move(file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
                attach.run();
                return true;
            }
        }

        @Override public void close() throws IOException {
            try {
                out.close();
            } finally {
                file.delete();
                WRITING.remove(file);
            }
        }
    }

    /** Starts a file on its way in. Takes the log's lock only while it does, so the file can take its time. */
    static Incoming incoming(Context context) throws Exception {
        synchronized (MessageLog.LOCK) {
            byte[] key = keysToWrite(context).get(0);
            File dir = new File(context.getFilesDir(), INCOMING);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("can't make " + INCOMING);
            File file = File.createTempFile("file", null, dir);
            WRITING.add(file);
            boolean started = false;
            try {
                Incoming incoming = new Incoming(context, file, key);
                started = true;
                return incoming;
            } finally {
                if (!started) {
                    WRITING.remove(file);
                    file.delete();
                }
            }
        }
    }

    /**
     * Seals [plain] as [name] and runs [attach], which points its message at it, in one step. False when the log was
     * cleared in between. Any thread can call it, with the log's lock or without.
     */
    static boolean put(Context context, String name, byte[] plain, Runnable attach) throws Exception {
        try (Incoming file = incoming(context)) {
            file.write(plain, 0, plain.length);
            return file.place(name, attach);
        }
    }

    /** The picture or clip kept under [name], or null when it's gone. Throws for one too big to have in memory. */
    static byte[] open(Context context, String name) throws Exception {
        File file = file(context, name);
        if (file == null || !file.exists()) return null;
        if (!MessageLogParts.is(file)) return MessageLog.open(file, MAX_WHOLE_BYTES + SEAL_BYTES);
        try (MessageLogParts.Reader reader = new MessageLogParts.Reader(file, keys(context))) {
            return reader.readAll(MAX_WHOLE_BYTES);
        }
    }

    /** The clip or video kept under [name] for the player to read, whatever its size, or null when it's gone. */
    static MediaDataSource source(Context context, String name) throws Exception {
        File file = file(context, name);
        if (file == null || !file.exists()) return null;
        if (MessageLogParts.is(file)) return new MessageLogParts.Source(new MessageLogParts.Reader(file, keys(context)));
        byte[] clip = MessageLog.open(file, MAX_WHOLE_BYTES + SEAL_BYTES);
        return clip == null ? null : new MessageLogParts.Whole(clip);
    }

    /** The picture kept under [name], decoded no wider than about twice [width] pixels. Null when it's gone or isn't one. */
    static android.graphics.Bitmap picture(Context context, String name, int width) throws Exception {
        byte[] picture = open(context, name);
        if (picture == null) return null;
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(picture, 0, picture.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
        options.inSampleSize = 1;
        while (width > 0 && bounds.outWidth / (options.inSampleSize * 2) >= width) options.inSampleSize *= 2;
        return android.graphics.BitmapFactory.decodeByteArray(picture, 0, picture.length, options);
    }

    /** Where a saved picture goes in the phone's gallery, under Pictures. */
    static final String GALLERY_FOLDER = "HushMessenger";

    /** The picture's type, read off its opening bytes. Anything not recognized is saved as the JPEG Messenger sends. */
    static String photoType(byte[] picture) {
        if (startsAt(picture, 0, 0x89, 'P', 'N', 'G')) return "image/png";
        if (startsAt(picture, 0, 'G', 'I', 'F', '8')) return "image/gif";
        if (startsAt(picture, 0, 'R', 'I', 'F', 'F') && startsAt(picture, 8, 'W', 'E', 'B', 'P')) return "image/webp";
        if (startsAt(picture, 4, 'f', 't', 'y', 'p')) {
            if (startsAt(picture, 8, 'a', 'v', 'i', 'f')) return "image/avif";
            if (startsAt(picture, 8, 'h', 'e', 'i', 'c') || startsAt(picture, 8, 'h', 'e', 'i', 'x') || startsAt(picture, 8, 'm', 'i', 'f', '1')) {
                return "image/heic";
            }
        }
        return "image/jpeg";
    }

    /** The name a saved picture gets: HushMessenger_ and the time it was saved, with the extension its type has. */
    static String photoFileName(String type, long now) {
        String extension;
        switch (type) {
            case "image/png": extension = "png"; break;
            case "image/gif": extension = "gif"; break;
            case "image/webp": extension = "webp"; break;
            case "image/avif": extension = "avif"; break;
            case "image/heic": extension = "heic"; break;
            default: extension = "jpg";
        }
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(new java.util.Date(now));
        return GALLERY_FOLDER + "_" + stamp + "." + extension;
    }

    /**
     * Puts a copy of the picture kept under [name] in the phone's gallery, in Pictures/HushMessenger, where other apps can
     * see it. Android 10 and later need no permission for that. False when the picture is gone or the phone is older.
     */
    static boolean saveToGallery(Context context, String name, long now) throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        byte[] picture = open(context, name);
        if (picture == null || picture.length == 0) return false;
        String type = photoType(picture);
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, photoFileName(type, now));
        values.put(MediaStore.MediaColumns.MIME_TYPE, type);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + GALLERY_FOLDER);
        // Hidden from the gallery until it's all written.
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        ContentResolver resolver = context.getContentResolver();
        Uri item = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        if (item == null) return false;
        try {
            try (OutputStream out = resolver.openOutputStream(item)) {
                if (out == null) throw new IOException("can't write the saved photo");
                out.write(picture);
            }
            ContentValues written = new ContentValues();
            written.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(item, written, null, null);
            return true;
        } catch (Exception failure) {
            // Half a picture isn't left behind in the gallery.
            resolver.delete(item, null, null);
            throw failure;
        }
    }

    /** Writes the picture kept under [name] into [document], a file picked to hold it. False when the picture is gone. */
    static boolean saveTo(Context context, String name, Uri document) throws Exception {
        byte[] picture = open(context, name);
        if (picture == null || picture.length == 0) return false;
        try (OutputStream out = context.getContentResolver().openOutputStream(document, "wt")) {
            if (out == null) throw new IOException("can't write the picked file");
            out.write(picture);
        }
        return true;
    }

    /** Whether [media] holds [expected] at [at]. */
    private static boolean startsAt(byte[] media, int at, int... expected) {
        if (media == null || at < 0 || media.length < at + expected.length) return false;
        for (int i = 0; i < expected.length; i++) {
            if ((media[at + i] & 0xFF) != expected[i]) return false;
        }
        return true;
    }

    private static byte[] readUpTo(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            if (out.size() > max) return null;
        }
        return out.toByteArray();
    }

    /**
     * Deletes the files no entry in [oldestFirst] points at, then the oldest ones past {@link #limit}. Their messages stay
     * and read as an attachment without its picture.
     */
    static void tidy(Context context, List<MessageLog.Entry> oldestFirst) {
        File dir = new File(context.getFilesDir(), DIR);
        File[] files = dir.listFiles();
        if (files == null) return;
        Map<String, Long> sizes = new LinkedHashMap<>();
        long used = 0;
        for (File file : files) {
            long size = file.length();
            sizes.put(file.getName(), size);
            used += size;
        }
        long limit = limit(context, used);
        Set<String> kept = new HashSet<>();
        long total = 0;
        newest:
        for (int i = oldestFirst.size() - 1; i >= 0; i--) {
            for (String name : oldestFirst.get(i).mediaNames()) {
                Long size = file(context, name) == null ? null : sizes.get(name);
                if (size == null || kept.contains(name)) continue;
                total += size;
                if (total > limit) break newest;
                kept.add(name);
            }
        }
        for (File file : files) {
            if (kept.contains(file.getName())) continue;
            if (!file.delete() && file.exists()) {
                Settings.hookFailedPrivately(MessageLog.KEY, "Can't delete a photo from the message log", new IOException("delete failed: " + file.getName()));
            }
        }
        if (kept.isEmpty() && !dir.delete() && dir.exists()) {
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't delete the message log's photos", new IOException("delete failed: " + DIR));
        }
    }

    /** Deletes [folder] and the files in it, which is all it has. Returns whether it's gone. */
    private static boolean delete(File folder) {
        File[] files = folder.listFiles();
        boolean deleted = true;
        if (files != null) for (File file : files) deleted &= file.delete();
        if (folder.exists()) deleted &= folder.delete();
        return deleted;
    }

    /** Deletes every file, the keys and what an earlier Clear took. Returns whether none is left. */
    static boolean deleteAll(Context context) {
        return deleteAll(context, false);
    }

    /** {@link #deleteAll(Context)}, except for what {@link #take} has just taken when [keepTaken]. */
    static boolean deleteAll(Context context, boolean keepTaken) {
        File home = context.getFilesDir();
        boolean deleted = delete(new File(home, DIR));
        File keys = new File(home, KEYS);
        deleted &= !keys.exists() || keys.delete();
        if (!keepTaken) deleted &= delete(new File(home, TAKEN));
        dropAbandoned(context);
        if (!deleted) Settings.hookFailedPrivately(MessageLog.KEY, "Can't delete the message log's photos", new IOException("delete failed: " + DIR));
        return deleted;
    }

    /** Deletes the files on their way in that nothing is writing any more. One still being written is never placed later. */
    private static void dropAbandoned(Context context) {
        File dir = new File(context.getFilesDir(), INCOMING);
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) if (!WRITING.contains(file)) file.delete();
        // Stays while a file in it is still being written.
        dir.delete();
    }

    /** Drops what a process that ended left behind: files it was writing, and what its last Clear took. */
    static void sweep(Context context) {
        dropAbandoned(context);
        if (takes == 0) delete(new File(context.getFilesDir(), TAKEN));
    }

    /**
     * What Clear took, for Undo to bring back: the folder, moved aside as it was, with the keys to it, and the files sealed
     * whole under the log's own key, opened, since that key goes. Once this is let go of nothing can open the folder again.
     */
    static final class Taken {
        /** Which Clear this was, counting from 1, or -1 for nothing set aside. All {@link #drop} needs to know. */
        final int turn;
        private final boolean folder;
        private final List<byte[]> keys;
        private final Map<String, byte[]> whole;

        private Taken(int turn, boolean folder, List<byte[]> keys, Map<String, byte[]> whole) {
            this.turn = turn;
            this.folder = folder;
            this.keys = keys;
            this.whole = whole;
        }
    }

    /** Nothing to bring back. */
    static Taken nothing() {
        return new Taken(-1, false, new ArrayList<>(), new LinkedHashMap<>());
    }

    /** Takes the files [entries] point at out of the log for Undo. One that can't be opened is left out. */
    static Taken take(Context context, List<MessageLog.Entry> entries) {
        Map<String, byte[]> whole = new LinkedHashMap<>();
        long held = 0;
        for (MessageLog.Entry entry : new ArrayList<>(entries)) {
            for (String name : entry.mediaNames()) {
                if (whole.containsKey(name)) continue;
                try {
                    File file = file(context, name);
                    if (file == null || !file.isFile() || MessageLogParts.is(file)) continue;
                    // All of them together were never more than this when files were sealed whole.
                    if (held + file.length() > MIN_TOTAL_BYTES) continue;
                    byte[] picture = open(context, name);
                    if (picture == null) continue;
                    held += file.length();
                    whole.put(name, picture);
                } catch (Exception unreadable) {
                    // Its message comes back without it.
                }
            }
        }
        List<byte[]> keys = new ArrayList<>();
        try {
            keys = keys(context);
        } catch (Exception unreadable) {
            // Nothing in the folder opens without them, so it isn't worth keeping.
        }
        File folder = new File(context.getFilesDir(), DIR);
        File taken = new File(context.getFilesDir(), TAKEN);
        boolean moved = delete(taken) && !keys.isEmpty() && folder.isDirectory() && folder.renameTo(taken);
        return new Taken(++takes, moved, keys, whole);
    }

    /** Brings back what Clear took, beside whatever came in since, which stays as it is. */
    static void bringBack(Context context, Taken what) throws Exception {
        File taken = new File(context.getFilesDir(), TAKEN);
        if (what.folder && what.turn == takes && taken.isDirectory()) {
            List<byte[]> keys;
            try {
                keys = keys(context);
            } catch (MessageLog.Damaged unreadable) {
                keys = new ArrayList<>();
            }
            for (byte[] key : what.keys) if (!holds(keys, key)) keys.add(key);
            saveKeys(context, keys);
            File folder = new File(context.getFilesDir(), DIR);
            if (folder.exists() || !taken.renameTo(folder)) {
                if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("can't make " + DIR);
                File[] files = taken.listFiles();
                if (files != null) for (File file : files) {
                    File back = new File(folder, file.getName());
                    if (!back.exists() && !file.renameTo(back)) throw new IOException("can't bring back " + file.getName());
                }
                delete(taken);
            }
        }
        for (Map.Entry<String, byte[]> picture : what.whole.entrySet()) {
            if (file(context, picture.getKey()) != null) put(context, picture.getKey(), picture.getValue(), () -> {});
        }
    }

    /** Drops what the Clear numbered [turn] took once its Undo is over, unless a later Clear took something since. */
    static void drop(Context context, int turn) {
        if (turn == takes) delete(new File(context.getFilesDir(), TAKEN));
    }
}
