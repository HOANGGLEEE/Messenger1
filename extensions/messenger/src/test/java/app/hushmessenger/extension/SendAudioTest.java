package app.hushmessenger.extension;

import android.app.Application;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowMediaMetadataRetriever;
import org.robolectric.shadows.util.DataSource;

import java.io.File;

import static org.junit.Assert.*;

/**
 * An audio file sent with File goes out as a voice message: as AUDIO in the older composer, and with its length read from
 * the file in the newer one.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 36})
public class SendAudioTest {
    /** The media type a picked file goes as. */
    enum MediaType { PHOTO, FILE, AUDIO }

    /** A type with no voice clips. */
    enum Plain { FILE }

    private static final String SONG = "/data/user/0/com.facebook.orca/cache/files/Song.MP3";

    @Before public void reset() {
        Application app = RuntimeEnvironment.getApplication();
        Settings.initialize(app);
        Settings.preferences.edit().clear().commit();
        Settings.activeAt.clear();
        Settings.hookErrors.clear();
        CrashGuard.resetForTests();
        ShadowMediaMetadataRetriever.reset();
        // Keyed by the path the retriever is handed, which is the file's own spelling of it on any machine the tests run on.
        ShadowMediaMetadataRetriever.addMetadata(new File(SONG).getPath(), MediaMetadataRetriever.METADATA_KEY_DURATION, "184250");
    }

    @After public void clearMedia() {
        ShadowMediaMetadataRetriever.reset();
    }

    private static void on() {
        Settings.preferences.edit().putBoolean(SendAudio.KEY, true).commit();
    }

    @Test public void aPickedFileTheVoicePlayerPlaysGoesAsAVoiceMessage() {
        Uri mp3 = Uri.parse("file:///data/user/0/com.facebook.orca/cache/Song.MP3");
        Uri pdf = Uri.parse("file:///data/user/0/com.facebook.orca/cache/notes.pdf");
        assertEquals(MediaType.FILE, SendAudio.fileType(MediaType.FILE, mp3));
        on();
        assertEquals(MediaType.AUDIO, SendAudio.fileType(MediaType.FILE, mp3));
        assertTrue(Settings.lastActive(SendAudio.KEY) > 0);
        assertEquals(MediaType.AUDIO, SendAudio.fileType(MediaType.FILE, Uri.parse("file:///cache/voice.m4a")));
        assertEquals(MediaType.FILE, SendAudio.fileType(MediaType.FILE, pdf));
        assertEquals(MediaType.FILE, SendAudio.fileType(MediaType.FILE, Uri.parse("file:///cache/mp3")));
        assertEquals(MediaType.FILE, SendAudio.fileType(MediaType.FILE, Uri.parse("file:///cache/song.")));
        assertEquals(MediaType.PHOTO, SendAudio.fileType(MediaType.PHOTO, mp3));
        assertEquals(Plain.FILE, SendAudio.fileType(Plain.FILE, mp3));
        assertNull(SendAudio.fileType(null, mp3));
        assertEquals(MediaType.FILE, SendAudio.fileType(MediaType.FILE, null));
    }

    @Test public void filesPickerOffersAudioBesideItsDocumentsWhileTheSwitchIsOn() {
        String[] documents = {"application/pdf", "application/msword"};
        assertSame(documents, SendAudio.pickerTypes(documents));
        on();
        assertArrayEquals(new String[] {"application/pdf", "application/msword", "audio/*", "application/ogg", "application/x-flac"},
                SendAudio.pickerTypes(documents));
        // Messenger's own list is left as it is: it keeps one copy for every time the picker opens.
        assertArrayEquals(new String[] {"application/pdf", "application/msword"}, documents);
        // What's picked in an AI chat goes to Meta AI, not out as a message.
        String[] ai = {"application/pdf", "application/json"};
        assertSame(ai, SendAudio.pickerTypes(ai));
        assertNull(SendAudio.pickerTypes(null));
        // Opening the picker isn't a use: nothing was sent yet.
        assertEquals(0, Settings.lastActive(SendAudio.KEY));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void aFileSentInTheNewerComposerGoesAsAVoiceMessageOfItsLength() {
        File song = new File(SONG);
        assertEquals(SendAudio.NOT_VOICE, SendAudio.voiceLength(song));
        assertEquals(0, Settings.lastActive(SendAudio.KEY));
        on();
        assertEquals(184250, SendAudio.voiceLength(song));
        assertTrue(Settings.lastActive(SendAudio.KEY) > 0);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void aFileWithNoLengthToReadOrNotForThePlayerGoesAsTheFileItIs() {
        on();
        assertEquals(SendAudio.NOT_VOICE, SendAudio.voiceLength(null));
        assertEquals(SendAudio.NOT_VOICE, SendAudio.voiceLength(new File("/cache/files/notes.pdf")));
        // A name the player plays but no running time in the file: a file message, not a voice message that won't play.
        assertEquals(SendAudio.NOT_VOICE, SendAudio.voiceLength(new File("/cache/files/empty.mp3")));
        String broken = new File("/cache/files/broken.m4a").getPath();
        ShadowMediaMetadataRetriever.addException(DataSource.toDataSource(broken), new IllegalArgumentException("not media"));
        assertEquals(SendAudio.NOT_VOICE, SendAudio.voiceLength(new File(broken)));
        String odd = new File("/cache/files/odd.ogg").getPath();
        ShadowMediaMetadataRetriever.addMetadata(odd, MediaMetadataRetriever.METADATA_KEY_DURATION, "about a minute");
        assertEquals(SendAudio.NOT_VOICE, SendAudio.voiceLength(new File(odd)));
        assertEquals(0, Settings.lastActive(SendAudio.KEY));
    }

    @Test public void playableGoesByTheNamesEnding() {
        for (String name : new String[] {"a.mp3", "b.M4A", "c.ogg", "d.opus", "e.wav", "f.flac", "g.aac", "h.amr"}) {
            assertTrue(name, SendAudio.playable(name));
        }
        for (String name : new String[] {null, "", "mp3", "a.mp4", "a.mp3.zip", "a."}) assertFalse(name, SendAudio.playable(name));
    }
}
