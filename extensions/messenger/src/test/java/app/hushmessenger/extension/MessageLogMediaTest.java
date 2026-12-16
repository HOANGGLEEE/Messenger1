package app.hushmessenger.extension;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import org.junit.Test;
import static org.junit.Assert.*;

public class MessageLogMediaTest {
    private static byte[] bytes(int... values) {
        byte[] out = new byte[Math.max(values.length, 16)];
        for (int i = 0; i < values.length; i++) out[i] = (byte) values[i];
        return out;
    }

    @Test public void aSavedPhotoTakesTheTypeItsOpeningBytesSay() {
        assertEquals("image/jpeg", MessageLogMedia.photoType(bytes(0xFF, 0xD8, 0xFF, 0xE0)));
        assertEquals("image/png", MessageLogMedia.photoType(bytes(0x89, 'P', 'N', 'G')));
        assertEquals("image/gif", MessageLogMedia.photoType(bytes('G', 'I', 'F', '8', '9', 'a')));
        assertEquals("image/webp", MessageLogMedia.photoType(bytes('R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P')));
        assertEquals("image/heic", MessageLogMedia.photoType(bytes(0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c')));
        assertEquals("image/avif", MessageLogMedia.photoType(bytes(0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'a', 'v', 'i', 'f')));
        // Anything else is saved as the JPEG Messenger sends, short or empty files included.
        assertEquals("image/jpeg", MessageLogMedia.photoType(new byte[] {1, 2}));
        assertEquals("image/jpeg", MessageLogMedia.photoType(new byte[0]));
        assertEquals("image/jpeg", MessageLogMedia.photoType(null));
    }

    @Test public void aSavedPhotoIsNamedForWhenItWasSavedWithItsTypesExtension() {
        long now = 1767268800000L;
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(now));
        assertEquals("HushMessenger_" + stamp + ".jpg", MessageLogMedia.photoFileName("image/jpeg", now));
        assertEquals("HushMessenger_" + stamp + ".png", MessageLogMedia.photoFileName("image/png", now));
        assertEquals("HushMessenger_" + stamp + ".webp", MessageLogMedia.photoFileName("image/webp", now));
        assertEquals("HushMessenger_" + stamp + ".heic", MessageLogMedia.photoFileName("image/heic", now));
        assertEquals("HushMessenger_" + stamp + ".jpg", MessageLogMedia.photoFileName("image/unknown", now));
    }
}
