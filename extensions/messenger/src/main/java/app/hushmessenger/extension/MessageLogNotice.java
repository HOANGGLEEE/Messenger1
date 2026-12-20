package app.hushmessenger.extension;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.Build;
import java.util.List;

/**
 * Says so when a message the log kept is unsent, with Tell me when a message is unsent on. Messenger takes an unsent
 * message off its own notification without a word, so the only sign of it was the mark in the log. The notice names who
 * unsent it and shows what it said, with the photo when the log kept one, and a tap opens the log on that chat's unsent
 * messages.
 */
final class MessageLogNotice {
    private MessageLogNotice() {}

    static final String KEY = "message_log_notify_unsent";
    static final String CHANNEL = "hush_unsent_messages";
    /** Every notice carries this tag, with its message's id for a number, so each message gets its own. */
    static final String TAG = "hush_unsent";
    /** The longest side of the photo a notice carries. Android shows it smaller still, so more would only be more to hand over. */
    static final int MAX_PHOTO_PX = 1024;

    /** Whether notices are asked for: the log on and usable, and the switch under it on. */
    static boolean wanted() {
        SharedPreferences prefs = Settings.preferences;
        return prefs != null && prefs.getBoolean(KEY, false) && Settings.wouldUse(MessageLog.KEY);
    }

    /**
     * Who sent the message on [line] and the group it's in, read while Messenger's notification still shows it, for a
     * message the log hasn't named yet. Null when notices aren't wanted or the line is gone.
     */
    static String[] names(ChatNotifications.Line line) {
        if (line == null || !wanted()) return null;
        try {
            Notification shown = line.shown.getNotification();
            String sender = line.sender != null ? line.sender : ChatNotifications.sender(shown, line.text, line.shown.getTag());
            return new String[] {sender, ChatNotifications.conversation(shown)};
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * Posts the notice for [entry], just marked unsent. [names] are {@link #names} for it, used where the entry has none
     * of its own yet. A chat that doesn't notify gets none.
     */
    // Lint reads the extension's own manifest; this posts from Messenger's process, with the grant checked first.
    @SuppressLint("NotificationPermission")
    static void unsent(Context context, MessageLog.Entry entry, String[] names) {
        try {
            if (context == null || entry == null || !wanted() || QuietChats.isQuiet(entry.thread)) return;
            if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) return;
            SettingsText text = new SettingsText(context);
            manager.createNotificationChannel(new NotificationChannel(CHANNEL, text.get("message_log_unsent_channel"),
                NotificationManager.IMPORTANCE_DEFAULT));
            String body = !entry.text.isEmpty() ? entry.text : text.get(entry.attachment ? "message_log_attachment" : "message_log_no_text");
            Notification.Builder notice = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title(text, entry, names))
                .setContentText(body)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setLocalOnly(true)
                .setShowWhen(true)
                .setContentIntent(PendingIntent.getActivity(context, entry.thread.hashCode(), opens(context, entry.thread),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            Bitmap photo = photo(context, entry);
            if (photo == null) notice.setStyle(new Notification.BigTextStyle().bigText(body));
            // Small beside the words while the notice is closed, and the whole photo once it's pulled open.
            else notice.setLargeIcon(photo).setStyle(new Notification.BigPictureStyle().bigPicture(photo)
                .bigLargeIcon((Bitmap) null).setSummaryText(body));
            manager.notify(TAG, entry.id.isEmpty() ? (int) entry.time : entry.id.hashCode(), notice.build());
            Settings.activeAt.put(MessageLog.KEY, System.currentTimeMillis());
        } catch (RuntimeException error) {
            // The log's own mark is there all the same.
            Settings.hookFailedPrivately(MessageLog.KEY, "Couldn't say a message was unsent", error);
        }
    }

    /**
     * The photo the log kept for [entry], the first of an album, no bigger than {@link #MAX_PHOTO_PX} a side. Null when
     * it kept none, kept a voice message or a video, or the photo can't be read, and the notice then goes out as words.
     */
    static Bitmap photo(Context context, MessageLog.Entry entry) {
        try {
            if (!entry.mediaType.isEmpty()) return null;
            List<String> kept = entry.mediaNames();
            if (kept.isEmpty()) return null;
            Bitmap photo = MessageLogMedia.picture(context, kept.get(0), MAX_PHOTO_PX / 2);
            if (photo == null) return null;
            int longest = Math.max(photo.getWidth(), photo.getHeight());
            if (longest <= MAX_PHOTO_PX) return photo;
            // A tall photo is still too long after it's decoded to a width.
            float scale = (float) MAX_PHOTO_PX / longest;
            return Bitmap.createScaledBitmap(photo, Math.max(1, Math.round(photo.getWidth() * scale)),
                Math.max(1, Math.round(photo.getHeight() * scale)), true);
        } catch (Exception | OutOfMemoryError unreadable) {
            return null;
        }
    }

    /** "Ana unsent a message", "Ana in Climbing unsent a message", or just that one was when nobody is named. */
    static String title(SettingsText text, MessageLog.Entry entry, String[] names) {
        String sender = !entry.sender.isEmpty() ? entry.sender : names == null || names[0] == null ? "" : names[0];
        String chat = !entry.chat.isEmpty() ? entry.chat : !entry.sender.isEmpty() || names == null || names[1] == null ? "" : names[1];
        if (chat.equals(sender)) chat = "";
        if (sender.isEmpty() && chat.isEmpty()) return text.get("message_log_unsent_notice_unknown");
        String who = sender.isEmpty() ? chat : chat.isEmpty() ? sender : text.get("message_log_in_group", sender, chat);
        return text.get("message_log_unsent_notice", who);
    }

    /** The log, opened on [thread]'s unsent messages. */
    static Intent opens(Context context, String thread) {
        Intent intent = HostScreens.sheetIntentFor(context).putExtra(MessageLogSheet.OPEN_EXTRA, true)
            .putExtra(MessageLogSheet.UNSENT_EXTRA, true);
        if (!thread.isEmpty()) intent.putExtra(MessageLogSheet.THREAD_EXTRA, thread);
        return intent;
    }
}
