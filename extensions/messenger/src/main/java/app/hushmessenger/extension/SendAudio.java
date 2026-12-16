package app.hushmessenger.extension;

import android.media.MediaMetadataRetriever;
import android.net.Uri;

import java.io.File;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * An audio file sent with File in a chat's + menu goes out as a voice message. A chat has one of two composers, and each
 * sends a picked file its own way. The older one makes the file a media item whose type decides what goes out: AUDIO
 * comes out as the voice message bubble the other side plays in the chat, FILE as a file to download, so a file the
 * voice player plays goes as AUDIO. The newer one, which end-to-end encrypted chats use, sends a picked file as a file
 * message, so one the voice player plays goes as the voice message its recorder sends instead, which Messenger uploads as
 * MP3 audio. That one needs the clip's length, which is read from the file. File's picker only offers documents, with
 * everything else grayed out, so it's handed audio too.
 */
public final class SendAudio {
    static final String KEY = "send_audio";
    /** Files Messenger's voice player plays, by their name's ending. Anything else goes as the file it is. */
    static final Set<String> PLAYABLE = new HashSet<>(Arrays.asList("mp3", "m4a", "aac", "ogg", "oga", "opus", "wav", "flac", "amr", "3ga", "awb"));
    /** The media type a voice clip goes as, and the one a picked file does. */
    static final String AUDIO = "AUDIO", FILE = "FILE";
    /** What [voiceLength] says for a file that goes as the file it is. */
    static final long NOT_VOICE = -1;

    /** What the picker is handed on top of its documents. Before Android 10, OGG and FLAC files aren't audio by type. */
    private static final String[] AUDIO_TYPES = {"audio/*", "application/ogg", "application/x-flac"};
    /** A type only the AI chats' picker offers. What's picked there goes to Meta AI, which takes no voice message. */
    private static final String AI_ONLY = "application/json";

    private SendAudio() {}

    /** The types File's picker offers: [types], Messenger's own documents, with audio added while the switch is on. */
    public static String[] pickerTypes(String[] types) {
        try {
            if (types == null || !Settings.wouldUse(KEY)) return types;
            Set<String> all = new LinkedHashSet<>(Arrays.asList(types));
            if (all.contains(AI_ONLY)) return types;
            all.addAll(Arrays.asList(AUDIO_TYPES));
            return all.toArray(new String[0]);
        } catch (RuntimeException error) {
            Settings.hookFailedPrivately(KEY, "Couldn't offer audio in the file picker", error);
            return types;
        }
    }

    /**
     * The media type a file picked through File goes as in the older composer. One Messenger's voice player plays goes as
     * AUDIO, a voice message, while the switch is on; anything else keeps the type Messenger gave it.
     */
    public static Enum<?> fileType(Enum<?> type, Uri file) {
        try {
            if (type == null || file == null || !FILE.equals(type.name()) || !playable(file.getLastPathSegment())) return type;
            if (!hasConstant(type.getDeclaringClass(), AUDIO) || !Settings.enabled(KEY)) return type;
            return constant(type, AUDIO);
        } catch (RuntimeException error) {
            Settings.hookFailedPrivately(KEY, "Couldn't send the audio file as a voice message", error);
            return type;
        }
    }

    /**
     * How long, in milliseconds, the voice message made of a file picked through File in the newer composer runs, or
     * [NOT_VOICE] when the file goes as a file: the switch is off, the voice player doesn't play files of its name, or
     * its length can't be read.
     */
    public static long voiceLength(File file) {
        try {
            if (file == null || !playable(file.getName()) || !Settings.wouldUse(KEY)) return NOT_VOICE;
            long length = length(file);
            if (length <= 0) return NOT_VOICE;
            Settings.enabled(KEY);
            return length;
        } catch (RuntimeException error) {
            Settings.hookFailedPrivately(KEY, "Couldn't send the audio file as a voice message", error);
            return NOT_VOICE;
        }
    }

    /** The file's running time in milliseconds, or 0 when it has none to read. */
    static long length(File file) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getPath());
            String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return duration == null ? 0 : Long.parseLong(duration.trim());
        } catch (RuntimeException unreadable) {
            return 0;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // Nothing is left to free.
            }
        }
    }

    /** Whether a file of this name is one the voice player plays. */
    static boolean playable(String name) {
        if (name == null) return false;
        int dot = name.lastIndexOf('.');
        return dot >= 0 && dot < name.length() - 1 && PLAYABLE.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static boolean hasConstant(Class<?> enumType, String name) {
        Object[] constants = enumType.getEnumConstants();
        if (constants == null) return false;
        for (Object constant : constants) if (((Enum<?>) constant).name().equals(name)) return true;
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Enum<?> constant(Enum<?> like, String name) {
        return Enum.valueOf((Class) like.getDeclaringClass(), name);
    }
}
