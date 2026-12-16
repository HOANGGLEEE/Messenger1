package app.hushmessenger.extension;

import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class MessageLogSearchTest {
    private static final MessageLog.Entry
        FIRST = new MessageLog.Entry(1000, "t1", "Hẹn gặp ở đường Lê Lợi", "Ana Nguyễn", "", "mid.1", false),
        SECOND = new MessageLog.Entry(2000, "t2", "Dinner on Friday", "Ben", "Trip Crew", "mid.2", true),
        THIRD = new MessageLog.Entry(3000, "t1", "See you at dinner", "Ana Nguyễn", "", "mid.3", false);
    private static final List<MessageLog.Entry> NEWEST_FIRST = List.of(THIRD, SECOND, FIRST);

    private static MessageLogSearch.Index index() {
        return new MessageLogSearch.Index(NEWEST_FIRST);
    }

    @Test public void foldingDropsCaseAndAccentsIncludingTheStrokedD() {
        assertEquals("duong le loi", MessageLogSearch.fold("ĐƯỜNG Lê Lợi"));
        assertEquals("cafe", MessageLogSearch.fold("Café"));
        // Nothing to fold in these, and they have to stay findable.
        assertEquals("訊息 123", MessageLogSearch.fold("訊息 123"));
    }

    @Test public void everyWordHasToMatchInAnyOrderAcrossTheMessageAndItsNames() {
        assertEquals(List.of(FIRST), index().find("duong nguyen", null, false));
        assertEquals(List.of(FIRST), index().find("  nguyen   DUONG ", null, false));
        assertEquals(List.of(SECOND), index().find("crew dinner", null, false));
        assertEquals(List.of(THIRD, SECOND), index().find("dinner", null, false));
        assertTrue(index().find("dinner breakfast", null, false).isEmpty());
    }

    @Test public void aChatAndTheUnsentFilterNarrowFurther() {
        assertEquals(List.of(THIRD), index().find("dinner", "t1", false));
        assertEquals(List.of(SECOND), index().find("dinner", null, true));
        assertTrue(index().find("dinner", "t1", true).isEmpty());
    }

    @Test public void anEmptySearchKeepsEverythingInOrder() {
        assertEquals(NEWEST_FIRST, index().find("", null, false));
        assertEquals(NEWEST_FIRST, index().find("   ", null, false));
        assertEquals(List.of(THIRD, FIRST), index().find("", "t1", false));
    }

    @Test public void theIndexKnowsWhetherAnythingWasUnsent() {
        assertTrue(index().hasUnsent);
        assertFalse(new MessageLogSearch.Index(List.of(FIRST, THIRD)).hasUnsent);
    }

    @Test public void chatsComeNewestFirstWithTheirCounts() {
        List<MessageLogSearch.Chat> chats = MessageLogSearch.chats(NEWEST_FIRST);
        assertEquals(2, chats.size());
        assertEquals("t1", chats.get(0).thread);
        assertEquals("Ana Nguyễn", chats.get(0).name);
        assertEquals(2, chats.get(0).count);
        assertEquals(3000, chats.get(0).latest);
        assertEquals("Trip Crew", chats.get(1).name);
        assertEquals(1, chats.get(1).count);
    }

    @Test public void aGroupsNameBeatsTheSenderEvenWhenOnlyAnOlderMessageCarriesIt() {
        List<MessageLogSearch.Chat> chats = MessageLogSearch.chats(List.of(
            new MessageLog.Entry(2000, "g", "newer", "Ben", "", "mid.2", false),
            new MessageLog.Entry(1000, "g", "older", "Ana", "Trip Crew", "mid.1", false)));
        assertEquals("Trip Crew", chats.get(0).name);
    }

    @Test public void aChatNobodyNamedStaysEmpty() {
        assertEquals("", MessageLogSearch.chats(List.of(new MessageLog.Entry(1000, "t", "hello"))).get(0).name);
    }

    @Test public void directMessagesAndGroupChatsSplitByTheChatsKind() {
        MessageLog.Entry direct = new MessageLog.Entry(3000, "ONE_TO_ONE:3:4", "hi", "Ana", "", "mid.3", false);
        MessageLog.Entry encrypted = new MessageLog.Entry(2000, "ADVANCED_CRYPTO_ONE_TO_ONE:9", "hey", "Bo", "", "mid.2", false);
        MessageLog.Entry marketplace = new MessageLog.Entry(1500, "MARKETPLACE:5:6", "still available?", "Cy", "", "mid.15", false);
        MessageLog.Entry group = new MessageLog.Entry(1000, "GROUP:7", "hello all", "Ben", "Trip Crew", "mid.1", false);
        MessageLog.Entry unknown = new MessageLog.Entry(500, "", "lost", "", "", "mid.0", false);
        MessageLogSearch.Index index = new MessageLogSearch.Index(List.of(direct, encrypted, marketplace, group, unknown));
        assertEquals(List.of(direct, encrypted, marketplace), index.find("", null, false, MessageLogSearch.DIRECT));
        assertEquals(List.of(group), index.find("", null, false, MessageLogSearch.GROUPS));
        // A message with no chat key isn't either kind, but every chat still shows it.
        assertEquals(List.of(direct, encrypted, marketplace, group, unknown), index.find("", null, false, MessageLogSearch.ALL));
    }

    @Test public void aPickedNameShowsForTheChatAndFindsItsMessages() {
        MessageLog.Entry nameless = new MessageLog.Entry(2000, "GROUP:7", "see you there", "", "", "mid.2", false);
        MessageLog.Entry named = new MessageLog.Entry(1000, "t1", "lunch?", "Ana", "", "mid.1", false);
        java.util.Map<String, String> names = java.util.Map.of("GROUP:7", "Climbing Crew");
        assertEquals("Climbing Crew", MessageLogSearch.chats(List.of(nameless, named), names).get(0).name);
        assertEquals("Ana", MessageLogSearch.chats(List.of(nameless, named), names).get(1).name);

        MessageLogSearch.Index index = new MessageLogSearch.Index(List.of(nameless, named), names);
        assertEquals(List.of(nameless), index.find("climbing there", null, false));
        assertEquals("Climbing Crew", index.chatName("GROUP:7"));
        assertEquals("Ana", index.chatName("t1"));
        // A rename on the log's screen takes effect in the open index, and an empty one takes the name away.
        index.rename("t1", "Ana from work");
        assertEquals(List.of(named), index.find("work", null, false));
        index.rename("GROUP:7", "");
        assertEquals("", index.chatName("GROUP:7"));
        assertTrue(index.find("climbing", null, false).isEmpty());
    }

    private static MessageLog.Entry photo(long time, String thread, String sender, String media, boolean unsent) {
        return new MessageLog.Entry(time, thread, "Sent a photo.", sender, "", "mid." + time, unsent, true, media, "");
    }

    @Test public void photosOnePersonSentTogetherShareACardInTheListsOrder() {
        String a = "a".repeat(64), b = "b".repeat(64), c = "c".repeat(64), d = "d".repeat(64);
        MessageLog.Entry second = photo(10_400, "t1", "Ana", b, false);
        MessageLog.Entry first = photo(10_000, "t1", "Ana", a, false);
        // Too long after the one before it.
        MessageLog.Entry earlier = photo(10_000 - MessageLogSearch.TOGETHER_MS - 1, "t1", "Ana", c, false);
        MessageLog.Entry words = new MessageLog.Entry(5_000, "t1", "hi", "Ana", "", "mid.w", false);
        assertEquals(List.of(List.of(second, first), List.of(earlier), List.of(words)),
            MessageLogSearch.together(List.of(second, first, earlier, words)));
        // Uploaded one after the other, the second can come many seconds after the first.
        MessageLog.Entry uploadedLater = photo(10_000 + 15_000, "t1", "Ana", b, false);
        assertEquals(List.of(List.of(uploadedLater, first)), MessageLogSearch.together(List.of(uploadedLater, first)));
        // Another sender, another chat, an unsent one, a photo that wasn't kept or a video each stand alone.
        MessageLog.Entry other = photo(10_200, "t1", "Ben", c, false);
        MessageLog.Entry elsewhere = photo(10_200, "t2", "Ana", c, false);
        MessageLog.Entry unsent = photo(10_200, "t1", "Ana", c, true);
        MessageLog.Entry notKept = photo(10_200, "t1", "Ana", "", false);
        MessageLog.Entry video = new MessageLog.Entry(10_200, "t1", "", "Ana", "", "mid.v", false, true, d, MessageLogAttachment.VIDEO);
        for (MessageLog.Entry apart : List.of(other, elsewhere, unsent, notKept, video)) {
            assertEquals(List.of(List.of(second), List.of(apart), List.of(first)), MessageLogSearch.together(List.of(second, apart, first)));
        }
    }

    @Test public void anAlbumKeepsEachPictureInTheOrderItCameAndNoneTwice() {
        String a = "a".repeat(64), b = "b".repeat(64);
        MessageLog.Entry album = photo(1_000, "t1", "Ana", "", false).withAnotherPicture(a).withAnotherPicture(b);
        assertEquals(List.of(a, b), album.mediaNames());
        assertSame(album, album.withAnotherPicture(a));
        // A clip or video is the one thing its entry holds.
        MessageLog.Entry video = new MessageLog.Entry(1_000, "t1", "", "Ana", "", "mid.v", false, true, a, MessageLogAttachment.VIDEO);
        assertSame(video, video.withAnotherPicture(b));
        MessageLog.Entry full = photo(1_000, "t1", "Ana", "", false);
        for (int i = 0; i < MessageLog.MAX_PICTURES + 2; i++) full = full.withAnotherPicture(String.format("%064x", i));
        assertEquals(MessageLog.MAX_PICTURES, full.mediaNames().size());
        assertTrue(full.media.length() <= MessageLog.MAX_MEDIA_CHARS);
    }

    @Test public void anAlbumsLaterPhotosAreKeptUnderNamesOfTheirOwn() {
        String first = MessageLogAttachment.name("t1", "mid.1", MessageLogAttachment.PHOTO, 0);
        assertEquals(MessageLogAttachment.name("t1", "mid.1", MessageLogAttachment.PHOTO), first);
        String second = MessageLogAttachment.name("t1", "mid.1", MessageLogAttachment.PHOTO, 1);
        assertNotEquals(first, second);
        assertNotEquals(second, MessageLogAttachment.name("t1", "mid.1", MessageLogAttachment.PHOTO, 2));
        assertNotNull(MessageLogMedia.file(org.robolectric.RuntimeEnvironment.getApplication(), second));
    }
}
