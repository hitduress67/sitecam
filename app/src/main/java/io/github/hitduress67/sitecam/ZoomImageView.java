package io.github.hitduress67.sitecam;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

/**
 * ImageView with fit-to-screen, pinch zoom (up to 6x the fit scale),
 * drag to pan while zoomed, double-tap to toggle zoom, and horizontal
 * fling callbacks for prev/next while not zoomed.
 */
public class ZoomImageView extends ImageView {
    interface OnSwipeListener {
        void onSwipeLeft();
        void onSwipeRight();
    }

    private final Matrix matrix = new Matrix();
    private final PointF lastTouch = new PointF();
    private float fitScale = 1f;
    private float scale = 1f;
    private boolean dragging;
    private OnSwipeListener swipeListener;
    /** Reused per touch event; allocating float[9] at 60-120 Hz
     *  during pinch/pan was steady GC churn. */
    private final float[] matrixValues = new float[9];
    private ZoomImageView syncPeer;
    private boolean applyingSync;

    /** Mirror zoom/pan to another view (before/after compare). */
    void setSyncPeer(ZoomImageView peer) { syncPeer = peer; }

    private void notifySync() {
        if (syncPeer == null || applyingSync || getWidth() == 0) return;
        matrix.getValues(matrixValues);
        syncPeer.applySync(fitScale == 0 ? 1f : scale / fitScale,
                matrixValues[Matrix.MTRANS_X] / getWidth(),
                matrixValues[Matrix.MTRANS_Y] / getHeight());
    }

    private void applySync(float relativeScale, float txFraction, float tyFraction) {
        Drawable drawable = getDrawable();
        if (drawable == null || getWidth() == 0 || fitScale == 0) return;
        applyingSync = true;
        scale = clamp(fitScale * relativeScale, fitScale, fitScale * 6f);
        matrix.reset();
        matrix.setScale(scale, scale);
        matrix.postTranslate(txFraction * getWidth(), tyFraction * getHeight());
        clampTranslation();
        setImageMatrix(matrix);
        applyingSync = false;
    }

    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;

    public ZoomImageView(Context context) {
        super(context);
        setScaleType(ScaleType.MATRIX);
        setContentDescription("Photo. Pinch to zoom, double-tap to "
                + "toggle zoom, swipe for previous or next.");
        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        float target = clamp(scale * detector.getScaleFactor(),
                                fitScale, fitScale * 6f);
                        if (target == scale) return true;
                        float factor = target / scale;
                        scale = target;
                        matrix.postScale(factor, factor,
                                detector.getFocusX(), detector.getFocusY());
                        clampTranslation();
                        setImageMatrix(matrix);
                        notifySync();
                        return true;
                    }
                });
        gestureDetector = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
                        if (scale > fitScale * 1.05f) {
                            fitToView();
                            notifySync();
                        } else {
                            float target = fitScale * 2.5f;
                            float factor = target / scale;
                            scale = target;
                            matrix.postScale(factor, factor, e.getX(), e.getY());
                            clampTranslation();
                            setImageMatrix(matrix);
                            notifySync();
                        }
                        return true;
                    }

                    @Override
                    public boolean onFling(MotionEvent e1, MotionEvent e2,
                                           float velocityX, float velocityY) {
                        if (e1 == null || e2 == null || swipeListener == null
                                || scale > fitScale * 1.05f) {
                            return false;
                        }
                        float dx = e2.getX() - e1.getX();
                        float dy = e2.getY() - e1.getY();
                        if (Math.abs(dx) > 80 && Math.abs(dx) > Math.abs(dy) * 1.5f
                                && Math.abs(velocityX) > 200) {
                            if (dx < 0) swipeListener.onSwipeLeft();
                            else swipeListener.onSwipeRight();
                            return true;
                        }
                        return false;
                    }
                });
    }

    void setOnSwipeListener(OnSwipeListener listener) {
        swipeListener = listener;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        // A caption wrapping or an overlay resizing must not throw
        // away the user's zoom; only an unzoomed view refits.
        if (scale <= fitScale * 1.05f || getDrawable() == null) {
            fitToView();
        } else {
            float relative = fitScale == 0 ? 1f : scale / fitScale;
            Drawable drawable = getDrawable();
            int dw = drawable.getIntrinsicWidth();
            int dh = drawable.getIntrinsicHeight();
            if (dw > 0 && dh > 0 && w > 0 && h > 0) {
                fitScale = Math.min((float) w / dw, (float) h / dh);
                float target = clamp(fitScale * relative,
                        fitScale, fitScale * 6f);
                float factor = scale == 0 ? 1f : target / scale;
                scale = target;
                matrix.postScale(factor, factor, w / 2f, h / 2f);
                clampTranslation();
                setImageMatrix(matrix);
            }
        }
    }

    @Override
    public void setImageBitmap(android.graphics.Bitmap bitmap) {
        super.setImageBitmap(bitmap);
        if (bitmap == null) {
            scale = fitScale;
            matrix.reset();
            setImageMatrix(matrix);
            return;
        }
        fitToView();
    }

    private void fitToView() {
        Drawable drawable = getDrawable();
        if (drawable == null || getWidth() == 0 || getHeight() == 0) return;
        int dw = drawable.getIntrinsicWidth();
        int dh = drawable.getIntrinsicHeight();
        if (dw <= 0 || dh <= 0) return;
        fitScale = Math.min((float) getWidth() / dw, (float) getHeight() / dh);
        scale = fitScale;
        matrix.reset();
        matrix.setScale(fitScale, fitScale);
        matrix.postTranslate((getWidth() - dw * fitScale) / 2f,
                (getHeight() - dh * fitScale) / 2f);
        setImageMatrix(matrix);
    }

    private void clampTranslation() {
        Drawable drawable = getDrawable();
        if (drawable == null) return;
        float[] values = matrixValues;
        matrix.getValues(values);
        float contentW = drawable.getIntrinsicWidth() * scale;
        float contentH = drawable.getIntrinsicHeight() * scale;
        float tx = contentW <= getWidth()
                ? (getWidth() - contentW) / 2f
                : clamp(values[Matrix.MTRANS_X], getWidth() - contentW, 0f);
        float ty = contentH <= getHeight()
                ? (getHeight() - contentH) / 2f
                : clamp(values[Matrix.MTRANS_Y], getHeight() - contentH, 0f);
        values[Matrix.MTRANS_X] = tx;
        values[Matrix.MTRANS_Y] = ty;
        matrix.setValues(values);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        scaleDetector.onTouchEvent(event);
        gestureDetector.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lastTouch.set(event.getX(), event.getY());
                dragging = true;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                dragging = false;
                break;
            case MotionEvent.ACTION_POINTER_UP:
                // Remaining finger must not jump the pan.
                dragging = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (dragging && !scaleDetector.isInProgress()
                        && scale > fitScale * 1.01f
                        && (event.getX() != lastTouch.x
                                || event.getY() != lastTouch.y)) {
                    matrix.postTranslate(event.getX() - lastTouch.x,
                            event.getY() - lastTouch.y);
                    clampTranslation();
                    setImageMatrix(matrix);
                    notifySync();
                }
                lastTouch.set(event.getX(), event.getY());
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                performClick();
                break;
            default:
                break;
        }
        return true;
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }
}
