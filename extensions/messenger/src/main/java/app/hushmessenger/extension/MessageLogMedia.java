package app.hushmessenger.extension;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The files the message log keeps with media messages: the preview Messenger put on the message's notification line,
 * copied while the notification is still up, or whatever {@link MessageLogAttachment} fetched for the message. Each one
 * is sealed with the log's own key, one file per message. A file goes when its message leaves the log, and the oldest go
 * first once they pass MAX_TOTAL_BYTES. The callers hold the log's lock.
 */
final class MessageLogMedia {
    private MessageLogMedia() {}

    static final String DIR = "hush_message_log_media";
    /** A preview bigger than this isn't kept. Messenger's previews are made for a notification, so they're far smaller. */
    static final int MAX_BYTES = 1024 * 1024;
    /** The largest of anything kept here, which is a video. A read past it is a file this log can't have written. */
    static final int MAX_ANY_BYTES = MessageLogAttachment.MAX_VIDEO_BYTES;
    /** All the pictures and clips together. Undo after Clear holds them in memory, so this stays within reach. */
    static final long MAX_TOTAL_BYTES = 32L * 1024 * 1024;
    /** A name is the digest of the message's chat and id, so nothing in it can point outside the folder. */
    private static final Pattern NAME = Pattern.compile("[0-9a-f]{64}");
    /** The sealed copy is the picture plus the nonce and the tag. */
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
            File dir = new File(context.getFilesDir(), DIR);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("can't make " + DIR);
            MessageLog.sealInto(dir, name, picture);
            return name;
        } catch (Exception failure) {
            // The words still make it into the log; only the picture is missing.
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't keep a photo in the message log", failure);
            return "";
        }
    }

    /** The picture or clip kept under [name], or null when it's gone. */
    static byte[] open(Context context, String name) throws Exception {
        File file = file(context, name);
        return file == null ? null : MessageLog.open(file, MAX_ANY_BYTES + SEAL_BYTES);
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
     * Deletes the pictures no entry in [oldestFirst] points at, then the oldest pictures past MAX_TOTAL_BYTES. Their
     * messages stay and read as an attachment without its picture.
     */
    static void tidy(Context context, List<MessageLog.Entry> oldestFirst) {
        File dir = new File(context.getFilesDir(), DIR);
        String[] names = dir.list();
        if (names == null) return;
        Set<String> kept = new HashSet<>();
        long total = 0;
        newest:
        for (int i = oldestFirst.size() - 1; i >= 0; i--) {
            for (String name : oldestFirst.get(i).mediaNames()) {
                if (kept.contains(name)) continue;
                File file = file(context, name);
                if (file == null || !file.isFile()) continue;
                total += file.length();
                if (total > MAX_TOTAL_BYTES) break newest;
                kept.add(name);
            }
        }
        for (String name : names) {
            if (kept.contains(name)) continue;
            File file = new File(dir, name);
            if (!file.delete() && file.exists()) {
                Settings.hookFailedPrivately(MessageLog.KEY, "Can't delete a photo from the message log", new IOException("delete failed: " + name));
            }
        }
        if (kept.isEmpty() && !dir.delete() && dir.exists()) {
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't delete the message log's photos", new IOException("delete failed: " + DIR));
        }
    }

    /** Deletes every picture and the folder. Returns whether none is left. */
    static boolean deleteAll(Context context) {
        File dir = new File(context.getFilesDir(), DIR);
        String[] names = dir.list();
        boolean deleted = true;
        if (names != null) for (String name : names) deleted &= new File(dir, name).delete();
        if (dir.exists()) deleted &= dir.delete();
        if (!deleted) Settings.hookFailedPrivately(MessageLog.KEY, "Can't delete the message log's photos", new IOException("delete failed: " + DIR));
        return deleted;
    }

    /** The pictures [entries] point at, opened, for Undo after Clear. One that can't be opened is left out. */
    static Map<String, byte[]> openAll(Context context, List<MessageLog.Entry> entries) {
        Map<String, byte[]> pictures = new LinkedHashMap<>();
        for (MessageLog.Entry entry : new ArrayList<>(entries)) {
            for (String name : entry.mediaNames()) {
                if (pictures.containsKey(name)) continue;
                try {
                    byte[] picture = open(context, name);
                    if (picture != null) pictures.put(name, picture);
                } catch (Exception unreadable) {
                    // Its message comes back without it.
                }
            }
        }
        return pictures;
    }

    /** Seals the pictures Undo held under the log's new key. */
    static void restore(Context context, Map<String, byte[]> pictures) throws Exception {
        if (pictures.isEmpty()) return;
        File dir = new File(context.getFilesDir(), DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("can't make " + DIR);
        for (Map.Entry<String, byte[]> picture : pictures.entrySet()) {
            if (file(context, picture.getKey()) != null) MessageLog.sealInto(dir, picture.getKey(), picture.getValue());
        }
    }
}
