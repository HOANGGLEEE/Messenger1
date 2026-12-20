package app.hushmessenger.extension;

import android.app.Activity;
import android.app.Application;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Looper;
import android.view.ViewConfiguration;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowToast;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** #161: Send Instants from your gallery, run through a stand-in for Messenger's shutter callback as the patch leaves it. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 36})
public class InstantGalleryTest {
    private Application app;
    private Executor originalWork;

    /** The camera's result handed to the shutter's callback. */
    static final class Frame {
        final Bitmap photo;

        Frame(Bitmap photo) { this.photo = photo; }
    }

    /** The shutter controller's press sources. */
    enum Source { TOUCH, VOLUME_KEY }

    /**
     * Messenger's Instants shutter after the patch. Its controller hears each press start and end and takes the photo
     * with its trigger, which asks [InstantGallery.shutter] first; the camera hands the photo to the capture callback.
     * That asks [InstantGallery.capture] first, then takes the camera's admission, reads its photo twice through
     * [InstantGallery.frame] inside its own catch, recycles the second read and sends the first. A failed read is its own
     * drop of a capture it couldn't use. Admission is released either way.
     */
    static final class Shutter {
        boolean admit = true;
        int admitted, dropped, released;
        final List<Bitmap> sent = new ArrayList<>();
        /** The photo the camera takes next. */
        Frame next;

        @SuppressWarnings("unused") // Run again by name through reflection, like the patched callback.
        private void EKR(Frame frame) {
            if (InstantGallery.capture(this, frame, "EKR") != 0) return;
            if (!admit) return;
            admitted++;
            try {
                Bitmap photo = InstantGallery.frame(frame.photo);
                Bitmap second = InstantGallery.frame(frame.photo);
                second.recycle();
                sent.add(photo);
            } catch (Exception failed) {
                dropped++;
            }
            released++;
        }

        /** The controller's trigger: the camera takes the next photo and hands it to the callback. */
        @SuppressWarnings("unused") // Called by name through reflection too, like the patched controller's.
        public void A07() {
            if (InstantGallery.shutter()) return;
            Frame frame = next;
            next = null;
            EKR(frame);
        }

        void down(Source source) { InstantGallery.pressDown(this, source, "A07"); }

        void up(Source source) { InstantGallery.pressUp(source); }

        /** A finger on the shutter for [held] milliseconds: the trigger and the press's end come as it lifts. */
        void touch(Frame frame, long held) {
            next = frame;
            down(Source.TOUCH);
            idle(held);
            if (next == null) next = camera(120, 160);
            A07();
            up(Source.TOUCH);
        }

        /** A tap of the shutter. */
        void press(Frame frame) { touch(frame, 100); }

        /** The shutter held past a long press before it's let go. */
        void hold(Frame frame) { touch(frame, ViewConfiguration.getLongPressTimeout() + 200); }

        /** The volume key, held as long: its own press source, which always takes the camera's photo. */
        void key(Frame frame) {
            next = frame;
            down(Source.VOLUME_KEY);
            idle(ViewConfiguration.getLongPressTimeout() + 200);
            A07();
            up(Source.VOLUME_KEY);
        }
    }

    /** Main-thread time passing, with what's due on it run. */
    static void idle(long millis) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis)); }

    @Before public void reset() {
        originalWork = InstantGallery.work;
        InstantGallery.work = Runnable::run;
        InstantGallery.resetForTests();
        app = RuntimeEnvironment.getApplication();
        Settings.initialize(app);
        Settings.preferences.edit().clear().commit();
        Settings.activeAt.clear();
        Settings.hookErrors.clear();
        CrashGuard.resetForTests();
    }

    @After public void restore() {
        InstantGallery.work = originalWork;
        InstantGallery.resetForTests();
    }

    private void installGallery() {
        ResolveInfo gallery = new ResolveInfo();
        gallery.activityInfo = new ActivityInfo();
        gallery.activityInfo.packageName = "com.example.gallery";
        gallery.activityInfo.name = "com.example.gallery.Pick";
        shadowOf(app.getPackageManager()).addResolveInfoForIntent(new Intent(Intent.ACTION_PICK).setType("image/*"), gallery);
    }

    private void switchOn() { Settings.preferences.edit().putBoolean(InstantGallery.KEY, true).commit(); }

    private static Frame camera(int width, int height) { return new Frame(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)); }

    /** A 300 by 100 photo in three bands, blue, red and green, so a middle cut is all red. */
    private static Bitmap bands() {
        Bitmap bands = Bitmap.createBitmap(300, 100, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bands);
        int[] colors = {Color.BLUE, Color.RED, Color.GREEN};
        for (int i = 0; i < 3; i++) {
            Paint paint = new Paint();
            paint.setColor(colors[i]);
            canvas.drawRect(i * 100, 0, i * 100 + 100, 100, paint);
        }
        return bands;
    }

    private Uri savedBands() throws IOException {
        File file = new File(app.getCacheDir(), "instant-pick.png");
        Bitmap bands = bands();
        try (FileOutputStream output = new FileOutputStream(file)) {
            assertTrue(bands.compress(Bitmap.CompressFormat.PNG, 100, output));
        }
        bands.recycle();
        return Uri.fromFile(file);
    }

    /** A photo picked and sent as it stands under the frame, its middle square, or [square] of it. */
    private void pick(Uri photo, android.graphics.RectF square, Runnable done) {
        InstantGallery.open(app, photo, read -> {
            if (read == null) done.run();
            else InstantGallery.send(app, read, square, done);
        });
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void pick(Uri photo) { pick(photo, null, () -> {}); }

    private static void assertRed(String what, int pixel) {
        assertTrue(what + " " + Integer.toHexString(pixel), Color.red(pixel) > 200 && Color.green(pixel) < 60 && Color.blue(pixel) < 60);
    }

    private Intent startedScreen() {
        Intent started = shadowOf(app).getNextStartedActivity();
        assertNotNull("The pick screen didn't open", started);
        return started;
    }

    @Test public void offTheShutterTakesItsOwnPhoto() {
        installGallery();
        Shutter shutter = new Shutter();
        Frame frame = camera(120, 160);
        shutter.hold(frame);
        assertNull(shadowOf(app).getNextStartedActivity());
        assertEquals(1, shutter.admitted);
        assertEquals(List.of(frame.photo), shutter.sent);
        assertFalse(InstantGallery.holding());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void aTapOrTheVolumeKeyTakesItsOwnPhoto() {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        Frame tapped = camera(120, 160), keyed = camera(120, 160), brief = camera(120, 160);
        shutter.press(tapped);
        shutter.key(keyed);
        // Let go before a long press is still a tap, and the long-press check that comes later finds it up.
        shutter.touch(brief, ViewConfiguration.getLongPressTimeout() - 50);
        idle(1000);
        assertNull(shadowOf(app).getNextStartedActivity());
        assertEquals(List.of(tapped.photo, keyed.photo, brief.photo), shutter.sent);
        assertFalse(InstantGallery.holding());
        assertEquals(0, Settings.lastActive(InstantGallery.KEY));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void aHeldPressTakesItsPhotoOnceAndOnlyItsOwnReleaseIsSkipped() {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        Frame held = camera(120, 160);
        shutter.next = held;
        shutter.down(Source.TOUCH);
        idle(ViewConfiguration.getLongPressTimeout() + 10);
        // The photo was taken while the finger was still down, and the gallery opened for it.
        assertTrue(InstantGallery.holding());
        startedScreen();
        assertNull(shutter.next);
        // The pick screen took the touch away: the press ends with no photo of its own.
        shutter.up(Source.TOUCH);
        InstantGallery.canceled();
        assertEquals(1, shutter.dropped);
        // Messenger's own photo for a held press that ends now is skipped, once.
        assertTrue(InstantGallery.shutter());
        assertFalse(InstantGallery.shutter());
        // A capture long after the release isn't skipped and isn't held.
        Frame later = camera(120, 160);
        shutter.next = later;
        idle(InstantGallery.RELEASE_WINDOW + 1);
        shutter.A07();
        assertNull(shadowOf(app).getNextStartedActivity());
        assertSame(later.photo, shutter.sent.get(0));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void aHeldPressWhoseOwnPhotoNeverComesDoesntSkipTheNext() {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.next = camera(120, 160);
        shutter.down(Source.TOUCH);
        idle(ViewConfiguration.getLongPressTimeout() + 10);
        startedScreen();
        shutter.up(Source.TOUCH);
        InstantGallery.canceled();
        // The next press is its own.
        Frame tapped = camera(120, 160);
        shutter.press(tapped);
        assertSame(tapped.photo, shutter.sent.get(0));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void aHeldPressIsHeldAndThePickScreenOpens() {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.hold(camera(120, 160));
        assertEquals("The camera's admission was taken while the gallery was open", 0, shutter.admitted);
        assertTrue(InstantGallery.holding());
        Intent screen = startedScreen();
        assertEquals(new ComponentName(app.getPackageName(), InstantPickActivity.class.getName()), screen.getComponent());
        assertTrue("Started from the camera's thread without an activity", (screen.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
        assertTrue(Settings.lastActive(InstantGallery.KEY) > 0);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void withNoGalleryAppTheShutterSaysSoAndTakesItsOwnPhoto() {
        switchOn();
        assertNull(InstantGallery.screenIntent(app));
        assertFalse(Settings.available(InstantGallery.KEY));
        Shutter shutter = new Shutter();
        Frame frame = camera(120, 160);
        shutter.hold(frame);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(new SettingsText(app).get("gallery_missing"), ShadowToast.getTextOfLatestToast());
        assertEquals(List.of(frame.photo), shutter.sent);
        assertFalse(InstantGallery.holding());

        installGallery();
        assertTrue(Settings.available(InstantGallery.KEY));
        // A Root Mount install keeps the stock manifest, so Android doesn't know the pick screen.
        android.content.Context stock = new android.content.ContextWrapper(app) {
            @Override public String getPackageName() { return "com.example.without.pick.screen"; }
        };
        assertNull(InstantGallery.screenIntent(stock));
        assertNotNull(InstantGallery.screenIntent(app));
    }

    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aPickGoesOutInPlaceOfTheCameraPhotoCutToItsShape() throws IOException {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        Frame frame = camera(120, 160);
        shutter.hold(frame);
        boolean[] done = {false};
        pick(savedBands(), null, () -> done[0] = true);
        assertEquals(1, shutter.admitted);
        assertEquals(1, shutter.released);
        assertEquals(0, shutter.dropped);
        assertEquals(1, shutter.sent.size());
        Bitmap sent = shutter.sent.get(0);
        assertNotSame(frame.photo, sent);
        assertEquals(120, sent.getWidth());
        assertEquals(160, sent.getHeight());
        assertRed("corner", sent.getPixel(0, 0));
        assertRed("middle", sent.getPixel(60, 80));
        assertTrue("The second read is the camera's own photo, which the callback recycles", frame.photo.isRecycled());
        assertFalse(InstantGallery.holding());
        assertFalse(InstantGallery.picked());
        assertTrue(done[0]);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void aBackOutDropsThePressThroughTheCallbacksOwnCatch() {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.hold(camera(120, 160));
        InstantGallery.canceled();
        assertEquals(1, shutter.admitted);
        assertEquals(1, shutter.dropped);
        assertEquals("The camera's admission was handed back", 1, shutter.released);
        assertTrue(shutter.sent.isEmpty());
        assertFalse(InstantGallery.holding());
        assertTrue(Settings.hookErrors.isEmpty());

        // The shutter is free again: the next held press opens the gallery.
        shutter.hold(camera(120, 160));
        assertTrue(InstantGallery.holding());
    }

    @Test public void aPressTheGalleryNeverAnsweredIsDroppedByTheNext() {
        installGallery();
        switchOn();
        Shutter first = new Shutter(), second = new Shutter();
        first.hold(camera(120, 160));
        startedScreen();
        second.hold(camera(120, 160));
        assertEquals(1, first.dropped);
        assertEquals(1, first.released);
        assertEquals(0, second.admitted);
        assertTrue(InstantGallery.holding());
        startedScreen();
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aPickTheCameraWasntReadyForGoesOutWithTheNextPress() throws IOException {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.hold(camera(120, 160));
        startedScreen();
        // Messenger had already let go of the held press, so the replay doesn't get the camera's admission.
        shutter.admit = false;
        pick(savedBands());
        assertTrue(shutter.sent.isEmpty());
        assertTrue(InstantGallery.picked());
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(new SettingsText(app).get("instant_gallery_shutter"), ShadowToast.getTextOfLatestToast());

        shutter.admit = true;
        Frame next = camera(160, 120);
        // A tap is enough, as the toast says.
        shutter.press(next);
        assertNull("The next press went to the gallery again", shadowOf(app).getNextStartedActivity());
        assertEquals(1, shutter.sent.size());
        Bitmap sent = shutter.sent.get(0);
        assertEquals(160, sent.getWidth());
        assertEquals(120, sent.getHeight());
        assertRed("middle", sent.getPixel(80, 60));
        assertFalse(InstantGallery.picked());

        // The press after that opens the gallery again.
        shutter.hold(camera(120, 160));
        assertTrue(InstantGallery.holding());
        startedScreen();
        assertEquals(1, shutter.sent.size());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void switchingOffOrPausingDropsWhatWaits() throws IOException {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.hold(camera(120, 160));
        // Pause came on while the gallery was open: the pick is let go and the held press dropped.
        Settings.preferences.edit().putBoolean("paused", true).commit();
        pick(savedBands());
        assertEquals(1, shutter.dropped);
        assertTrue(shutter.sent.isEmpty());
        assertFalse(InstantGallery.picked());
        assertFalse(InstantGallery.holding());

        // A held press, then the switch goes off: the next press drops it and takes its own photo.
        Settings.preferences.edit().putBoolean("paused", false).commit();
        Shutter held = new Shutter();
        held.hold(camera(120, 160));
        assertTrue(InstantGallery.holding());
        Settings.preferences.edit().putBoolean(InstantGallery.KEY, false).commit();
        Frame frame = camera(120, 160);
        shutter.press(frame);
        assertEquals(1, held.dropped);
        assertFalse(InstantGallery.holding());
        assertSame(frame.photo, shutter.sent.get(0));

        // A pick still waiting is let go the same way.
        switchOn();
        held.hold(camera(120, 160));
        held.admit = false;
        pick(savedBands());
        assertTrue(InstantGallery.picked());
        Settings.preferences.edit().putBoolean("paused", true).commit();
        Frame paused = camera(120, 160);
        shutter.press(paused);
        assertFalse(InstantGallery.picked());
        assertSame(paused.photo, shutter.sent.get(1));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aPickIsCutFromItsMiddleAndNeverOverTheLimit() {
        Bitmap pick = bands();
        Bitmap wide = InstantGallery.fitted(pick, Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888));
        assertTrue(pick.isRecycled());
        assertEquals(160, wide.getWidth());
        assertEquals(120, wide.getHeight());
        // A 4:3 cut of the 3:1 bands reaches into the blue and green ones.
        int left = wide.getPixel(2, 60), right = wide.getPixel(157, 60);
        assertTrue(Integer.toHexString(left), Color.blue(left) > 200 && Color.red(left) < 60);
        assertTrue(Integer.toHexString(right), Color.green(right) > 200 && Color.red(right) < 60);
        assertRed("middle", wide.getPixel(80, 60));

        Bitmap big = InstantGallery.fitted(bands(), Bitmap.createBitmap(4000, 3000, Bitmap.Config.ARGB_8888));
        assertEquals(InstantGallery.MAX_EDGE, big.getWidth());
        assertEquals(1536, big.getHeight());

        // Without a usable camera photo the pick keeps its own shape.
        Bitmap gone = Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888);
        gone.recycle();
        Bitmap own = InstantGallery.fitted(bands(), gone);
        assertEquals(300, own.getWidth());
        assertEquals(100, own.getHeight());
        assertEquals(Bitmap.Config.ARGB_8888, own.getConfig());
    }

    @Test public void aCallbackThatThrowsIsReportedPrivately() {
        installGallery();
        switchOn();
        Object broken = new Object() {
            @SuppressWarnings("unused") private void EKR(Frame frame) {
                if (InstantGallery.capture(this, frame, "EKR") != 0) return;
                throw new IllegalStateException("Messenger changed its shutter");
            }
        };
        Frame frame = camera(120, 160);
        Object controller = new Object() {
            @SuppressWarnings("unused") public void A07() {
                if (InstantGallery.shutter()) return;
                assertEquals(1, InstantGallery.capture(broken, frame, "EKR"));
            }
        };
        InstantGallery.pressDown(controller, Source.TOUCH, "A07");
        idle(ViewConfiguration.getLongPressTimeout() + 10);
        assertTrue(InstantGallery.holding());
        InstantGallery.canceled();
        assertTrue(Settings.hookErrors.containsKey(InstantGallery.KEY));
        assertFalse(InstantGallery.holding());
    }

    /** The gallery's answer for the pick screen [controller] runs: the bands photo, in ClipData as some galleries send it. */
    private void answer(ActivityController<InstantPickActivity> controller) throws IOException {
        ShadowActivity screen = shadowOf(controller.get());
        ShadowActivity.IntentForResult started = screen.getNextStartedActivityForResult();
        assertNotNull(started);
        assertEquals(Intent.ACTION_PICK, started.intent.getAction());
        assertEquals("One photo, never a video", "image/*", started.intent.getType());
        Intent picked = new Intent();
        picked.setClipData(ClipData.newRawUri("", savedBands()));
        screen.receiveResult(started.intent, Activity.RESULT_OK, picked);
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static android.view.View tagged(Activity screen, String tag) {
        android.view.View found = screen.getWindow().getDecorView().findViewWithTag(tag);
        assertNotNull(tag, found);
        return found;
    }

    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void thePickScreenShowsThePhotoUnderItsFrameAndSendSendsWhatsInIt() throws IOException {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.hold(camera(120, 160));
        try (ActivityController<InstantPickActivity> controller = Robolectric.buildActivity(InstantPickActivity.class).setup()) {
            answer(controller);
            // Nothing goes out until Send.
            assertTrue(shutter.sent.isEmpty());
            assertTrue(InstantGallery.holding());
            assertFalse(controller.get().isFinishing());
            InstantCropView crop = (InstantCropView) tagged(controller.get(), "instant_crop");
            assertEquals(new android.graphics.RectF(100, 0, 200, 100), crop.picked());
            SettingsText text = new SettingsText(app);
            assertEquals(text.get("instant_crop_send"), ((android.widget.Button) tagged(controller.get(), "instant_crop_send")).getText().toString());
            assertEquals(text.get("instant_crop_cancel"), ((android.widget.Button) tagged(controller.get(), "instant_crop_cancel")).getText().toString());
            android.view.View send = tagged(controller.get(), "instant_crop_send");
            send.performClick();
            // A second tap while it goes out sends nothing more.
            send.performClick();
            assertEquals(1, shutter.sent.size());
            assertRed("middle", shutter.sent.get(0).getPixel(60, 80));
            assertFalse("The pick screen closed before the photo went out", controller.get().isFinishing());
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(controller.get().isFinishing());
        }
        assertEquals(0, shutter.dropped);
        assertFalse(InstantGallery.holding());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void cancelOrBackOnThePickScreenSendsNothing() throws IOException {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.hold(camera(120, 160));
        try (ActivityController<InstantPickActivity> controller = Robolectric.buildActivity(InstantPickActivity.class).setup()) {
            answer(controller);
            tagged(controller.get(), "instant_crop_cancel").performClick();
            assertTrue(controller.get().isFinishing());
        }
        assertEquals(1, shutter.dropped);
        shutter.hold(camera(120, 160));
        try (ActivityController<InstantPickActivity> controller = Robolectric.buildActivity(InstantPickActivity.class).setup()) {
            answer(controller);
            controller.get().onBackPressed();
            assertTrue(controller.get().isFinishing());
        }
        assertEquals(2, shutter.dropped);
        assertTrue(shutter.sent.isEmpty());
        assertFalse(InstantGallery.holding());
        assertFalse(InstantGallery.picked());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Android can make the screen again with the photo under its frame. The photo is gone with the old one, so nothing is sent. */
    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aPickScreenMadeAgainWhileChoosingFreesTheShutter() throws IOException {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.hold(camera(120, 160));
        ActivityController<InstantPickActivity> controller = Robolectric.buildActivity(InstantPickActivity.class).setup();
        answer(controller);
        android.os.Bundle state = new android.os.Bundle();
        controller.saveInstanceState(state).pause().stop().destroy();
        assertTrue(InstantGallery.holding());
        try (ActivityController<InstantPickActivity> again = Robolectric.buildActivity(InstantPickActivity.class).setup(state)) {
            assertTrue(again.get().isFinishing());
            // The gallery isn't opened a second time. What's left on the queue is the shutter's own start of this screen.
            ShadowActivity.IntentForResult next = shadowOf(again.get()).getNextStartedActivityForResult();
            assertTrue(next == null || !Intent.ACTION_PICK.equals(next.intent.getAction()));
        }
        assertEquals(1, shutter.dropped);
        assertFalse(InstantGallery.holding());
        assertTrue(shutter.sent.isEmpty());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** The square under the frame is what Messenger's own middle cut of the photo keeps, wherever in the pick it is. */
    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void theSquareChosenIsTheMiddleOfWhatGoesOut() throws IOException {
        installGallery();
        switchOn();
        // The blue third, then the green one, for a camera photo taller than wide and one wider than tall.
        int[][] cameras = {{120, 160}, {160, 120}};
        for (int[] size : cameras) {
            Shutter shutter = new Shutter();
            shutter.hold(camera(size[0], size[1]));
            pick(savedBands(), new android.graphics.RectF(0, 0, 100, 100), () -> {});
            shutter.hold(camera(size[0], size[1]));
            pick(savedBands(), new android.graphics.RectF(220, 10, 300, 90), () -> {});
            assertEquals(2, shutter.sent.size());
            for (int i = 0; i < 2; i++) {
                Bitmap sent = shutter.sent.get(i);
                assertEquals(size[0], sent.getWidth());
                assertEquals(size[1], sent.getHeight());
                // The middle square's corners and its middle.
                int side = Math.min(size[0], size[1]), left = (size[0] - side) / 2, top = (size[1] - side) / 2;
                for (int[] at : new int[][] {{left + 2, top + 2}, {left + side - 3, top + side - 3}, {size[0] / 2, size[1] / 2}}) {
                    int pixel = sent.getPixel(at[0], at[1]);
                    boolean right = i == 0 ? Color.blue(pixel) > 200 && Color.red(pixel) < 60 && Color.green(pixel) < 60
                        : Color.green(pixel) > 200 && Color.red(pixel) < 60 && Color.blue(pixel) < 60;
                    assertTrue(size[0] + "x" + size[1] + " pick " + i + " at " + at[0] + "," + at[1] + " " + Integer.toHexString(pixel), right);
                }
            }
        }
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Where in the pick a photo's pixels come from: the chosen square in the middle, and the same scale past it. */
    @Test public void aPhotosMiddleSquareComesFromTheSquareChosen() {
        // No square chosen: the biggest one in the pick's middle.
        assertEquals(new android.graphics.RectF(100, 0, 200, 100), InstantGallery.source(300, 100, 120, 120, null));
        android.graphics.RectF tall = InstantGallery.source(300, 100, 120, 160, null);
        assertEquals(100f, tall.left, 0.01f);
        assertEquals(200f, tall.right, 0.01f);
        assertEquals(-16.67f, tall.top, 0.01f);
        assertEquals(116.67f, tall.bottom, 0.01f);
        // A square of 80 in a photo 160 across and 120 down: two thirds of a pixel each, 53.3 either side across.
        android.graphics.RectF from = InstantGallery.source(300, 100, 160, 120, new android.graphics.RectF(220, 10, 300, 90));
        assertEquals(206.67f, from.left, 0.01f);
        assertEquals(313.33f, from.right, 0.01f);
        assertEquals(10f, from.top, 0.01f);
        assertEquals(90f, from.bottom, 0.01f);
        // An empty square is no choice at all.
        assertEquals(new android.graphics.RectF(100, 0, 200, 100), InstantGallery.source(300, 100, 50, 50, new android.graphics.RectF()));
    }

    /** With no camera photo to go by, the chosen square itself is what goes out. */
    @Test @Config(sdk = 36) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aChosenSquareWithNoCameraPhotoGoesOutAsItIs() {
        Bitmap own = InstantGallery.fitted(bands(), null, new android.graphics.RectF(10, 10, 90, 90));
        assertEquals(80, own.getWidth());
        assertEquals(80, own.getHeight());
        int pixel = own.getPixel(40, 40);
        assertTrue(Integer.toHexString(pixel), Color.blue(pixel) > 200 && Color.red(pixel) < 60);
    }

    private static android.view.MotionEvent fingers(long down, long at, int action, float cx, float cy, float apart) {
        android.view.MotionEvent.PointerProperties[] which = {new android.view.MotionEvent.PointerProperties(), new android.view.MotionEvent.PointerProperties()};
        android.view.MotionEvent.PointerCoords[] where = {new android.view.MotionEvent.PointerCoords(), new android.view.MotionEvent.PointerCoords()};
        for (int i = 0; i < 2; i++) {
            which[i].id = i;
            which[i].toolType = android.view.MotionEvent.TOOL_TYPE_FINGER;
            where[i].x = cx + (i == 0 ? -apart : apart) / 2;
            where[i].y = cy;
            where[i].pressure = where[i].size = 1;
        }
        return android.view.MotionEvent.obtain(down, at, action, 2, which, where, 0, 0, 1, 1, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    /** One finger on the photo moves it under the frame, and two fingers moving apart bring it closer. */
    @Test @Config(sdk = 36, qualifiers = "w411dp-h891dp-xxhdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aFingerDragsThePhotoAndTwoFingersSizeIt() {
        InstantCropView crop = new InstantCropView(app, Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888));
        crop.measure(android.view.View.MeasureSpec.makeMeasureSpec(1200, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(2400, android.view.View.MeasureSpec.EXACTLY));
        crop.layout(0, 0, 1200, 2400);
        assertEquals(new android.graphics.RectF(200, 0, 1400, 1200), crop.picked());
        float cx = 600, cy = 1200;
        long down = android.os.SystemClock.uptimeMillis();
        crop.dispatchTouchEvent(android.view.MotionEvent.obtain(down, down, android.view.MotionEvent.ACTION_DOWN, cx, cy, 0));
        for (int i = 1; i <= 5; i++) {
            crop.dispatchTouchEvent(android.view.MotionEvent.obtain(down, down + i * 16, android.view.MotionEvent.ACTION_MOVE, cx + i * 20, cy, 0));
        }
        crop.dispatchTouchEvent(android.view.MotionEvent.obtain(down, down + 100, android.view.MotionEvent.ACTION_UP, cx + 100, cy, 0));
        android.graphics.RectF dragged = crop.picked();
        // The photo went right with the finger, so the frame shows more of its left, and all of its height still.
        assertTrue(dragged.toString(), dragged.left < 200 && dragged.left > 0);
        assertEquals(1200f, dragged.width(), 0.01f);
        assertEquals(0f, dragged.top, 0.01f);

        int second = 1 << android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        long pinch = down + 1_000;
        crop.dispatchTouchEvent(android.view.MotionEvent.obtain(pinch, pinch, android.view.MotionEvent.ACTION_DOWN, cx - 300, cy, 0));
        crop.dispatchTouchEvent(fingers(pinch, pinch + 10, android.view.MotionEvent.ACTION_POINTER_DOWN | second, cx, cy, 600));
        for (int i = 1; i <= 20; i++) {
            crop.dispatchTouchEvent(fingers(pinch, pinch + 10 + i * 16, android.view.MotionEvent.ACTION_MOVE, cx, cy, 600 + i * 25));
        }
        crop.dispatchTouchEvent(fingers(pinch, pinch + 400, android.view.MotionEvent.ACTION_POINTER_UP | second, cx, cy, 1100));
        crop.dispatchTouchEvent(android.view.MotionEvent.obtain(pinch, pinch + 420, android.view.MotionEvent.ACTION_UP, cx - 550, cy, 0));
        android.graphics.RectF closer = crop.picked();
        assertTrue(closer.toString(), closer.width() < 1100 && closer.width() >= 1200 / InstantCropView.Square.MOST_ZOOM);
        assertEquals(closer.width(), closer.height(), 0.01f);
        // Around the frame's middle, so what was in the middle still is.
        assertEquals(dragged.centerX(), closer.centerX(), 1f);
        assertEquals(600f, closer.centerY(), 1f);

        // Once the photo is handed over, it's left alone.
        assertNotNull(crop.take());
        assertNull(crop.take());
        assertFalse(crop.dispatchTouchEvent(android.view.MotionEvent.obtain(pinch, pinch + 900, android.view.MotionEvent.ACTION_DOWN, cx, cy, 0)));
        assertEquals(closer, crop.picked());
    }

    /** Dragging moves the photo under the frame, pinching sizes it, and the frame never leaves the photo. */
    @Test public void theFrameStaysInsideThePhotoHoweverItsDraggedOrPinched() {
        InstantCropView.Square square = new InstantCropView.Square(300, 100);
        assertEquals(new android.graphics.RectF(100, 0, 200, 100), square.rect());
        // The photo dragged right by half the frame shows what was to the left.
        square.drag(250, 0, 500);
        assertEquals(new android.graphics.RectF(50, 0, 150, 100), square.rect());
        // Past the edge it stops there, and it can't move up or down at all at this size.
        square.drag(5_000, 300, 500);
        assertEquals(new android.graphics.RectF(0, 0, 100, 100), square.rect());
        square.drag(-50_000, -300, 500);
        assertEquals(new android.graphics.RectF(200, 0, 300, 100), square.rect());

        // Pinched to twice the size around the frame's middle, the middle stays put.
        square = new InstantCropView.Square(300, 100);
        square.pinch(2f, 0, 0, 500);
        assertEquals(new android.graphics.RectF(125, 25, 175, 75), square.rect());
        // Around the frame's top left corner, that corner's part of the photo stays under it.
        square = new InstantCropView.Square(300, 100);
        square.pinch(2f, -250, -250, 500);
        assertEquals(new android.graphics.RectF(100, 0, 150, 50), square.rect());
        // It goes in to a sixth of the shorter side and no further, and back out to all of it and no further.
        square.pinch(1_000f, 0, 0, 500);
        assertEquals(100f / InstantCropView.Square.MOST_ZOOM, square.side, 0.001f);
        square.pinch(0.0001f, 0, 0, 500);
        assertEquals(100f, square.side, 0.001f);
        assertEquals(0f, square.rect().top, 0.001f);
        // A pinch that makes no sense changes nothing.
        android.graphics.RectF before = square.rect();
        for (float factor : new float[] {0f, -1f, Float.NaN, Float.POSITIVE_INFINITY}) square.pinch(factor, 10, 10, 500);
        assertEquals(before, square.rect());
    }

    @Test public void closingThePickScreenWithNothingPickedFreesTheShutter() {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.hold(camera(120, 160));
        try (ActivityController<InstantPickActivity> controller = Robolectric.buildActivity(InstantPickActivity.class).setup()) {
            ShadowActivity screen = shadowOf(controller.get());
            screen.receiveResult(screen.getNextStartedActivityForResult().intent, Activity.RESULT_CANCELED, null);
            assertTrue(controller.get().isFinishing());
        }
        assertEquals(1, shutter.dropped);

        // A gallery that says OK but hands nothing back is a back-out too.
        shutter.hold(camera(120, 160));
        try (ActivityController<InstantPickActivity> controller = Robolectric.buildActivity(InstantPickActivity.class).setup()) {
            ShadowActivity screen = shadowOf(controller.get());
            screen.receiveResult(screen.getNextStartedActivityForResult().intent, Activity.RESULT_OK, new Intent());
            assertTrue(controller.get().isFinishing());
        }
        assertEquals(2, shutter.dropped);

        // Closed some other way before the gallery answered.
        shutter.hold(camera(120, 160));
        ActivityController<InstantPickActivity> closed = Robolectric.buildActivity(InstantPickActivity.class).setup();
        closed.get().finish();
        closed.pause().stop().destroy();
        assertEquals(3, shutter.dropped);
        assertFalse(InstantGallery.holding());
        assertTrue(shutter.sent.isEmpty());
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void withTheGalleryAppGoneThePickScreenSaysSoAndFreesTheShutter() {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.hold(camera(120, 160));
        shadowOf(app.getPackageManager()).removeResolveInfosForIntent(new Intent(Intent.ACTION_PICK).setType("image/*"), "com.example.gallery");
        // The shutter's own start of the pick screen comes off the shared queue first.
        Intent opened = shadowOf(app).getNextStartedActivity();
        assertEquals(InstantPickActivity.class.getName(), opened.getComponent().getClassName());
        try (ActivityController<InstantPickActivity> controller = Robolectric.buildActivity(InstantPickActivity.class).setup()) {
            assertNull("The pick screen opened something with no gallery app", shadowOf(app).getNextStartedActivity());
            assertTrue(controller.get().isFinishing());
            assertEquals(new SettingsText(app).get("gallery_missing"), ShadowToast.getTextOfLatestToast());
        }
        assertEquals(1, shutter.dropped);
        assertFalse(InstantGallery.holding());
    }

    @Test public void aPictureThatCantBeReadSaysSoAndFreesTheShutter() {
        installGallery();
        switchOn();
        Shutter shutter = new Shutter();
        shutter.hold(camera(120, 160));
        boolean[] done = {false};
        pick(Uri.fromFile(new File(app.getCacheDir(), "no-such-photo.png")), null, () -> done[0] = true);
        assertTrue(done[0]);
        assertEquals(new SettingsText(app).get("gallery_failed"), ShadowToast.getTextOfLatestToast());
        assertEquals(1, shutter.dropped);
        assertFalse(InstantGallery.holding());
        assertTrue("A missing file isn't a failure of the control", Settings.hookErrors.isEmpty());
    }
}
