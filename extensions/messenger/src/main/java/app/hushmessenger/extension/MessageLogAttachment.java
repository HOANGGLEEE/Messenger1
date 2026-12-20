package app.hushmessenger.extension;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The files the message log keeps for a photo, video or voice message. A message arrives carrying the address of its own
 * media, and Messenger fetches that only when the photo is opened or the clip is played, so an unsend before then takes
 * the media with it and leaves the log's entry with nothing to show. With {@link MessageLog#KEEP_PHOTOS},
 * {@link MessageLog#KEEP_VIDEOS} or {@link MessageLog#KEEP_VOICE} on, the file is fetched as the message is logged and
 * sealed with the log's own key, so it stays in the log's screen afterwards.
 *
 * Everything is read off the message object the notification hook hands over, by type rather than by field name: the
 * message carries attachments, an attachment carries its audio, image or video, the audio has exactly one address, the
 * image has maps of addresses with a size against each, and the video has its own address beside its thumbnail's. Those
 * type names are the same in every build, while the field names are not, so nothing here has to be recorded per build.
 *
 * In an encrypted chat the picture's address isn't a server's but one Messenger serves from inside the app, naming the
 * preview first and the file itself second, and it stands for a video as well as a photo, since a video arrives behind
 * its preview picture. That file is read through Messenger's own server off its thread, and the bytes say what it is.
 * A video or voice clip sent on its own gets no such address, since Messenger builds one only for a picture, so the
 * translator that turns the push into a message asks here first and builds one for a clip the log keeps (#239).
 */
final class MessageLogAttachment {
    private MessageLogAttachment() {}

    private static final String ATTACHMENT = "com.facebook.messaging.model.attachment.Attachment";
    private static final String AUDIO_DATA = "com.facebook.messaging.model.attachment.AudioData";
    private static final String IMAGE_DATA = "com.facebook.messaging.model.attachment.ImageData";
    private static final String IMAGE_MAP = "com.facebook.messaging.model.attachment.AttachmentImageMap";
    private static final String IMAGE_URL = "com.facebook.messaging.model.attachment.ImageUrl";
    private static final String VIDEO_DATA = "com.facebook.messaging.model.attachment.VideoData";
    private static final String URI = "android.net.Uri";
    /** What follows the package name in the address of media Messenger serves from inside the app. */
    private static final String IN_APP_SERVER = ".tam-attachment";

    /** What an entry's media is when the kept file is a voice clip. A photo keeps the empty kind a picture always had. */
    static final String AUDIO = "audio";
    /** A photo's kind. The log has always kept photos, so its files stay the ones with no kind written against them. */
    static final String PHOTO = "";
    /** A video's kind. */
    static final String VIDEO = "video";
    /**
     * A clip bigger than this isn't kept. A minute of Messenger's voice audio is a few hundred kilobytes, and a song sent
     * as a voice message ({@link SendAudio}) is a few megabytes.
     */
    static final int MAX_AUDIO_BYTES = 8 * 1024 * 1024;
    /** A photo bigger than this isn't kept. Messenger sends a camera photo at around a megabyte. */
    static final int MAX_PHOTO_BYTES = 8 * 1024 * 1024;
    /**
     * A video bigger than this isn't kept. Messenger shrinks what it sends, so a short one is a few megabytes, and the log
     * holds its files to a share of the phone's room in any case ({@link MessageLogMedia#limit}).
     */
    static final int MAX_VIDEO_BYTES = 100 * 1024 * 1024;
    /** A file up to this size is read into memory. Past it only a video is ever kept, and it goes in a part at a time. */
    static final int MAX_IN_MEMORY_BYTES = Math.max(MAX_PHOTO_BYTES, MAX_AUDIO_BYTES);
    private static final int TIMEOUT_MS = 20_000;
    /** Files waiting to be fetched. Past it the oldest waiting is dropped, and its message is still logged. */
    private static final int MAX_WAITING = 16;

    /**
     * The list fields of each class that has been looked at, so the walk runs once per build and not once per message.
     * Weak on the class, since a key held strongly would pin Messenger's class loader.
     */
    private static final Map<Class<?>, Field[]> FIELDS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Field[] NONE = new Field[0];

    private static final ThreadPoolExecutor FETCHER = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(MAX_WAITING), runnable -> {
            Thread thread = new Thread(runnable, "HushMessageLogMedia");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.DiscardOldestPolicy());

    /** Where fetches run, so a test can run one on its own thread or hold it. */
    static java.util.concurrent.Executor fetchOn = FETCHER;

    /**
     * Carries videos too big to hold in memory into the log, on a thread of its own. One can take minutes to download, and
     * the photos and voice messages that come in meanwhile don't wait for it.
     */
    private static final ThreadPoolExecutor CARRIER = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(MAX_WAITING), runnable -> {
            Thread thread = new Thread(runnable, "HushMessageLogVideo");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.DiscardOldestPolicy());

    /** Where those run, so a test can run one on its own thread or hold it. */
    static java.util.concurrent.Executor carryOn = CARRIER;

    /** Lookups waiting to run. Past it the oldest waiting is dropped, and Messenger's own copy still runs later. */
    private static final int MAX_LOOKUPS = 16;

    /** Runs Messenger's queued attachment lookups on a thread of their own, so a long download never holds one up. */
    private static final ThreadPoolExecutor LOOKER = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(MAX_LOOKUPS), runnable -> {
            Thread thread = new Thread(runnable, "HushMessageLogLookup");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.DiscardOldestPolicy());

    /** Where those lookups run, so a test can run one on its own thread. */
    static java.util.concurrent.Executor lookUpOn = LOOKER;
    /**
     * #70: Messenger queues an encrypted chat's attachment lookup before the message is in its store (on a phone the task
     * came 0.4 s ahead of the message's notification, and a lookup run right then found nothing), so the log runs it this
     * long after it's queued, a few times, while the message is still there to look up.
     */
    static final long[] LOOK_UP_AFTER_MS = {2_000, 8_000, 30_000};
    /** Sets up one of those runs, so a test can run it at once or hold it. The run itself goes where lookups run. */
    static java.util.function.ObjLongConsumer<Runnable> lookUpAfter = (task, delayMs) -> MessageLog.runLater(() -> {
        try {
            lookUpOn.execute(task);
        } catch (RuntimeException rejected) {
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't set up an encrypted chat's media lookup", rejected);
        }
    }, delayMs);
    /** Takes the address over from the download, so a test can answer without a network. */
    static java.util.function.Function<String, byte[]> download = MessageLogAttachment::get;
    /** The same for asking how big a file is without fetching it. */
    static java.util.function.ToLongFunction<String> measure = MessageLogAttachment::length;
    /** The same for media Messenger serves from inside the app. */
    static java.util.function.Function<String, byte[]> openInApp = MessageLogAttachment::readInApp;

    /** Opens the file at an address, from inside the app or a server, to be read a little at a time. */
    interface Opener {
        InputStream open(String address) throws IOException;
    }

    /** What opens a video that's carried over, so a test can answer without a network. */
    static Opener stream = MessageLogAttachment::open;

    /**
     * #239: an encrypted chat's message is handed over before Messenger has its file on the phone. Its server resolves
     * the address to where the file will be, and opening that fails until the download lands, so in-app media that
     * can't be read yet is asked for again this long after each try, about three minutes in all.
     */
    static final long[] TRY_AGAIN_MS = {3_000, 6_000, 12_000, 24_000, 48_000, 96_000};
    /** The same for a video, which can take Messenger a lot longer to download: about twenty minutes in all. */
    static final long[] VIDEO_TRY_AGAIN_MS = {3_000, 6_000, 12_000, 24_000, 48_000, 96_000, 180_000, 300_000, 600_000};
    /** Messages whose in-app media is waiting for another try, by chat and id, at most {@link #MAX_TRYING}. */
    private static final Map<String, Long> TRYING_AGAIN = Collections.synchronizedMap(new java.util.HashMap<>());
    private static final int MAX_TRYING = 64;
    /**
     * How long a waiting message keeps its place. The fetcher drops its oldest task when its queue is full, and a dropped
     * try never reaches the code that frees the place, so a place past this is taken as free. Twice all the waits.
     */
    private static final long TRYING_AGAIN_FOR_MS = 2 * java.util.Arrays.stream(VIDEO_TRY_AGAIN_MS).sum();
    /**
     * The preview picture of each video that's still waiting for its file, by chat and id. A video unsent before it's
     * downloaded can't be had any more, and its picture is kept in its place once the tries run out.
     */
    private static final Map<String, byte[]> STILLS = Collections.synchronizedMap(capped());
    /** A preview bigger than this isn't held. Messenger's are tens of kilobytes. */
    private static final int MAX_STILL_BYTES = 512 * 1024;
    /**
     * Messages Messenger's lookup named media for, by chat and id. The message's own copy of the address can be the one
     * that waits for the file, and an entry with words of its own takes it all the same once the lookup named it.
     */
    private static final Map<String, Boolean> BY_LOOKUP = Collections.synchronizedMap(capped());

    private static <T> Map<String, T> capped() {
        return new LinkedHashMap<String, T>() {
            @Override protected boolean removeEldestEntry(Map.Entry<String, T> eldest) {
                return size() > MAX_WAITING;
            }
        };
    }

    /** Sets up the next try, so a test can run it at once or hold it. The try itself runs where fetches run. */
    static java.util.function.ObjLongConsumer<Runnable> tryAgainAfter = (task, delayMs) -> MessageLog.runLater(() -> {
        try {
            fetchOn.execute(task);
        } catch (RuntimeException rejected) {
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't set up a message's download", rejected);
        }
    }, delayMs);
    /** Why the last read found nothing, on the thread that read it, for the log's line and for what to do about it. */
    static final ThreadLocal<String> MISS = new ThreadLocal<>();
    /** It's too big to hold in memory, so it's carried over instead, if it's a video. */
    static final String BIG = "too big to hold";
    /** It's past what the log keeps, or what the phone has room for. Asking again won't help. */
    static final String PAST = "too big to keep";
    /** It isn't a video, and nothing else is kept at its size. */
    private static final String NOT_A_VIDEO = "not a video";

    /**
     * What to fetch for one message and what the file will be. A video arrives with its own address and its thumbnail's,
     * and nothing on the message says which is which, so both are carried here and told apart off Messenger's thread.
     * Media an encrypted chat keeps inside the app has no kind here: its addresses are tried in turn, and the file read
     * says whether it's a photo or a video.
     */
    static final class Found {
        final String[] addresses;
        /** Null for media read from inside the app, whose kind only the file itself shows. */
        final String kind;
        /**
         * Whether Messenger's attachment lookup gave the address rather than the message itself. Its message came with
         * words only ("Sent a photo"), so its entry isn't an attachment yet and becomes one when the file is kept.
         */
        final boolean lookedUp;
        /**
         * The message's other photos, after this one, when it carried several: an album. Each is a photo at a server
         * address, kept after the first under a name of its own ({@link #name(String, String, String, int)}).
         */
        final Found[] more;
        /**
         * VIDEO or AUDIO when what Messenger handed over names the file's type as one, else null. Only says what to wait
         * for: the file read says what it is.
         */
        final String named;

        Found(String address, String kind) {
            this(new String[] {address}, kind);
        }

        Found(String[] addresses, String kind) {
            this(addresses, kind, false);
        }

        Found(String[] addresses, String kind, boolean lookedUp) {
            this(addresses, kind, lookedUp, new Found[0], null);
        }

        private Found(String[] addresses, String kind, boolean lookedUp, Found[] more, String named) {
            this.addresses = addresses;
            this.kind = kind;
            this.lookedUp = lookedUp;
            this.more = more;
            this.named = named;
        }

        /** The same media with [more] of the message's photos after it. */
        Found withMore(List<Found> more) {
            return new Found(addresses, kind, lookedUp, more.toArray(new Found[0]), named);
        }

        /** The same media, named as [type] by what Messenger handed over: VIDEO, AUDIO or null. */
        Found namedAs(String type) {
            return new Found(addresses, kind, lookedUp, more, type);
        }

        /** The one address, for a kind that only ever has one. */
        String address() {
            return addresses[0];
        }
    }

    /**
     * The media on [message] worth keeping, or null when it carries none, every switch is off, or the message object
     * isn't shaped the way this build's was. Runs on Messenger's own thread, so it only reads fields and never fetches.
     */
    static Found found(Object message) {
        if (message == null || !(kept(AUDIO) || kept(PHOTO) || kept(VIDEO))) return null;
        Found first = null;
        List<Found> more = new ArrayList<>();
        try {
            for (Field field : fields(message.getClass())) {
                Object attachments = field.get(message);
                if (!(attachments instanceof List)) continue;
                for (Object attachment : (List<?>) attachments) {
                    Found found = foundOn(attachment);
                    if (found == null) continue;
                    // A clip, a video or an encrypted chat's media is the one thing its message carries.
                    if (first == null && !PHOTO.equals(found.kind)) return found;
                    if (first == null) first = found;
                    else if (PHOTO.equals(found.kind) && more.size() < MessageLog.MAX_PICTURES - 1 && !sameAs(found, first, more)) more.add(found);
                }
            }
        } catch (Throwable unreadable) {
            // The message is still logged, with what was found before the failure.
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't read a message's media address", unreadable);
        }
        if (first == null || more.isEmpty()) return first;
        // An album: each of its photos is kept, after the first.
        return first.withMore(more);
    }

    /** Whether [found] is at the address of [first] or one of [more], the same photo listed twice. */
    private static boolean sameAs(Found found, Found first, List<Found> more) {
        if (found.address().equals(first.address())) return true;
        for (Found other : more) if (found.address().equals(other.address())) return true;
        return false;
    }

    /**
     * Whether any media is being kept. A looked-up encrypted file's kind is only known once it's read, so a voice clip
     * goes the same way as a photo or video until then.
     */
    static boolean keptAny() {
        return kept(PHOTO) || kept(VIDEO) || kept(AUDIO);
    }

    /** Whether media of [kind] is being kept: the log itself on and usable, and the switch under it on. */
    static boolean kept(String kind) {
        android.content.SharedPreferences prefs = Settings.preferences;
        String key = AUDIO.equals(kind) ? MessageLog.KEEP_VOICE : VIDEO.equals(kind) ? MessageLog.KEEP_VIDEOS : MessageLog.KEEP_PHOTOS;
        return prefs != null && prefs.getBoolean(key, false) && Settings.wouldUse(MessageLog.KEY);
    }

    /**
     * The list fields of [type], which is where attachments sit. Every list is looked at, since none is named here.
     * {@link MessageLogLink} walks the same lists for a shared address.
     */
    static Field[] fields(Class<?> type) {
        Field[] known = FIELDS.get(type);
        if (known != null) return known;
        List<Field> lists = new ArrayList<>();
        for (Field field : type.getDeclaredFields()) {
            if (!List.class.isAssignableFrom(field.getType())) continue;
            try {
                field.setAccessible(true);
            } catch (RuntimeException sealed) {
                continue;
            }
            lists.add(field);
        }
        Field[] found = lists.isEmpty() ? NONE : lists.toArray(NONE);
        FIELDS.put(type, found);
        return found;
    }

    /** What's worth keeping on [attachment], or null when it isn't an attachment or carries nothing this log keeps. */
    private static Found foundOn(Object attachment) throws Exception {
        if (attachment == null || !ATTACHMENT.equals(attachment.getClass().getName())) return null;
        if (kept(AUDIO)) {
            Object audio = only(attachment, AUDIO_DATA);
            String address = audio == null ? null : signed(only(audio, URI));
            if (address != null) return new Found(address, AUDIO);
        }
        if (kept(VIDEO)) {
            Object video = only(attachment, VIDEO_DATA);
            String[] addresses = video == null ? null : addressesOn(video);
            if (addresses != null) return new Found(addresses, VIDEO);
        }
        Object image = only(attachment, IMAGE_DATA);
        String address = image == null ? null : largest(image);
        if (address == null) return heldFor(attachment);
        // An encrypted chat's picture may be a video's preview, so it's carried with either switch on and sorted later.
        if (inApp(address)) {
            return kept(PHOTO) || kept(VIDEO) ? new Found(inAppAddresses(address), null).namedAs(clipKind(attachment)) : null;
        }
        return kept(PHOTO) ? new Found(address, PHOTO) : null;
    }

    /**
     * Whether [address] is one Messenger serves from inside this app, the way it hands over an encrypted chat's media.
     * Messenger writes it as content:// or, on the accounts it has moved to its newer media store, msys://, with the
     * same server, message and tokens either way (#239). Only the content:// one opens, so that's the one read.
     */
    static boolean inApp(String address) {
        Context context = Settings.appContext;
        if (context == null || address == null) return false;
        String server = context.getPackageName() + IN_APP_SERVER + "/";
        return address.startsWith(CONTENT + server) || address.startsWith(MSYS + server);
    }

    private static final String CONTENT = "content://";
    private static final String MSYS = "msys://";
    private static final String WEB = "https://";

    /**
     * Whether [address] is on Messenger's servers rather than inside the app. Its lookup hands one over for a chat whose
     * media isn't kept inside the app, such as a group chat that isn't end-to-end encrypted on this account: the message
     * from the open sync holds only its words there too, and the lookup's address is signed the same way an attachment's
     * own is, so it's downloaded the same way.
     */
    static boolean onWeb(String address) {
        return address != null && address.startsWith(WEB);
    }

    /**
     * The addresses to read in-app media at [address] from, best first. Messenger's address names the message, then the
     * preview, then the file itself, and its server answers with the first of the two it can find, which is the preview.
     * So the file itself is asked for on its own first, and the address as it came follows for when it can't be had.
     */
    static String[] inAppAddresses(String address) {
        String readable = address.startsWith(MSYS) ? CONTENT + address.substring(MSYS.length()) : address;
        Uri uri = Uri.parse(readable);
        List<String> path = uri.getPathSegments();
        if (path.size() < 3) return new String[] {readable};
        String itself = new Uri.Builder().scheme(uri.getScheme()).encodedAuthority(uri.getEncodedAuthority())
            .appendPath(path.get(0)).appendPath(path.get(2)).encodedQuery(uri.getEncodedQuery()).build().toString();
        return new String[] {itself, readable};
    }

    /** One clip on its way through the encrypted chat translator, and whether its address was asked for. */
    private static final class Clip {
        final Object attachment;
        boolean asked;

        Clip(Object attachment) {
            this.attachment = attachment;
        }
    }

    /** The clip the translator is on, from its attachment's note to its picture, on the translator's own thread. */
    private static final ThreadLocal<Clip> CLIP = new ThreadLocal<>();
    /** Clips' addresses held for when their message is logged, at most this many, the oldest dropped first. */
    static final int MAX_HELD = 32;
    /** The held addresses, by everything the attachment says in words, which its message's copy says the same way. */
    private static final Map<String, String[]> HELD = Collections.synchronizedMap(new LinkedHashMap<String, String[]>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String[]> eldest) {
            return size() > MAX_HELD;
        }
    });
    /** The text fields of each attachment class looked at, weak on the class like {@link #FIELDS}. */
    private static final Map<Class<?>, Field[]> TEXT_FIELDS = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * An encrypted chat's push for a video or voice clip gets no in-app address: Messenger's translator builds one only
     * for a picture. It hands its attachment here before asking whether it's one, and a clip the log keeps is noted.
     */
    static void noteEncrypted(Object attachment) {
        String kind = attachment == null ? null : clipKind(attachment);
        if (kind == null || !kept(kind)) CLIP.remove();
        else CLIP.set(new Clip(attachment));
    }

    /**
     * Messenger's answer to whether the attachment it just handed over is a picture. A noted clip it said no to gets -1,
     * which has Messenger build the address it builds for a picture, after checking the push carries what that needs.
     */
    static int answerEncrypted(int answer) {
        Clip clip = CLIP.get();
        if (clip == null) return answer;
        if (answer != 0) {
            CLIP.remove();
            return answer;
        }
        clip.asked = true;
        return -1;
    }

    /**
     * The picture Messenger built at the end of that block. A clip's goes back as null, so its attachment leaves with no
     * picture as it would have, and the address in it is held for the message's log entry. Anything else goes back as is.
     */
    static Object pictureEncrypted(Object image) {
        Clip clip = CLIP.get();
        if (clip == null || !clip.asked) return image;
        CLIP.remove();
        try {
            String address = image == null ? null : largest(image);
            String key = textOf(clip.attachment);
            if (inApp(address) && key != null) {
                HELD.put(key, inAppAddresses(address));
                android.util.Log.i("HushMessenger", "message_log: an encrypted chat's " + clipKind(clip.attachment)
                    + " clip has its in-app address held for its message");
            }
        } catch (Throwable unreadable) {
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't read an encrypted clip's address", unreadable);
        }
        return null;
    }

    /** [word]'s shape with nothing of it: how many digits, a mid. id, or how many characters. */
    static String wordShape(String word) {
        if (word == null) return "nothing";
        if (word.startsWith("mid.")) return "a mid. id";
        boolean digits = !word.isEmpty();
        for (int i = 0; i < word.length() && digits; i++) digits = word.charAt(i) >= '0' && word.charAt(i) <= '9';
        return word.length() + (digits ? " digits" : " characters");
    }

    /** What {@link #shapeOf} says of a message with no attachment on it. */
    static final String NO_ATTACHMENT = "no attachment";

    /**
     * What [message]'s attachments carry, in words with no address, name or text of the message in them, for the log line
     * a photo or video message gets when nothing on it can be kept.
     */
    static String shapeOf(Object message) {
        if (message == null) return "no message";
        try {
            int attachments = 0;
            String first = "";
            for (Field field : fields(message.getClass())) {
                Object list = field.get(message);
                if (!(list instanceof List)) continue;
                for (Object attachment : (List<?>) list) {
                    if (attachment == null || !ATTACHMENT.equals(attachment.getClass().getName())) continue;
                    if (attachments++ > 0) continue;
                    Object image = only(attachment, IMAGE_DATA);
                    first = "picture " + (image == null ? "none" : addressKind(largest(image)))
                        + ", video " + (only(attachment, VIDEO_DATA) == null ? "no" : "yes")
                        + ", voice " + (only(attachment, AUDIO_DATA) == null ? "no" : "yes")
                        + ", clip held " + (heldFor(attachment) == null ? "no" : "yes");
                }
            }
            return attachments == 0 ? NO_ATTACHMENT : attachments + " attachment(s), the first with " + first;
        } catch (Throwable unreadable) {
            return "unreadable (" + unreadable.getClass().getSimpleName() + ")";
        }
    }

    /** The kind of [address] in a word or two: in-app, web, another scheme by its name, or none. */
    static String addressKind(String address) {
        if (address == null) return "with no address";
        if (inApp(address)) return address.startsWith(MSYS) ? "at an msys in-app address" : "at an in-app address";
        if (address.startsWith("https://") || address.startsWith("http://")) return "at a web address";
        int colon = address.indexOf(':');
        String scheme = colon > 0 && colon <= 12 ? address.substring(0, colon) : "";
        for (int i = 0; i < scheme.length(); i++) {
            char c = scheme.charAt(i);
            if (!(c >= 'a' && c <= 'z') && !(i > 0 && c >= '0' && c <= '9')) return "at an address of no known kind";
        }
        return scheme.isEmpty() ? "at an address of no known kind" : "at a " + scheme + " address";
    }

    /** The address held for [attachment]'s clip, with no kind, since the file read says what it is. Null for none. */
    private static Found heldFor(Object attachment) {
        if (!kept(VIDEO) && !kept(AUDIO)) return null;
        String key = textOf(attachment);
        String[] addresses = key == null ? null : HELD.get(key);
        return addresses == null ? null : new Found(addresses, null).namedAs(clipKind(attachment));
    }

    /** VIDEO or AUDIO by the type [attachment] names, or null for anything else. */
    static String clipKind(Object attachment) {
        if (!ATTACHMENT.equals(attachment.getClass().getName())) return null;
        try {
            for (Field field : textFields(attachment.getClass())) {
                Object value = field.get(attachment);
                String kind = value instanceof String ? clipKindNamed((String) value) : null;
                if (kind != null) return kind;
            }
        } catch (IllegalAccessException sealed) {
            return null;
        }
        return null;
    }

    /** VIDEO or AUDIO when [type] is the type of one, "video/mp4" for one, else null. */
    private static String clipKindNamed(String type) {
        return type.startsWith("video/") ? VIDEO : type.startsWith("audio/") ? AUDIO : null;
    }

    /** Whether one of [words] is the type of a file this log never keeps, a document's for one. */
    private static boolean namesAnotherType(java.util.Set<String> words) {
        for (String word : words) {
            if (word.startsWith("application/") || word.startsWith("text/")) return true;
        }
        return false;
    }

    /** Every text [attachment] holds, in its fields' order, or null when it holds none. */
    static String textOf(Object attachment) {
        if (attachment == null) return null;
        StringBuilder text = new StringBuilder();
        boolean any = false;
        try {
            for (Field field : textFields(attachment.getClass())) {
                Object value = field.get(attachment);
                if (value != null) any = true;
                text.append(value).append((char) 0);
            }
        } catch (IllegalAccessException sealed) {
            return null;
        }
        return any ? text.toString() : null;
    }

    private static Field[] textFields(Class<?> type) {
        Field[] known = TEXT_FIELDS.get(type);
        if (known != null) return known;
        List<Field> text = new ArrayList<>();
        for (Field field : type.getDeclaredFields()) {
            if (field.getType() != String.class || java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            try {
                field.setAccessible(true);
            } catch (RuntimeException sealed) {
                continue;
            }
            text.add(field);
        }
        Field[] found = text.toArray(NONE);
        TEXT_FIELDS.put(type, found);
        return found;
    }

    /** The long and Long fields of each class looked at, its superclasses' included, for {@link #timesOf}. */
    private static final Map<Class<?>, Field[]> TIME_FIELDS = Collections.synchronizedMap(new WeakHashMap<>());
    /** The range a time in milliseconds since 1970 falls in, about 2001 to 2286, so sizes and lengths never count. */
    private static final long EARLIEST_TIME = 1_000_000_000_000L;
    private static final long LATEST_TIME = 10_000_000_000_000L;
    /** How far apart a looked-up row's time and its message's time can be and still pair. */
    static final long PAIR_WITHIN_MS = 2_000L;
    /** What {@link #gap} answers when there's nothing to compare. */
    static final long NO_GAP = Long.MAX_VALUE;

    private static Field[] timeFields(Class<?> type) {
        Field[] known = TIME_FIELDS.get(type);
        if (known != null) return known;
        List<Field> times = new ArrayList<>();
        for (Class<?> each = type; each != null && each != Object.class; each = each.getSuperclass()) {
            for (Field field : each.getDeclaredFields()) {
                if ((field.getType() != long.class && field.getType() != Long.class)
                        || java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                try {
                    field.setAccessible(true);
                } catch (RuntimeException sealed) {
                    continue;
                }
                times.add(field);
            }
        }
        Field[] found = times.toArray(NONE);
        TIME_FIELDS.put(type, found);
        return found;
    }

    /**
     * #239: every value on [holder] that reads as a time in milliseconds, lowest first. Messenger's lookup row names its
     * message by an id of its own store, never the one on the message, so the time the two share is what pairs them.
     */
    static long[] timesOf(Object holder) {
        if (holder == null) return new long[0];
        java.util.TreeSet<Long> times = new java.util.TreeSet<>();
        try {
            for (Field field : timeFields(holder.getClass())) {
                Object value = field.get(holder);
                if (!(value instanceof Long)) continue;
                long time = (Long) value;
                if (time >= EARLIEST_TIME && time < LATEST_TIME) times.add(time);
            }
        } catch (IllegalAccessException sealed) {
            return new long[0];
        }
        long[] found = new long[times.size()];
        int i = 0;
        for (long time : times) found[i++] = time;
        return found;
    }

    /** The smallest distance between a time in [some] and one in [others], or {@link #NO_GAP} when either has none. */
    static long gap(long[] some, long[] others) {
        long best = NO_GAP;
        if (some == null || others == null) return best;
        for (long one : some) {
            for (long other : others) best = Math.min(best, Math.abs(one - other));
        }
        return best;
    }

    /**
     * An address Messenger's attachment lookup built, with every text and time on the row it built it from, and what
     * names its media ({@link #mediaKey}).
     */
    private static final class Looked {
        final java.util.Set<String> words;
        final long[] times;
        final Found found;
        final String key;

        Looked(java.util.Set<String> words, long[] times, Found found, String key) {
            this.words = words;
            this.times = times;
            this.found = found;
            this.key = key;
        }
    }

    /**
     * What names one attachment's media, whichever lookup built its [address]: the address without its query, written
     * the content:// way, and for media inside the app without its preview. Messenger can hand one row over again with
     * other texts on it, or with the preview it didn't have before, but its address still names the same file.
     */
    static String mediaKey(String address) {
        String readable = address.startsWith(MSYS) ? CONTENT + address.substring(MSYS.length()) : address;
        if (inApp(readable)) readable = inAppAddresses(readable)[0];
        int end = readable.length();
        int query = readable.indexOf('?');
        if (query >= 0) end = query;
        int fragment = readable.indexOf('#');
        if (fragment >= 0 && fragment < end) end = fragment;
        return readable.substring(0, end);
    }

    /** Looked-up addresses whose message isn't logged yet, oldest first, at most {@link #MAX_HELD}. Also guards WAITING. */
    private static final java.util.ArrayDeque<Looked> LOOKED = new java.util.ArrayDeque<>();
    /** Logged messages with no media found on them, by id to their chat, at most {@link #MAX_HELD}, oldest let go first. */
    private static final Map<String, String> WAITING = new LinkedHashMap<String, String>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_HELD;
        }
    };
    /** The times on messages logged with no media, by id, noted just before they wait. Guarded by LOOKED. */
    private static final Map<String, long[]> TIMES = new LinkedHashMap<String, long[]>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, long[]> eldest) {
            return size() > MAX_HELD;
        }
    };
    /** The rows that already went with a message, so Messenger looking one up again doesn't hold it for the next. */
    private static final java.util.Set<java.util.Set<String>> PAIRED = Collections.newSetFromMap(
        new LinkedHashMap<java.util.Set<String>, Boolean>() {
            @Override protected boolean removeEldestEntry(Map.Entry<java.util.Set<String>, Boolean> eldest) {
                return size() > MAX_HELD;
            }
        });
    /**
     * The message each looked-up photo went with, its chat and id, by {@link #mediaKey}. Photos sent together reach the
     * phone as messages a moment apart with times a second apart, and Messenger hands the first one's row over again
     * with a text changed. That row goes back to the message it went with, so it can't take the next photo's place. It
     * only ever says whose a photo is: no photo is left out because it came up before.
     */
    private static final Map<String, String[]> WENT_WITH = new LinkedHashMap<String, String[]>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String[]> eldest) {
            return size() > MAX_HELD;
        }
    };

    /** Whether the looked-up media named [key] went with a message other than [id] in [thread]. Called under LOOKED. */
    private static boolean wentWithAnother(String key, String thread, String id) {
        String[] message = WENT_WITH.get(key);
        return message != null && !(message[0].equals(thread) && message[1].equals(id));
    }

    /** Whether message [id] in [thread] already has looked-up media of its own. Called under LOOKED. */
    private static boolean hasLookedUp(String thread, String id) {
        for (String[] message : WENT_WITH.values()) if (message[0].equals(thread) && message[1].equals(id)) return true;
        return false;
    }

    /**
     * The times on message [id], logged just now with nothing the log can keep. A lookup that comes before or after it
     * pairs with it by those times (#239).
     */
    static void noteTimes(String id, long[] times) {
        if (id == null || id.isEmpty() || times == null || times.length == 0) return;
        synchronized (LOOKED) {
            TIMES.remove(id);
            TIMES.put(id, times);
        }
    }

    /**
     * #70: when an encrypted chat's attachment comes in, Messenger queues the lookup that {@link #lookedUp} hears from,
     * and its queue holds it until Messenger is next in use. A photo unsent before then is gone by the time it's looked
     * up, so with media kept the [task] also runs {@link #LOOK_UP_AFTER_MS} after it's queued. Messenger's own copy
     * still runs later, and a row any run already paired is dropped.
     */
    static void prefetchQueued(Object task) {
        if (!(task instanceof Runnable) || !keptAny()) return;
        Runnable lookup = (Runnable) task;
        for (int i = 0; i < LOOK_UP_AFTER_MS.length; i++) {
            String run = (i + 1) + " of " + LOOK_UP_AFTER_MS.length;
            lookUpAfter.accept(() -> {
                try {
                    lookup.run();
                    android.util.Log.i("HushMessenger", "message_log: an encrypted chat's new media is looked up now ("
                        + run + "), not when Messenger is next opened");
                } catch (Throwable failed) {
                    Settings.hookFailedPrivately(MessageLog.KEY, "Can't look an encrypted chat's new media up", failed);
                }
            }, LOOK_UP_AFTER_MS[i]);
        }
    }

    /**
     * #239 and #70: on most accounts an encrypted chat's notification comes through Messenger's open sync, which builds
     * its message from the words alone ("Sent a photo"), so nothing on it says where the media is. For the notification's
     * picture Messenger then looks the message's attachments up in its own store, and builds the in-app [address] from
     * the looked-up [row]. The row names its message by an id of Messenger's own store, never the message's, so the
     * address goes to the entry whose message's time is closest to the row's, within {@link #PAIR_WITHIN_MS}, now or once
     * it's logged. A row that does name its message's id goes with that one. For a chat whose media isn't kept inside
     * the app, such as a group that isn't end-to-end encrypted, the lookup gives the server's https address instead, and
     * that one is downloaded.
     */
    static void lookedUp(Object row, Object address) {
        lookedUp(row, address, null, null);
    }

    /**
     * {@link #lookedUp(Object, Object)} for a build whose hook also hands over what the row names its file by: [pk], the
     * attachment's number, and [file], the file's own token. Messenger builds an address only for a row with a preview
     * picture. A voice message never has one, so its address is made here from those two, the way the chat does to play it.
     */
    static void lookedUp(Object row, Object address, String pk, String file) {
        if (row == null || !keptAny()) return;
        java.util.Set<String> words = wordsOf(row);
        String named = null;
        for (String word : words) if (named == null) named = clipKindNamed(word);
        String own = address == null && !namesAnotherType(words) ? ownAddress(pk, file) : null;
        if (address == null && own == null) {
            // Only whether the row had each thing, never what.
            android.util.Log.i("HushMessenger", "message_log: an encrypted chat's media was looked up before Messenger "
                + "had an address for it (its row names " + (named == null ? "no clip" : named.equals(VIDEO) ? "a video" : "a voice clip")
                + ", with " + (file == null || file.isEmpty() ? "no token" : "a token") + " for its file)");
            return;
        }
        if (own != null) {
            if (named != null && !kept(named)) return;
            android.util.Log.i("HushMessenger", "message_log: an encrypted chat's " + (named == null ? "media" : named)
                + " has no preview, so it's asked for by its file's own token");
        }
        String at = own != null ? own : address.toString();
        String[] addresses = inApp(at) ? inAppAddresses(at) : onWeb(at) ? new String[] {at} : null;
        if (addresses == null) {
            // Only its kind, since the address itself holds the keys to the file.
            android.util.Log.i("HushMessenger", "message_log: an encrypted chat's media was looked up at a "
                + Uri.parse(at).getScheme() + " address the log doesn't read");
            return;
        }
        if (words.isEmpty()) return;
        long[] times = timesOf(row);
        Found found = new Found(addresses, null, true).namedAs(named);
        String key = mediaKey(at);
        String thread = null;
        String id = null;
        long apart = NO_GAP;
        long nearest = NO_GAP;
        synchronized (LOOKED) {
            // Messenger looks a row up again each time it draws its notification, and the first time already paired it.
            if (PAIRED.contains(words)) return;
            String[] before = WENT_WITH.get(key);
            if (before != null) {
                // The same media with the row's texts changed: its own message's again, in case the first try missed it.
                thread = before[0];
                id = before[1];
            } else {
                for (String word : words) {
                    thread = WAITING.remove(word);
                    if (thread != null) {
                        id = word;
                        break;
                    }
                }
            }
            if (id == null) {
                // On a phone the row's ids are never the message's, so the closest time within reach is its message.
                for (Map.Entry<String, String> waiting : WAITING.entrySet()) {
                    long distance = gap(TIMES.get(waiting.getKey()), times);
                    if (distance < nearest) {
                        nearest = distance;
                        id = waiting.getKey();
                    }
                }
                if (nearest <= PAIR_WITHIN_MS) {
                    thread = WAITING.remove(id);
                    apart = nearest;
                } else {
                    id = null;
                }
            }
            if (id == null) {
                LOOKED.removeIf(held -> held.words.equals(words));
                if (LOOKED.size() >= MAX_HELD) LOOKED.removeFirst();
                LOOKED.addLast(new Looked(words, times, found, key));
            } else {
                TIMES.remove(id);
                PAIRED.add(words);
                WENT_WITH.put(key, new String[] {thread, id});
            }
        }
        if (id == null) {
            StringBuilder shapes = new StringBuilder();
            for (String word : words) {
                if (shapes.length() > 0) shapes.append(", ");
                shapes.append(wordShape(word));
            }
            // Only how far apart the times are, never a time itself.
            android.util.Log.i("HushMessenger", "message_log: an encrypted chat's media was looked up before its message, "
                + "held (its row names " + shapes + "; " + (nearest == NO_GAP ? "no waiting message has a time to compare"
                : "the nearest waiting message is " + nearest + " ms off") + ")");
            return;
        }
        android.util.Log.i("HushMessenger", "message_log: an encrypted chat's looked-up media goes with its message"
            + (apart == NO_GAP ? "" : " (paired by its time, " + apart + " ms apart)"));
        keep(thread, id, found);
    }

    /**
     * Message [id] in [thread] was logged with no media found on it. A lookup that already named it, or whose time is
     * within reach of the message's, is kept with it now; otherwise the message waits for one.
     */
    static void waitFor(String thread, String id) {
        if (thread == null || id == null || id.isEmpty() || !keptAny()) return;
        Found found;
        long apart = NO_GAP;
        synchronized (LOOKED) {
            found = takeLookedUp(id);
            if (found == null) {
                Looked near = null;
                long nearest = NO_GAP;
                for (Looked held : LOOKED) {
                    if (wentWithAnother(held.key, thread, id)) continue;
                    long distance = gap(TIMES.get(id), held.times);
                    // Newest first among equals, the way takeLookedUp reads them.
                    if (distance <= nearest) {
                        nearest = distance;
                        near = held;
                    }
                }
                if (near != null && nearest <= PAIR_WITHIN_MS) {
                    LOOKED.remove(near);
                    PAIRED.add(near.words);
                    found = near.found;
                    apart = nearest;
                }
            }
            if (found == null) {
                WAITING.remove(id);
                // The second copy of a message that has its media waits for nothing, so it can't take the next one's.
                if (hasLookedUp(thread, id)) TIMES.remove(id);
                else WAITING.put(id, thread);
            } else {
                TIMES.remove(id);
                WENT_WITH.put(mediaKey(found.addresses[found.addresses.length - 1]), new String[] {thread, id});
            }
        }
        if (found == null) return;
        android.util.Log.i("HushMessenger", "message_log: an encrypted chat's message takes the media looked up for it"
            + (apart == NO_GAP ? "" : " (paired by its time, " + apart + " ms apart)"));
        keep(thread, id, found);
    }

    /** The in-app address of the file [file] names on the attachment numbered [pk], or null when either is missing. */
    private static String ownAddress(String pk, String file) {
        Context context = Settings.appContext;
        if (context == null || pk == null || pk.isEmpty() || file == null || file.isEmpty()) return null;
        for (int i = 0; i < pk.length(); i++) if (pk.charAt(i) < '0' || pk.charAt(i) > '9') return null;
        return new Uri.Builder().scheme("content").authority(context.getPackageName() + IN_APP_SERVER).appendPath(pk)
            .appendPath(file).build().toString();
    }

    /** Takes the newest held lookup whose row names [id], or null when none does. */
    static Found takeLookedUp(String id) {
        synchronized (LOOKED) {
            for (java.util.Iterator<Looked> newest = LOOKED.descendingIterator(); newest.hasNext(); ) {
                Looked held = newest.next();
                if (!held.words.contains(id)) continue;
                newest.remove();
                PAIRED.add(held.words);
                return held.found;
            }
            return null;
        }
    }

    /** Every text [row] holds. Only its fields' values are read, in the order its class declares them. */
    private static java.util.Set<String> wordsOf(Object row) {
        java.util.Set<String> words = new java.util.LinkedHashSet<>();
        try {
            for (Field field : textFields(row.getClass())) {
                Object value = field.get(row);
                if (value instanceof String && !((String) value).isEmpty()) words.add((String) value);
            }
        } catch (IllegalAccessException sealed) {
            words.clear();
        }
        return words;
    }

    /** Forgets every held address, lookup and waiting message, and the clip in hand, for tests. */
    static void forgetHeld() {
        HELD.clear();
        CLIP.remove();
        TRYING_AGAIN.clear();
        STILLS.clear();
        BY_LOOKUP.clear();
        MISS.remove();
        synchronized (LOOKED) {
            LOOKED.clear();
            WAITING.clear();
            TIMES.clear();
            PAIRED.clear();
            WENT_WITH.clear();
        }
    }

    /** Every address [video] carries that's the message's own, or null when it carries none. */
    private static String[] addressesOn(Object video) throws Exception {
        List<String> found = new ArrayList<>();
        for (Field field : video.getClass().getDeclaredFields()) {
            if (!URI.equals(field.getType().getName())) continue;
            field.setAccessible(true);
            String address = signed(field.get(video));
            if (address != null && !found.contains(address)) found.add(address);
        }
        return found.isEmpty() ? null : found.toArray(new String[0]);
    }

    /** The address [held] points at, when it's the signed one the message came with. A file on the phone is left alone. */
    private static String signed(Object held) {
        if (held == null) return null;
        String url = held.toString();
        return url.startsWith("https://") ? url : null;
    }

    /**
     * The biggest picture [image] offers. Messenger hands over maps of the same photo at several sizes, each address with
     * its width and height against it, so the log keeps the one closest to what was sent rather than a preview of it.
     */
    private static String largest(Object image) throws Exception {
        String best = null;
        long widest = -1;
        for (Field field : image.getClass().getDeclaredFields()) {
            if (!IMAGE_MAP.equals(field.getType().getName())) continue;
            field.setAccessible(true);
            Object map = field.get(image);
            if (map == null) continue;
            Object sizes = only(map, Map.class);
            if (!(sizes instanceof Map)) continue;
            for (Object value : ((Map<?, ?>) sizes).values()) {
                if (value == null || !IMAGE_URL.equals(value.getClass().getName())) continue;
                Object held = only(value, String.class.getName());
                String address = held != null && inApp(held.toString()) ? held.toString() : signed(held);
                if (address == null) continue;
                long area = area(value);
                if (area <= widest) continue;
                widest = area;
                best = address;
            }
        }
        return best;
    }

    /** The pixels of the picture at an address, from the two numbers beside it, or 0 when it doesn't say. */
    private static long area(Object imageUrl) throws Exception {
        long area = 1;
        int numbers = 0;
        for (Field field : imageUrl.getClass().getDeclaredFields()) {
            if (field.getType() != int.class) continue;
            field.setAccessible(true);
            area *= Math.max(0, field.getInt(imageUrl));
            numbers++;
        }
        return numbers == 0 ? 0 : area;
    }

    /** The value of [holder]'s one field declared as [type], or null when it has none, several, or that one is null. */
    private static Object only(Object holder, String type) throws Exception {
        Object found = null;
        for (Field field : holder.getClass().getDeclaredFields()) {
            if (!type.equals(field.getType().getName())) continue;
            if (found != null) return null;
            field.setAccessible(true);
            found = field.get(holder);
            if (found == null) return null;
        }
        return found;
    }

    /** The same by what the field can hold rather than what it's declared as, for a map behind a narrower type. */
    private static Object only(Object holder, Class<?> type) throws Exception {
        Object found = null;
        for (Field field : holder.getClass().getDeclaredFields()) {
            if (!type.isAssignableFrom(field.getType())) continue;
            if (found != null) return null;
            field.setAccessible(true);
            found = field.get(holder);
            if (found == null) return null;
        }
        return found;
    }

    /**
     * Fetches the file at [found] for message [id] in [thread] and seals it, then points the message's entry at it. The
     * fetch waits its turn behind any other, and a failure leaves the message logged without its media.
     */
    static void keep(String thread, String id, Found found) {
        if (thread == null || id == null || id.isEmpty() || found == null) return;
        try {
            fetchOn.execute(() -> keepNow(thread, id, found));
            // An album's other photos come after its first, in order, on the same thread.
            for (int i = 0; i < found.more.length; i++) {
                Found photo = found.more[i];
                int part = i + 1;
                fetchOn.execute(() -> keepAnotherPicture(thread, id, photo, part));
            }
        } catch (RuntimeException rejected) {
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't set up a message's download", rejected);
        }
    }

    /**
     * Fetches the photo at [found], the [part]th of an album after its first, and seals it beside the others its
     * message's entry keeps. Returns the name it's kept under, or "" when it couldn't be kept.
     */
    static String keepAnotherPicture(String thread, String id, Found found, int part) {
        Context context = Settings.appContext;
        if (context == null || found == null || !kept(PHOTO)) return "";
        try {
            String name = name(thread, id, PHOTO, part);
            File kept = MessageLogMedia.file(context, name);
            // The second notification for one message hands its album over again.
            if (kept == null || !kept.isFile()) {
                Fetched got = fetch(found);
                if (got == null || got.media == null || got.media.length > max(PHOTO)) return "";
                return MessageLogMedia.put(context, name, got.media, () -> MessageLog.attachAnotherPicture(thread, id, name)) ? name : "";
            }
            MessageLog.attachAnotherPicture(thread, id, name);
            return name;
        } catch (Throwable failure) {
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't keep an album's photo in the log", failure);
            return "";
        }
    }

    /** {@link #keep} on the calling thread. Returns the name it sealed the file under, or "". */
    static String keepNow(String thread, String id, Found found) {
        return keepOnTry(thread, id, found, 0);
    }

    /** {@link #keepNow} on its [attempt]th try, counting from 0. A try that sets up another doesn't end the wait. */
    private static String keepOnTry(String thread, String id, Found found, int attempt) {
        boolean again = false;
        try {
            String[] next = new String[1];
            String name = keepTried(thread, id, found, attempt, next);
            again = next[0] != null;
            return name;
        } finally {
            if (attempt > 0 && !again) TRYING_AGAIN.remove(tryKey(thread, id));
        }
    }

    /** What a message waiting for another try is known by. */
    private static String tryKey(String thread, String id) {
        return thread + (char) 0 + id;
    }

    /**
     * The body of {@link #keepOnTry}. In-app media that can't be read yet is set up for another try, which [again]
     * reports by holding a non-null value.
     */
    private static String keepTried(String thread, String id, Found found, int attempt, String[] again) {
        Context context = Settings.appContext;
        if (context == null || found == null || (found.kind != null && !kept(found.kind))) return "";
        String key = tryKey(thread, id);
        if (found.lookedUp) BY_LOOKUP.put(key, true);
        try {
            // Messenger builds one message's notification twice, from the push and again from the sync, and the second
            // reaches here with the same name. One fetch is enough. Media read from inside the app can only be named
            // once it's read, so that check waits until then.
            if (found.kind != null) {
                String name = name(thread, id, found.kind);
                File kept = MessageLogMedia.file(context, name);
                if (kept != null && kept.isFile()) return name;
            }
            // A looked-up message logged twice is handed its address twice, and a file kept the first time is its file.
            if (found.lookedUp) {
                for (String kind : new String[] {VIDEO, AUDIO, PHOTO}) {
                    if (!kept(kind)) continue;
                    String name = name(thread, id, kind);
                    File kept = MessageLogMedia.file(context, name);
                    if (kept == null || !kept.isFile()) continue;
                    MessageLog.attachLookedUp(thread, id, name, kind);
                    return name;
                }
            }
            Fetched got = fetch(found);
            if (got != null && got.address != null) {
                // Only a video is kept at this size. Its thread says how it went, so this try isn't over yet.
                if (!kept(VIDEO) || AUDIO.equals(found.named) || (found.kind != null && !VIDEO.equals(found.kind))) {
                    android.util.Log.i("HushMessenger", "message_log: a file too big for anything but a video isn't kept");
                    return "";
                }
                if (attempt == 0) holdStill(key, found);
                String address = got.address;
                carryOn.execute(() -> carry(thread, id, found, address, attempt));
                again[0] = key;
                return "";
            }
            byte[] media = got == null ? null : got.media;
            // Media whose kind was known is only here again for a video that stopped coming part of the way.
            if (media == null && (found.kind == null || attempt > 0)) {
                boolean past = PAST.equals(MISS.get());
                if (attempt == 0) holdStill(key, found);
                if (!past) again[0] = tryAgain(thread, id, found, attempt);
                // The last try, or a video past what's kept: the picture it arrived behind is better than nothing.
                if (again[0] == null && (past || attempt > 0)) media = STILLS.remove(key);
            }
            return media == null ? "" : keepWhole(context, thread, id, found, media, attempt);
        } catch (Throwable failure) {
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't keep a message's media in the log", failure);
            return "";
        }
    }

    /** Seals [media], read for message [id] on try [attempt], and points its entry at it. Returns the name it has, or "". */
    private static String keepWhole(Context context, String thread, String id, Found found, byte[] media, int attempt) throws Exception {
        String key = tryKey(thread, id);
        STILLS.remove(key);
        if (attempt > 0) {
            android.util.Log.i("HushMessenger", "message_log: an encrypted chat's media was there on try " + (attempt + 1));
        }
        String kind = found.kind != null ? found.kind : kindOf(media);
        if (kind == null) {
            // Only its opening bytes, which name the file's format and nothing in it.
            android.util.Log.i("HushMessenger", "message_log: media read from inside the app or a lookup isn't a "
                + "photo, video or voice clip (it opens with " + opening(media) + ")");
            return "";
        }
        if (!kept(kind) || media.length > max(kind)) return "";
        String name = name(thread, id, kind);
        File kept = MessageLogMedia.file(context, name);
        if (found.kind == null && kept != null && kept.isFile()) {
            if (byLookup(found, key)) MessageLog.attachLookedUp(thread, id, name, kind);
            return name;
        }
        return MessageLogMedia.put(context, name, media, () -> attach(thread, id, name, kind, found)) ? name : "";
    }

    /** Whether Messenger's lookup named [found], or another copy of its message's media. */
    private static boolean byLookup(Found found, String key) {
        return found.lookedUp || BY_LOOKUP.containsKey(key);
    }

    /** Points message [id]'s entry at its file. One that already has its media keeps it, and the next write drops the file. */
    private static void attach(String thread, String id, String name, String kind, Found found) {
        if (byLookup(found, tryKey(thread, id))) MessageLog.attachLookedUp(thread, id, name, kind);
        else MessageLog.attachNow(thread, id, name, kind);
    }

    /**
     * Carries the video at [address], found on try [attempt], into the log a part at a time. One that stops coming part of
     * the way is asked for again like one that wasn't there, and one that can't be had leaves its preview picture.
     */
    private static void carry(String thread, String id, Found found, String address, int attempt) {
        Context context = Settings.appContext;
        String key = tryKey(thread, id);
        boolean again = false;
        try {
            if (context == null || !kept(VIDEO)) return;
            String name = name(thread, id, VIDEO);
            File kept = MessageLogMedia.file(context, name);
            if (kept != null && kept.isFile()) {
                // The message's other copy brought it.
                attach(thread, id, name, VIDEO, found);
                return;
            }
            String why = carryInto(context, name, address, () -> attach(thread, id, name, VIDEO, found));
            if (why == null) {
                STILLS.remove(key);
                return;
            }
            android.util.Log.i("HushMessenger", "message_log: a video that goes in a part at a time wasn't kept (" + why + ")");
            boolean over = PAST.equals(why) || NOT_A_VIDEO.equals(why);
            if (!over) {
                MISS.set(why);
                again = tryAgain(thread, id, found, attempt) != null;
                // With none set up on the first try, the message's other copy has one coming.
                if (again || attempt == 0) return;
            }
            byte[] still = STILLS.remove(key);
            if (still == null) still = preview(found);
            if (still != null) keepWhole(context, thread, id, found, still, 0);
        } catch (Throwable failure) {
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't keep a video in the log", failure);
        } finally {
            if (attempt > 0 && !again) TRYING_AGAIN.remove(key);
        }
    }

    /** {@link #carry}'s copying. Returns null once the file is in the log, or why it isn't. */
    private static String carryInto(Context context, String name, String address, Runnable attach) throws Exception {
        try (InputStream in = stream.open(address); MessageLogMedia.Incoming file = MessageLogMedia.incoming(context)) {
            Tracks tracks = new Tracks();
            byte[] buffer = new byte[Tracks.MOST];
            long size = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                size += read;
                if (size > MAX_VIDEO_BYTES) return PAST;
                tracks.add(buffer, read);
                if (tracks.started() && !tracks.film()) return NOT_A_VIDEO;
                file.write(buffer, 0, read);
            }
            if (!tracks.video()) return NOT_A_VIDEO;
            if (file.place(name, attach)) {
                android.util.Log.i("HushMessenger", "message_log: a video of " + (size >> 20) + " MB is in the log");
            }
            // Cleared while it was coming in, its message went with the rest and there's nothing to keep it for.
            return null;
        } catch (IOException stopped) {
            // Only the kind of failure: its text can name where the file was.
            return stopped.getClass().getSimpleName();
        }
    }

    /** Holds the preview picture of a video whose file isn't there yet, for when it never is. */
    private static void holdStill(String key, Found found) {
        if (!VIDEO.equals(found.named) || STILLS.containsKey(key)) return;
        byte[] still = preview(found);
        if (still != null) STILLS.put(key, still);
    }

    /** The preview picture [found] arrived behind, or null when it has none, it's gone or photos aren't kept. */
    private static byte[] preview(Found found) {
        String last = found.addresses[found.addresses.length - 1];
        if (found.addresses.length < 2 || !inApp(last) || !kept(PHOTO)) return null;
        String why = MISS.get();
        byte[] still = openInApp.apply(last);
        // Why the video itself wasn't there is still what there is to say.
        MISS.set(why);
        return still == null || still.length == 0 || still.length > MAX_STILL_BYTES ? null : still;
    }

    /**
     * Sets up another try at in-app media nothing could be read from on try [attempt], unless its message already has
     * one coming, too many are waiting, or the tries are used up. Returns a non-null value when one is set up.
     */
    private static String tryAgain(String thread, String id, Found found, int attempt) {
        String why = MISS.get();
        String reason = why == null ? "nothing came back" : why;
        String key = tryKey(thread, id);
        long[] waits = VIDEO.equals(found.named) || VIDEO.equals(found.kind) ? VIDEO_TRY_AGAIN_MS : TRY_AGAIN_MS;
        if (attempt >= waits.length) {
            android.util.Log.i("HushMessenger", "message_log: an encrypted chat's media still couldn't be read after "
                + (attempt + 1) + " tries (" + reason + "), so its entry keeps the words alone");
            return null;
        }
        if (attempt == 0) {
            synchronized (TRYING_AGAIN) {
                // The push and the sync copy of one message both get here, and one wait is enough for the two.
                long now = System.currentTimeMillis();
                TRYING_AGAIN.values().removeIf(until -> until < now);
                if (TRYING_AGAIN.containsKey(key) || TRYING_AGAIN.size() >= MAX_TRYING) return null;
                TRYING_AGAIN.put(key, now + TRYING_AGAIN_FOR_MS);
            }
            android.util.Log.i("HushMessenger", "message_log: an encrypted chat's media can't be read yet (" + reason
                + "), asking again shortly");
        }
        int next = attempt + 1;
        tryAgainAfter.accept(() -> keepOnTry(thread, id, found, next), waits[attempt]);
        return key;
    }

    /** The first bytes of [media] as hex, at most twelve. */
    private static String opening(byte[] media) {
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < Math.min(12, media.length); i++) hex.append(String.format(java.util.Locale.ROOT, "%02x", media[i] & 0xFF));
        return hex.toString();
    }

    /**
     * The name a [kind] of media for this message is kept under. A photo takes the name the notification's own preview
     * would have taken, so whichever arrives first is the one picture that message has.
     */
    static String name(String thread, String id, String kind) {
        String of = thread + '\u0000' + id;
        return MessageLog.digest(kind.isEmpty() ? of : of + '\u0000' + kind);
    }

    /** The name the [part]th of an album's photos after its first is kept under. The first, part 0, has the plain one. */
    static String name(String thread, String id, String kind, int part) {
        if (part == 0) return name(thread, id, kind);
        return MessageLog.digest(thread + '\u0000' + id + '\u0000' + kind + '\u0000' + part);
    }

    /** The largest a [kind] of media can be and still be kept. */
    static int max(String kind) {
        return AUDIO.equals(kind) ? MAX_AUDIO_BYTES : VIDEO.equals(kind) ? MAX_VIDEO_BYTES : MAX_PHOTO_BYTES;
    }

    /** What was at an address: the file, or only the address again for one too big to hold in memory. */
    private static final class Fetched {
        final byte[] media;
        final String address;

        Fetched(byte[] media, String address) {
            this.media = media;
            this.address = address;
        }
    }

    /**
     * The media for [found], or null with {@link #MISS} saying why. Where the server wouldn't say how big either of a
     * video's addresses is, both are fetched and the bigger one wins, since that's the only thing left that tells a video
     * from its own thumbnail. Media with no kind yet is read from the first of its addresses that answers, since they're in
     * order, best first: from inside the app, or downloaded when the lookup gave a server's address.
     */
    private static Fetched fetch(Found found) {
        if (found.kind == null) {
            boolean past = false;
            for (String each : found.addresses) {
                // A video's other address is its preview picture's, which is on the phone well before the video is. Taken
                // here it would be all the log ever kept of it.
                if (found.named != null && each != found.addresses[0]) break;
                Fetched got = fetch(each, onWeb(each));
                if (got != null) return got;
                past |= PAST.equals(MISS.get());
            }
            if (past) MISS.set(PAST);
            return null;
        }
        String address = pick(found);
        if (address != null) return fetch(address, true);
        Fetched best = null;
        for (String each : found.addresses) {
            Fetched got = fetch(each, true);
            if (got == null) continue;
            // A thumbnail is never too big to hold, so this one is the video.
            if (got.address != null) return got;
            if (best == null || got.media.length > best.media.length) best = got;
        }
        return best;
    }

    private static Fetched fetch(String address, boolean web) {
        MISS.remove();
        byte[] media = web ? download.apply(address) : openInApp.apply(address);
        if (media != null && media.length > 0) return new Fetched(media, null);
        if (BIG.equals(MISS.get())) return new Fetched(null, address);
        if (web && MISS.get() == null) MISS.set("the server didn't send it");
        return null;
    }

    /**
     * Which of [found]'s addresses to fetch. One is the answer where there's one. Where there are two, a video's own and
     * its thumbnail's, the server is asked how big each is: a thumbnail is a fraction of its video, so the bigger one is
     * the video. Null means nothing answered. Runs on the fetcher's thread, since it asks over the network.
     */
    static String pick(Found found) {
        if (found.addresses.length == 1) return found.address();
        String best = null;
        long biggest = -1;
        for (String address : found.addresses) {
            long length = measure.applyAsLong(address);
            if (length <= biggest) continue;
            biggest = length;
            best = address;
        }
        return best;
    }

    /** How many bytes the server says are at [address], or -1 when it won't say. */
    private static long length(String address) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(address).openConnection();
            connection.setRequestMethod("HEAD");
            connection.setInstanceFollowRedirects(true);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return -1;
            return connection.getContentLengthLong();
        } catch (Exception unreachable) {
            return -1;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** Asks a server for the file at [address]. */
    private static HttpURLConnection connect(String address) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        return connection;
    }

    /**
     * The bytes at [address], or null when the server doesn't send one file or it's too big to hold ({@link #tooBig}). The
     * kind's own cap follows.
     */
    private static byte[] get(String address) {
        HttpURLConnection connection = null;
        try {
            connection = connect(address);
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            if (tooBig(connection.getContentLengthLong())) return null;
            try (InputStream in = connection.getInputStream()) {
                return readCapped(in);
            }
        } catch (Exception unreachable) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /**
     * The bytes Messenger serves from inside the app at [address], or null when it can't find the file or it's too big to
     * hold ({@link #tooBig}). Its server answers only a typed open, the way Messenger's own screens ask, so that's how it's
     * asked. It may wait a few seconds on Messenger's store, which is fine on the fetcher's thread.
     */
    private static byte[] readInApp(String address) {
        Context context = Settings.appContext;
        if (context == null) return null;
        try (AssetFileDescriptor file = context.getContentResolver()
                .openTypedAssetFileDescriptor(Uri.parse(address), "*/*", null)) {
            if (file == null) {
                MISS.set("no file");
                return null;
            }
            if (tooBig(file.getLength())) return null;
            try (InputStream in = file.createInputStream()) {
                byte[] media = readCapped(in);
                if (media != null && media.length == 0) MISS.set("empty");
                return media;
            }
        } catch (Exception unreadable) {
            // Only the kind of failure: its text names where Messenger keeps the file.
            MISS.set(unreadable.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Whether a file of [length] bytes is too big to hold in memory. Says so in {@link #MISS}: {@link #BIG} for one that can
     * still be carried over, {@link #PAST} for one the log doesn't keep or the phone has no room for.
     */
    private static boolean tooBig(long length) {
        if (length <= MAX_IN_MEMORY_BYTES) return false;
        Context context = Settings.appContext;
        boolean past = length > MAX_VIDEO_BYTES || (context != null && length > MessageLogMedia.limit(context, 0));
        MISS.set(past ? PAST : BIG);
        return true;
    }

    /** All of [in], or null once it's too big to hold. */
    private static byte[] readCapped(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            if (tooBig(out.size())) return null;
        }
        return out.toByteArray();
    }

    /** Opens the file at [address] to be read a little at a time. Closing it lets go of the connection as well. */
    private static InputStream open(String address) throws IOException {
        if (!onWeb(address)) {
            Context context = Settings.appContext;
            AssetFileDescriptor file = context == null ? null
                : context.getContentResolver().openTypedAssetFileDescriptor(Uri.parse(address), "*/*", null);
            if (file == null) throw new FileNotFoundException("no file");
            return file.createInputStream();
        }
        HttpURLConnection connection = connect(address);
        boolean opened = false;
        try {
            int answer = connection.getResponseCode();
            if (answer != HttpURLConnection.HTTP_OK) throw new IOException("the server answered " + answer);
            InputStream in = new FilterInputStream(connection.getInputStream()) {
                @Override public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        connection.disconnect();
                    }
                }
            };
            opened = true;
            return in;
        } finally {
            if (!opened) connection.disconnect();
        }
    }

    /**
     * What [media] is, read off its opening bytes, for a file nothing else describes: PHOTO for a picture, VIDEO or AUDIO
     * for an MP4 or WebM by the tracks it holds, AUDIO for an Ogg clip, or null for anything else, which isn't kept.
     */
    static String kindOf(byte[] media) {
        if (startsAt(media, 0, 0xFF, 0xD8, 0xFF) || startsAt(media, 0, 0x89, 'P', 'N', 'G')
            || startsAt(media, 0, 'G', 'I', 'F', '8') || (startsAt(media, 0, 'R', 'I', 'F', 'F') && startsAt(media, 8, 'W', 'E', 'B', 'P'))) {
            return PHOTO;
        }
        if (startsAt(media, 4, 'f', 't', 'y', 'p')) return mp4(media) ? trackKind(media) : PHOTO;
        if (webm(media)) return VIDEO;
        if (startsAt(media, 0, 'O', 'g', 'g', 'S') || startsAt(media, 0, 'f', 'L', 'a', 'C') || startsAt(media, 0, '#', '!', 'A', 'M', 'R')
            || (startsAt(media, 0, 'R', 'I', 'F', 'F') && startsAt(media, 8, 'W', 'A', 'V', 'E'))) return AUDIO;
        // MP3, with its tags first or not, and AAC, which both open a frame with eleven bits set and a version and layer.
        if (startsAt(media, 0, 'I', 'D', '3')) return AUDIO;
        if (media != null && media.length > 1 && (media[0] & 0xFF) == 0xFF) {
            int frame = media[1] & 0xFF;
            if ((frame & 0xE0) == 0xE0 && (frame & 0x18) != 0x08 && frame < 0xFE) return AUDIO;
        }
        return null;
    }

    /** An MP4, going by how it opens, rather than a HEIC or AVIF picture, which opens the same way. */
    private static boolean mp4(byte[] media) {
        return startsAt(media, 4, 'f', 't', 'y', 'p') && !startsAt(media, 8, 'h', 'e', 'i', 'c') && !startsAt(media, 8, 'h', 'e', 'i', 'x')
            && !startsAt(media, 8, 'm', 'i', 'f', '1') && !startsAt(media, 8, 'a', 'v', 'i', 'f');
    }

    private static boolean webm(byte[] media) {
        return startsAt(media, 0, 0x1A, 0x45, 0xDF, 0xA3);
    }

    /** VIDEO when an MP4 holds a picture track, AUDIO when its tracks are all sound, the way a voice clip's are. */
    private static String trackKind(byte[] media) {
        int tracks = tracks(media, media.length);
        return (tracks & PICTURE_TRACK) == 0 && (tracks & SOUND_TRACK) != 0 ? AUDIO : VIDEO;
    }

    private static final int PICTURE_TRACK = 1, SOUND_TRACK = 2;
    /** From a track's tag to the end of its kind, the twelve bytes between included. */
    private static final int TRACK_BYTES = 16;

    /**
     * The tracks the first [count] bytes of an MP4's [media] name. Each names its kind eight bytes past its handler's tag,
     * wherever in the file the tracks are listed.
     */
    private static int tracks(byte[] media, int count) {
        int found = 0;
        for (int at = 0; at + TRACK_BYTES <= count; at++) {
            if (media[at] != 'h' || !startsAt(media, at, 'h', 'd', 'l', 'r')) continue;
            if (startsAt(media, at + 12, 'v', 'i', 'd', 'e')) found |= PICTURE_TRACK;
            if (startsAt(media, at + 12, 's', 'o', 'u', 'n')) found |= SOUND_TRACK;
        }
        return found;
    }

    /** Whether a file is a video, told as it goes by and never all there at once, the way {@link #kindOf} tells one that is. */
    static final class Tracks {
        /** The most that's added at once. */
        static final int MOST = 64 * 1024;
        private static final int OPENING = 12;
        private final byte[] opening = new byte[OPENING];
        private int opened;
        /** What was added last, behind the end of what was before it, where a track can be cut in two. */
        private final byte[] window = new byte[TRACK_BYTES - 1 + MOST];
        private int behind;
        private int found;

        void add(byte[] chunk, int count) {
            int some = Math.min(count, OPENING - opened);
            System.arraycopy(chunk, 0, opening, opened, some);
            opened += some;
            System.arraycopy(chunk, 0, window, behind, count);
            int filled = behind + count;
            found |= tracks(window, filled);
            behind = Math.min(filled, TRACK_BYTES - 1);
            System.arraycopy(window, filled - behind, window, 0, behind);
        }

        /** Whether enough went by to say how the file opens. */
        boolean started() {
            return opened == OPENING;
        }

        /** Whether it opens the way a video does. */
        boolean film() {
            return mp4(opening) || webm(opening);
        }

        /** Whether it's a video, once all of it went by. */
        boolean video() {
            return webm(opening) || (mp4(opening) && ((found & PICTURE_TRACK) != 0 || (found & SOUND_TRACK) == 0));
        }
    }

    /** Whether [media] holds [expected] at [at]. */
    private static boolean startsAt(byte[] media, int at, int... expected) {
        if (media == null || at < 0 || media.length < at + expected.length) return false;
        for (int i = 0; i < expected.length; i++) {
            if ((media[at + i] & 0xFF) != expected[i]) return false;
        }
        return true;
    }
}
