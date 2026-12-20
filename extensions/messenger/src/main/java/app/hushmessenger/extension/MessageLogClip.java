package app.hushmessenger.extension;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.view.Surface;
import java.io.IOException;

/**
 * Plays a voice clip or a video the message log kept ({@link MessageLogAttachment}). The player reads it from its sealed
 * copy, opened a part at a time in memory, so nothing is written out in the clear and a long video doesn't have to fit.
 * One plays at a time: starting another stops the one before it, and so does closing the log's sheet.
 */
final class MessageLogClip {
    private MessageLogClip() {}

    /** The clip playing now and the name it was kept under, or null when none is. Guarded by the class. */
    private static MediaPlayer playing;
    private static MediaDataSource playingFrom;
    private static String playingName;
    /** Told when playback stops, whether it ended on its own or something else started. Guarded by the class. */
    private static Runnable onStop;

    /** Whether the clip kept under [name] is the one playing. */
    static synchronized boolean playing(String name) {
        return playing != null && name != null && name.equals(playingName);
    }

    /**
     * Opens the clip kept under [name] and plays it, after stopping whatever was playing. Runs on the caller's thread,
     * never the main one, since it opens the file. [stopped] is called on that same thread when the clip ends, and the
     * answer is whether it started at all.
     */
    static boolean play(Context context, String name, Runnable stopped) {
        return play(context, name, null, null, stopped);
    }

    /**
     * The same for a video, shown on [surface]. [sized] is told the video's own width and height once they're known, so
     * the view holding the surface can take the shape of the video rather than stretching it.
     */
    static boolean play(Context context, String name, Surface surface,
                        java.util.function.BiConsumer<Integer, Integer> sized, Runnable stopped) {
        MediaDataSource clip;
        try {
            clip = MessageLogMedia.source(context, name);
        } catch (Exception unreadable) {
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't open a message's media in the log", unreadable);
            return false;
        }
        if (clip == null) return false;
        stop();
        MediaPlayer player = new MediaPlayer();
        try {
            player.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(surface == null ? AudioAttributes.CONTENT_TYPE_SPEECH : AudioAttributes.CONTENT_TYPE_MOVIE).build());
            if (surface != null) player.setSurface(surface);
            player.setDataSource(clip);
            player.setOnCompletionListener(done -> stop());
            player.setOnErrorListener((failed, what, extra) -> {
                stop();
                return true;
            });
            player.prepare();
            if (sized != null) sized.accept(player.getVideoWidth(), player.getVideoHeight());
            synchronized (MessageLogClip.class) {
                playing = player;
                playingFrom = clip;
                playingName = name;
                onStop = stopped;
            }
            player.start();
            return true;
        } catch (Throwable unplayable) {
            player.release();
            close(clip);
            Settings.hookFailedPrivately(MessageLog.KEY, "Can't play a message's media in the log", unplayable);
            return false;
        }
    }

    /** Stops whatever is playing and tells whoever started it. Safe to call when nothing is. */
    static void stop() {
        MediaPlayer player;
        MediaDataSource from;
        Runnable told;
        synchronized (MessageLogClip.class) {
            player = playing;
            from = playingFrom;
            told = onStop;
            playing = null;
            playingFrom = null;
            playingName = null;
            onStop = null;
        }
        if (player != null) {
            try {
                player.stop();
            } catch (IllegalStateException alreadyStopped) {
                // Nothing to stop.
            }
            player.release();
            close(from);
        }
        if (told != null) told.run();
    }

    /** The player closes what it read from as it's released, and closing it twice does nothing. */
    private static void close(MediaDataSource clip) {
        try {
            clip.close();
        } catch (IOException alreadyGone) {
            // Nothing was being written to it.
        }
    }
}
