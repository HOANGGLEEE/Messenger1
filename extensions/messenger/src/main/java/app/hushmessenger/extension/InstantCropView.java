package app.hushmessenger.extension;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

/**
 * Shows a picked photo under a square frame, for choosing what goes out as the Instant ({@link InstantGallery}). A drag
 * moves the photo and a pinch sizes it, and the frame always stays inside the photo, so what's in it is what's sent.
 */
@SuppressLint("ViewConstructor")
final class InstantCropView extends View {
    /** The square of a photo the frame shows: where its middle is and how long its side, in the photo's own pixels. */
    static final class Square {
        /** How far in the frame goes: down to a sixth of the photo's shorter side. */
        static final float MOST_ZOOM = 6f;
        float x, y, side;
        private final int width, height;

        /** The biggest square in the middle of a [width] by [height] photo. */
        Square(int width, int height) {
            this.width = width;
            this.height = height;
            x = width / 2f;
            y = height / 2f;
            side = Math.min(width, height);
        }

        /** Moves the photo by [dx], [dy] of the frame's [frame] pixels, which moves the square the other way. */
        void drag(float dx, float dy, float frame) {
            x -= dx * side / frame;
            y -= dy * side / frame;
            keepInside();
        }

        /**
         * Sizes the photo by [factor] around the point [fx], [fy] from the frame's middle, in the frame's [frame] pixels,
         * so what's under the fingers stays under them.
         */
        void pinch(float factor, float fx, float fy, float frame) {
            if (!(factor > 0) || Float.isInfinite(factor)) return;
            float underX = x + fx * side / frame, underY = y + fy * side / frame;
            float most = Math.min(width, height);
            side = Math.max(Math.max(1f, most / MOST_ZOOM), Math.min(most, side / factor));
            x = underX - fx * side / frame;
            y = underY - fy * side / frame;
            keepInside();
        }

        private void keepInside() {
            float half = side / 2f;
            x = Math.max(half, Math.min(width - half, x));
            y = Math.max(half, Math.min(height - half, y));
        }

        RectF rect() {
            float half = side / 2f;
            return new RectF(x - half, y - half, x + half, y + half);
        }
    }

    private Bitmap photo;
    private final Square square;
    private final RectF frame = new RectF();
    private final Matrix matrix = new Matrix();
    private final Paint photoPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint shade = new Paint();
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ScaleGestureDetector pinch;
    private final float margin;
    /** The finger dragging, and where it was last. */
    private int finger = MotionEvent.INVALID_POINTER_ID;
    private float lastX, lastY;

    InstantCropView(Context context, Bitmap photo) {
        super(context);
        this.photo = photo;
        square = new Square(photo.getWidth(), photo.getHeight());
        float density = context.getResources().getDisplayMetrics().density;
        margin = 24 * density;
        shade.setColor(0xB3000000);
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(2 * density);
        border.setColor(0xFFFFFFFF);
        pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector detector) {
                if (frame.isEmpty()) return true;
                square.pinch(detector.getScaleFactor(), detector.getFocusX() - frame.centerX(), detector.getFocusY() - frame.centerY(),
                    frame.width());
                invalidate();
                return true;
            }
        });
    }

    /** The square picked, in the photo's own pixels. */
    RectF picked() {
        return square.rect();
    }

    /** Hands the photo over and stops drawing it, since whoever takes it may recycle it. Null once it's taken. */
    Bitmap take() {
        Bitmap taken = photo;
        photo = null;
        invalidate();
        return taken;
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        float side = Math.max(1f, Math.min(width, height) - 2 * margin);
        frame.set((width - side) / 2f, (height - side) / 2f, (width + side) / 2f, (height + side) / 2f);
    }

    @Override protected void onDraw(Canvas canvas) {
        Bitmap shown = photo;
        if (shown == null || shown.isRecycled() || frame.isEmpty()) return;
        float scale = frame.width() / square.side;
        matrix.setScale(scale, scale);
        matrix.postTranslate(frame.centerX() - square.x * scale, frame.centerY() - square.y * scale);
        canvas.drawBitmap(shown, matrix, photoPaint);
        // What's outside the frame isn't sent, so it's dimmed.
        canvas.drawRect(0, 0, getWidth(), frame.top, shade);
        canvas.drawRect(0, frame.bottom, getWidth(), getHeight(), shade);
        canvas.drawRect(0, frame.top, frame.left, frame.bottom, shade);
        canvas.drawRect(frame.right, frame.top, getWidth(), frame.bottom, shade);
        canvas.drawRect(frame, border);
    }

    // The buttons under the photo send it as it stands, so nothing here is needed to get through the screen.
    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent event) {
        if (photo == null || frame.isEmpty()) return false;
        pinch.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                follow(event, 0);
                break;
            case MotionEvent.ACTION_MOVE: {
                int at = event.findPointerIndex(finger);
                if (at < 0) break;
                float x = event.getX(at), y = event.getY(at);
                // Two fingers size it, and the detector moves it with them.
                if (!pinch.isInProgress() && event.getPointerCount() == 1) {
                    square.drag(x - lastX, y - lastY, frame.width());
                    invalidate();
                }
                lastX = x;
                lastY = y;
                break;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                // The dragging finger lifted, and another one carries on from where it is.
                int lifted = event.getActionIndex();
                if (event.getPointerId(lifted) == finger) follow(event, lifted == 0 ? 1 : 0);
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                finger = MotionEvent.INVALID_POINTER_ID;
                break;
            default:
        }
        return true;
    }

    private void follow(MotionEvent event, int at) {
        finger = event.getPointerId(at);
        lastX = event.getX(at);
        lastY = event.getY(at);
    }
}
