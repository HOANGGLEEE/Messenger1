package app.hushmessenger.extension;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * The pick screen the Instants shutter starts with Send Instants from your gallery on. It opens the phone's gallery app
 * for one photo, then shows that photo under a square frame ({@link InstantCropView}) to choose what goes out, and hands
 * the choice to [InstantGallery]. It stays until the photo is read, since the gallery's read grant goes with this screen.
 * Not exported, and it draws nothing until a photo is picked.
 */
public final class InstantPickActivity extends Activity {
    private static final int PICK = 1;
    private static final String CHOOSING = "choosing";
    /** Whether the gallery answered, with a photo or without. */
    private boolean picked;
    /** Whether the held press got its answer: the photo to send, or a back-out. */
    private boolean answered;
    /** The picked photo under its frame, once it's read. */
    private InstantCropView crop;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            // Android made this screen again after the gallery answered, and the photo went with the old one.
            if (state.getBoolean(CHOOSING)) {
                answered = true;
                InstantGallery.canceled();
                finish();
            }
            // Otherwise it was stopped while the gallery app was open, and the gallery's answer still comes back here.
            return;
        }
        try {
            Intent pick = InstantGallery.pickIntent(this);
            if (pick == null) {
                give("gallery_missing");
                return;
            }
            startActivityForResult(pick, PICK);
        } catch (ActivityNotFoundException error) {
            give("gallery_missing");
        } catch (RuntimeException error) {
            Settings.hookFailedPrivately(InstantGallery.KEY, "Can't open your gallery app", error);
            give("gallery_failed");
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != PICK || picked || answered) return;
        picked = true;
        Uri photo = resultCode == RESULT_OK ? first(data) : null;
        if (photo == null) {
            answered = true;
            InstantGallery.canceled();
            finish();
            return;
        }
        InstantGallery.open(getApplicationContext(), photo, this::choose);
    }

    /** The picked photo, read: shown under the frame, or null when it couldn't be, which has already been said. */
    private void choose(Bitmap photo) {
        if (photo == null) {
            // The held press was dropped with the failure.
            answered = true;
            finish();
            return;
        }
        if (answered || isFinishing() || isDestroyed()) {
            photo.recycle();
            return;
        }
        try {
            show(photo);
        } catch (RuntimeException error) {
            Settings.hookFailedPrivately(InstantGallery.KEY, "Can't show the picked photo", error);
            crop = null;
            photo.recycle();
            give("gallery_failed");
        }
    }

    private void show(Bitmap photo) {
        SettingsText text = new SettingsText(this);
        float density = getResources().getDisplayMetrics().density;
        int gap = Math.round(16 * density);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        crop = new InstantCropView(this, photo);
        crop.setTag("instant_crop");
        crop.setContentDescription(text.get("instant_crop_hint"));
        root.addView(crop, new FrameLayout.LayoutParams(-1, -1));

        TextView hint = new TextView(this);
        hint.setText(text.get("instant_crop_hint"));
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(15);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(gap, gap, gap, gap);
        root.addView(hint, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(gap, gap, gap, gap);
        Button cancel = button(text.get("instant_crop_cancel"), false, density);
        cancel.setTag("instant_crop_cancel");
        cancel.setOnClickListener(clicked -> finish());
        Button send = button(text.get("instant_crop_send"), true, density);
        send.setTag("instant_crop_send");
        send.setOnClickListener(clicked -> send());
        bar.addView(cancel, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(0, -2, 1);
        sendParams.setMarginStart(gap);
        bar.addView(send, sendParams);
        root.addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        // The screen runs under the status and navigation bars, so the words and buttons move in from them.
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int[] bars = bars(insets);
            hint.setPadding(gap + bars[0], gap + bars[1], gap + bars[2], gap);
            bar.setPadding(gap + bars[0], gap, gap + bars[2], gap + bars[3]);
            return insets;
        });
        setContentView(root);
    }

    /** How far the system's bars and the camera cutout reach in from the left, top, right and bottom. */
    @SuppressWarnings("deprecation")
    private static int[] bars(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets in = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            return new int[] {in.left, in.top, in.right, in.bottom};
        }
        return new int[] {insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(),
            insets.getSystemWindowInsetBottom()};
    }

    private Button button(String label, boolean filled, float density) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTextColor(filled ? Color.BLACK : Color.WHITE);
        button.setMinHeight(Math.round(48 * density));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(24 * density);
        if (filled) shape.setColor(Color.WHITE);
        else {
            shape.setColor(0x33FFFFFF);
            shape.setStroke(Math.round(density), 0x99FFFFFF);
        }
        button.setBackground(shape);
        button.setStateListAnimator(null);
        return button;
    }

    /** Send: the square under the frame goes out, and the screen stays until the shutter has run again with it. */
    private void send() {
        InstantCropView from = crop;
        if (answered || from == null) return;
        RectF square = from.picked();
        Bitmap photo = from.take();
        if (photo == null) return;
        answered = true;
        crop = null;
        View cancel = from.getRootView().findViewWithTag("instant_crop_cancel"), send = from.getRootView().findViewWithTag("instant_crop_send");
        if (cancel != null) cancel.setEnabled(false);
        if (send != null) send.setEnabled(false);
        InstantGallery.send(getApplicationContext(), photo, square, this::finish);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean(CHOOSING, picked && !answered);
    }

    @Override protected void onDestroy() {
        // Closed without Send, so the held press is dropped and the shutter frees up.
        if (!answered && isFinishing()) {
            answered = true;
            InstantGallery.canceled();
        }
        if (crop != null) {
            Bitmap photo = crop.take();
            crop = null;
            if (photo != null) photo.recycle();
        }
        super.onDestroy();
    }

    /** The picked photo: the result's data, or the first item a gallery that answers in ClipData sends. */
    static Uri first(Intent data) {
        if (data == null) return null;
        if (data.getData() != null) return data.getData();
        ClipData clip = data.getClipData();
        return clip != null && clip.getItemCount() > 0 ? clip.getItemAt(0).getUri() : null;
    }

    /** Ends with nothing picked, saying why. */
    private void give(String message) {
        answered = true;
        InstantGallery.canceled();
        Toast.makeText(this, new SettingsText(this).get(message), Toast.LENGTH_LONG).show();
        finish();
    }
}
