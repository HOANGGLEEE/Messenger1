package app.hushmessenger.extension;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.service.notification.StatusBarNotification;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Tell me when a message is unsent: a notice for each message the log marks unsent, and none when it shouldn't say. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 36})
public class MessageLogNoticeTest {
    private static final String THREAD = "GROUP:77";
    private Application app;
    private NotificationManager manager;
    private SettingsText text;
    private java.util.function.LongConsumer retryLater;
    private Runnable drainSoon;

    @Before public void reset() {
        app = RuntimeEnvironment.getApplication();
        Settings.initialize(app);
        Settings.preferences.edit().clear().commit();
        Settings.activeAt.clear();
        CrashGuard.resetForTests();
        CrashGuard.onProcessStart(app);
        retryLater = MessageLog.retryLater;
        MessageLog.retryLater = delay -> { };
        drainSoon = MessageLog.drainSoon;
        MessageLog.drainSoon = () -> { };
        MessageLog.retry();
        MessageLog.forgetCaptures();
        QuietChats.forget();
        Settings.hookErrors.clear();
        MessageLog.vault = new MessageLogTest.SoftwareVault();
        assertTrue(MessageLog.clear());
        manager = app.getSystemService(NotificationManager.class);
        manager.cancelAll();
        text = new SettingsText(app);
        shadowOf(app).grantPermissions("android.permission.POST_NOTIFICATIONS");
        Settings.preferences.edit().putBoolean(MessageLog.KEY, true).putBoolean(MessageLogNotice.KEY, true).commit();
    }

    @After public void tidy() {
        manager.cancelAll();
        assertTrue(MessageLog.clear());
        MessageLog.retryLater = retryLater;
        MessageLog.drainSoon = drainSoon;
        MessageLog.vault = null;
    }

    private Notification only() {
        StatusBarNotification[] shown = manager.getActiveNotifications();
        assertEquals(1, shown.length);
        assertEquals(MessageLogNotice.TAG, shown[0].getTag());
        return shown[0].getNotification();
    }

    private static String title(Notification notice) {
        return String.valueOf(notice.extras.getCharSequence(Notification.EXTRA_TITLE));
    }

    private static String body(Notification notice) {
        return String.valueOf(notice.extras.getCharSequence(Notification.EXTRA_TEXT));
    }

    /** Stores [entries] as the whole log, oldest first. */
    private void stored(MessageLog.Entry... entries) throws Exception {
        MessageLog.write(app, java.util.Arrays.asList(entries));
    }

    private static MessageLog.Entry entry(String id, String text, String sender, String chat, boolean attachment) {
        // Now, so the log doesn't drop it as too old to keep.
        return new MessageLog.Entry(System.currentTimeMillis(), THREAD, text, sender, chat, id, false, attachment, "");
    }

    @Test public void anUnsentMessageIsSaidWithWhoUnsentItAndWhatItSaid() throws Exception {
        stored(entry("mid.1", "see you at 8", "Ana", "Climbing", false));
        assertTrue(MessageLog.markNow("mid.1", THREAD, "see you at 8"));
        Notification notice = only();
        assertEquals(text.get("message_log_unsent_notice", text.get("message_log_in_group", "Ana", "Climbing")), title(notice));
        assertEquals("see you at 8", body(notice));
        assertEquals(MessageLogNotice.CHANNEL, notice.getChannelId());
        assertTrue((notice.flags & Notification.FLAG_AUTO_CANCEL) != 0);
        assertEquals(text.get("message_log_unsent_channel"), manager.getNotificationChannel(MessageLogNotice.CHANNEL).getName().toString());
        // A tap opens the log on that chat's unsent messages.
        Intent opened = shadowOf(notice.contentIntent).getSavedIntent();
        assertTrue(opened.getBooleanExtra(MessageLogSheet.OPEN_EXTRA, false));
        assertTrue(opened.getBooleanExtra(MessageLogSheet.UNSENT_EXTRA, false));
        assertEquals(THREAD, opened.getStringExtra(MessageLogSheet.THREAD_EXTRA));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void theNoticeNamesWhoeverItCan() throws Exception {
        MessageLog.Entry direct = entry("mid.1", "hi", "Ana", "", false);
        assertEquals(text.get("message_log_unsent_notice", "Ana"), MessageLogNotice.title(text, direct, null));
        // A message not named yet takes the names read off Messenger's notification, and a group named like its sender is one name.
        MessageLog.Entry bare = entry("mid.2", "hi", "", "", false);
        assertEquals(text.get("message_log_unsent_notice", text.get("message_log_in_group", "Bo", "Climbing")),
            MessageLogNotice.title(text, bare, new String[] {"Bo", "Climbing"}));
        assertEquals(text.get("message_log_unsent_notice", "Bo"), MessageLogNotice.title(text, bare, new String[] {"Bo", "Bo"}));
        assertEquals(text.get("message_log_unsent_notice", "Climbing"), MessageLogNotice.title(text, bare, new String[] {null, "Climbing"}));
        assertEquals(text.get("message_log_unsent_notice_unknown"), MessageLogNotice.title(text, bare, null));
        assertEquals(text.get("message_log_unsent_notice_unknown"), MessageLogNotice.title(text, bare, new String[] {null, null}));
        // The entry's own names win.
        assertEquals(text.get("message_log_unsent_notice", "Ana"), MessageLogNotice.title(text, direct, new String[] {"Bo", "Climbing"}));
    }

    @Test public void aPhotoOrAMessageWithNoWordsSaysWhatItWas() throws Exception {
        stored(entry("mid.1", "", "Ana", "", true), entry("mid.2", "", "Ana", "", false));
        assertTrue(MessageLog.markNow("mid.1", THREAD, null));
        assertEquals(text.get("message_log_attachment"), body(only()));
        manager.cancelAll();
        assertTrue(MessageLog.markNow("mid.2", THREAD, null));
        assertEquals(text.get("message_log_no_text"), body(only()));
    }

    private static byte[] png(int width, int height) {
        Bitmap pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            pixels.eraseColor(0xFF2266AA);
            java.io.ByteArrayOutputStream file = new java.io.ByteArrayOutputStream();
            assertTrue(pixels.compress(Bitmap.CompressFormat.PNG, 100, file));
            return file.toByteArray();
        } finally { pixels.recycle(); }
    }

    /** Keeps [file] for message [id] the way the log does, and returns the name it's under. */
    private String kept(String id, byte[] file) throws Exception {
        String name = MessageLog.digest(THREAD + '\u0000' + id);
        assertTrue(MessageLogMedia.put(app, name, file, () -> { }));
        return name;
    }

    private static MessageLog.Entry photo(String id, String media, String type) {
        return new MessageLog.Entry(System.currentTimeMillis(), THREAD, "", "Ana", "", id, false, true, media, type);
    }

    private static MessageLog.Entry logged(String id) {
        for (MessageLog.Entry entry : MessageLog.entries()) if (id.equals(entry.id)) return entry;
        throw new AssertionError("Nothing logged as " + id);
    }

    private static Bitmap shownPhoto(Notification notice) {
        assertEquals(Notification.BigPictureStyle.class.getName(), notice.extras.getString(Notification.EXTRA_TEMPLATE));
        Bitmap shown = notice.extras.getParcelable(Notification.EXTRA_PICTURE);
        assertNotNull(shown);
        return shown;
    }

    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void anUnsentPhotoIsShownInItsNotice() throws Exception {
        stored(photo("mid.1", kept("mid.1", png(3000, 1500)), ""));
        assertTrue(MessageLog.markNow("mid.1", THREAD, null));
        // Handed over decoded small, in the photo's own shape.
        Bitmap handed = MessageLogNotice.photo(app, logged("mid.1"));
        assertEquals(750, handed.getWidth());
        assertEquals(375, handed.getHeight());
        Notification notice = only();
        // Android fits it to a notification itself, and it's still that photo.
        Bitmap shown = shownPhoto(notice);
        assertTrue(shown.getWidth() + " wide", shown.getWidth() > 100 && shown.getWidth() <= handed.getWidth());
        assertEquals(2.0, (double) shown.getWidth() / shown.getHeight(), 0.02);
        assertEquals(0xFF2266AA, shown.getPixel(shown.getWidth() / 2, shown.getHeight() / 2));
        // Beside the words while the notice is closed, and the words still say what it was.
        assertNotNull(notice.getLargeIcon());
        assertEquals(text.get("message_log_attachment"), body(notice));
        assertEquals(text.get("message_log_attachment"), String.valueOf(notice.extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)));
        assertEquals(text.get("message_log_unsent_notice", "Ana"), title(notice));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aTallPhotoAndAnAlbumStaySmallEnoughToHandOver() throws Exception {
        String tall = kept("mid.1", png(600, 3000)), wide = kept("mid.2", png(800, 400)), second = kept("mid.2b", png(400, 800));
        stored(photo("mid.1", tall, ""), photo("mid.2", wide + MessageLog.MEDIA_SEPARATOR + second, ""));
        // A width alone would leave a tall photo five times as long.
        Bitmap handed = MessageLogNotice.photo(app, logged("mid.1"));
        assertEquals(MessageLogNotice.MAX_PHOTO_PX, handed.getHeight());
        assertEquals(MessageLogNotice.MAX_PHOTO_PX / 5, handed.getWidth(), 1);
        assertTrue(MessageLog.markNow("mid.1", THREAD, null));
        Bitmap shown = shownPhoto(only());
        assertEquals(0.2, (double) shown.getWidth() / shown.getHeight(), 0.02);
        manager.cancelAll();
        // An album shows its first photo.
        handed = MessageLogNotice.photo(app, logged("mid.2"));
        assertEquals(800, handed.getWidth());
        assertEquals(400, handed.getHeight());
        assertTrue(MessageLog.markNow("mid.2", THREAD, null));
        shown = shownPhoto(only());
        assertEquals(2.0, (double) shown.getWidth() / shown.getHeight(), 0.02);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void withoutAPhotoToShowTheNoticeIsStillSaidInWords() throws Exception {
        String gone = MessageLog.digest(THREAD + '\u0000' + "mid.3");
        stored(
            // A voice message, a file that isn't a picture, and a photo whose file is gone.
            photo("mid.1", kept("mid.1", png(40, 40)), MessageLogAttachment.AUDIO),
            photo("mid.2", kept("mid.2", new byte[] {9, 9, 9, 9}), ""),
            photo("mid.3", gone, ""));
        for (String id : new String[] {"mid.1", "mid.2", "mid.3"}) {
            assertTrue(id, MessageLog.markNow(id, THREAD, null));
            Notification notice = only();
            assertEquals(id, Notification.BigTextStyle.class.getName(), notice.extras.getString(Notification.EXTRA_TEMPLATE));
            assertNull(id, notice.getLargeIcon());
            assertNull(id, notice.extras.getParcelable(Notification.EXTRA_PICTURE));
            manager.cancelAll();
        }
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void eachUnsentMessageGetsItsOwnNoticeAndOnlyOnce() throws Exception {
        stored(entry("mid.1", "one", "Ana", "", false), entry("mid.2", "two", "Ana", "", false));
        assertTrue(MessageLog.markNow("mid.1", THREAD, "one"));
        assertTrue(MessageLog.markNow("mid.2", THREAD, "two"));
        assertEquals(2, manager.getActiveNotifications().length);
        manager.cancelAll();
        // Messenger can say the same unsend twice, and a message the log doesn't have was never kept.
        assertFalse(MessageLog.markNow("mid.1", THREAD, "one"));
        assertFalse(MessageLog.markNow("mid.9", THREAD, "nothing like it"));
        assertEquals(0, manager.getActiveNotifications().length);
    }

    @Test public void aMessageStillWaitingToBeWrittenIsSaidToo() {
        MessageLog.queue("on my way", THREAD, "mid.1");
        assertTrue(MessageLog.markNow("mid.1", THREAD, "on my way", new String[] {"Ana", null}));
        Notification notice = only();
        assertEquals(text.get("message_log_unsent_notice", "Ana"), title(notice));
        assertEquals("on my way", body(notice));
        MessageLog.drain();
        assertTrue(MessageLog.entries().get(0).unsent);
    }

    @Test public void nothingIsSaidWhenItShouldntBe() throws Exception {
        stored(entry("mid.1", "one", "Ana", "", false), entry("mid.2", "two", "Ana", "", false),
            entry("mid.3", "three", "Ana", "", false), entry("mid.4", "four", "Ana", "", false));
        // The switch off: the log still marks it.
        Settings.preferences.edit().putBoolean(MessageLogNotice.KEY, false).commit();
        assertTrue(MessageLog.markNow("mid.1", THREAD, "one"));
        assertFalse(MessageLogNotice.wanted());
        // Paused.
        Settings.preferences.edit().putBoolean(MessageLogNotice.KEY, true).putBoolean("paused", true).commit();
        assertTrue(MessageLog.markNow("mid.2", THREAD, "two"));
        Settings.preferences.edit().putBoolean("paused", false).commit();
        // A chat that doesn't notify stays quiet.
        Settings.preferences.edit().putBoolean(QuietChats.KEY, true).commit();
        assertTrue(QuietChats.muted(THREAD));
        assertTrue(MessageLog.markNow("mid.3", THREAD, "three"));
        QuietChats.forget();
        assertEquals(0, manager.getActiveNotifications().length);
        assertTrue(MessageLog.markNow("mid.4", THREAD, "four"));
        assertEquals(1, manager.getActiveNotifications().length);
        assertEquals(4, MessageLog.entries().stream().filter(entry -> entry.unsent).count());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test @Config(sdk = 36) public void withoutAndroidsLeaveToNotifyNothingIsPosted() throws Exception {
        shadowOf(app).denyPermissions("android.permission.POST_NOTIFICATIONS");
        stored(entry("mid.1", "one", "Ana", "", false));
        assertTrue(MessageLog.markNow("mid.1", THREAD, "one"));
        assertEquals(0, manager.getActiveNotifications().length);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** The switch sits under the log's, and means nothing without it. */
    @Test public void theSwitchBelongsToTheLog() {
        assertEquals(MessageLog.KEY, Settings.SUB_SWITCHES.get(MessageLogNotice.KEY));
        Settings.preferences.edit().putBoolean(MessageLog.KEY, false).commit();
        assertFalse(MessageLogNotice.wanted());
        assertNull(MessageLogNotice.names(null));
    }
}
