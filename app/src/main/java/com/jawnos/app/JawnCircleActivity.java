package com.jawnos.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * One-shot, full-screen "circle to look at" surface for JawnOS.
 *
 * The user draws a closed shape over whatever is on screen (the manifest
 * theme is assumed translucent by whoever wires this activity up; this file
 * sets no theme and uses no layout XML). Motion is tracked the same way the
 * companion face's drag gesture tracks it in {@code JawnCompanionOverlay}
 * ({@code Drag.circleTrack}): samples at least 4dp apart, sweep accumulated
 * from {@code atan2} heading deltas, and completion at a large sweep or by
 * closing the loop back near the start point.
 *
 * Result contract (result code {@link Activity#RESULT_OK}):
 * <ul>
 *   <li>{@link #EXTRA_MIN_X}, {@link #EXTRA_MIN_Y}, {@link #EXTRA_MAX_X},
 *       {@link #EXTRA_MAX_Y} - floats, raw screen pixels. Internally the
 *       trail is held in view coordinates; because this activity is
 *       full-screen at (0, 0) under its intended theme, view coordinates
 *       and raw screen pixels coincide (the extras add the view's
 *       on-screen location, which is (0, 0) in that case, so the equality
 *       also holds if the window ever gains an inset).</li>
 *   <li>{@link #EXTRA_TRAIL} - {@code float[]}, flattened x, y pairs in the
 *       same raw screen pixels.</li>
 *   <li>{@link #EXTRA_SHAPE} - String: "circle", "ellipse", "square" or
 *       "rectangle" (the vocabulary {@code JawnCompanionOverlay}'s
 *       classifier already uses); "circle" when unsure.</li>
 * </ul>
 *
 * A tap (up with no drag movement), an incomplete drag lifted, an
 * ACTION_CANCEL, a touch outside, or Back exits with
 * {@link Activity#RESULT_CANCELED} and no data.
 */
public class JawnCircleActivity extends Activity {

    public static final String EXTRA_MIN_X = "minX";
    public static final String EXTRA_MIN_Y = "minY";
    public static final String EXTRA_MAX_X = "maxX";
    public static final String EXTRA_MAX_Y = "maxY";
    public static final String EXTRA_TRAIL = "trail";
    public static final String EXTRA_SHAPE = "shape";

    // Detection thresholds. Style and most values mirror JawnCompanionOverlay
    // (CIRCLE_START_DEG there is also 90, samples there are also 4dp), with
    // the two values this surface was specified with: completion at 300
    // degrees (overlay: 330) and a 90dp minimum span (overlay: 100dp).
    private static final double CIRCLE_START_DEG = 90.0;
    private static final double CIRCLE_COMPLETE_DEG = 300.0;
    /** Closing the loop counts too: a coarse trail undershoots the heading
     *  sweep, so returning near the start after this much sweep completes. */
    private static final double CIRCLE_CLOSE_DEG = 270.0;
    private static final float CIRCLE_MIN_SPAN_DP = 90f;
    private static final float CIRCLE_SAMPLE_MIN_DP = 4f;
    /** Drag movement (dp) before a touch counts as dragging, not a tap;
     *  mirrors the companion drag's threshold. */
    private static final float TOUCH_SLOP_DP = 8f;
    /** Closed-loop tolerance: at least 30px, else 25% of the smaller span. */
    private static final float CLOSE_MIN_PX = 30f;
    private static final float CLOSE_FRACTION = 0.25f;
    /** How long the green (complete) trail stays up after setResult. */
    private static final long COMPLETE_HOLD_MS = 250L;

    private static final int COLOR_INCOMPLETE = 0xFFFBEA00;
    private static final int COLOR_COMPLETE = 0xFF35D461;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private CircleView circleView;
    private boolean completing;
    private boolean finished;
    private Intent pendingResult;
    private final Runnable completeRunnable = new Runnable() {
        @Override public void run() {
            // Hide the trail first so any fallback frame is the app
            // underneath, not our drawing. Prefer accessibility text from the
            // circled region when enabled; otherwise fall back to the existing
            // MediaProjection capture and crop path.
            if (circleView != null) { circleView.setVisibility(View.INVISIBLE); }
            final Intent result = pendingResult;
            if (result == null) {
                finished = true;
                finish();
                return;
            }
            final float minX = result.getFloatExtra(EXTRA_MIN_X, 0);
            final float minY = result.getFloatExtra(EXTRA_MIN_Y, 0);
            final float maxX = result.getFloatExtra(EXTRA_MAX_X, 0);
            final float maxY = result.getFloatExtra(EXTRA_MAX_Y, 0);
            final float[] trail = result.getFloatArrayExtra(EXTRA_TRAIL);
            final String shape = result.getStringExtra(EXTRA_SHAPE);
            new Thread(new Runnable() {
                @Override public void run() {
                    String region = JawnAccessibilityService.regionText(
                        getApplicationContext(), minX, minY, maxX, maxY);
                    if (region != null && !region.isEmpty()) {
                        JawnCompanionOverlay.postLookText(
                            getApplicationContext(), region, shape);
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                finished = true;
                                finish();
                            }
                        });
                        return;
                    }
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            screenshotFallback(minX, minY, maxX, maxY, trail, shape);
                        }
                    });
                }
            }, "jawn-circle-look").start();
        }
    };

    private void screenshotFallback(final float minX, final float minY,
                                    final float maxX, final float maxY,
                                    final float[] trail, final String shape) {
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                android.graphics.Bitmap accessShot =
                    JawnAccessibilityService.takeAccessibilityScreenshot(
                        JawnCircleActivity.this);
                if (accessShot != null) {
                    if (pendingResult != null) {
                        JawnCompanionOverlay.lookAtScreenCrop(
                            JawnCircleActivity.this, accessShot,
                            minX, minY, maxX, maxY, trail, shape);
                    } else {
                        accessShot.recycle();
                    }
                    finished = true;
                    finish();
                    return;
                }
                JawnScreenCapture.capture(JawnCircleActivity.this, new JawnScreenCapture.Callback() {
                    @Override public void onBitmap(android.graphics.Bitmap bitmap) {
                        if (bitmap != null && pendingResult != null) {
                            JawnCompanionOverlay.lookAtScreenCrop(
                                JawnCircleActivity.this, bitmap,
                                minX, minY, maxX, maxY, trail, shape);
                        } else {
                            JawnLog.append("circle activity: screen capture unavailable");
                            if (bitmap != null) { bitmap.recycle(); }
                        }
                        finished = true;
                        finish();
                    }
                });
            }
        }, 80);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        circleView = new CircleView();
        circleView.setBackgroundColor(Color.TRANSPARENT);
        setContentView(circleView);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (!completing) {
            cancelAndFinish();
        }
    }

    private void cancelAndFinish() {
        if (finished || completing) {
            return;
        }
        finished = true;
        setResult(RESULT_CANCELED);
        finish();
    }

    /** Called by the view the moment the trail first counts as complete. */
    private void onCircleComplete() {
        if (finished || completing || circleView == null) {
            return;
        }
        completing = true;
        pendingResult = buildResultIntent();
        setResult(RESULT_OK, pendingResult);
        // Hold the green circle a beat so the completion reads, then finish
        // (mirrors the companion overlay's post-completion hold, shorter here).
        handler.postDelayed(completeRunnable, COMPLETE_HOLD_MS);
    }

    private Intent buildResultIntent() {
        int[] location = new int[2];
        circleView.getLocationOnScreen(location);
        float offsetX = location[0];
        float offsetY = location[1];
        List<float[]> points = circleView.points;
        float[] trail = new float[points.size() * 2];
        for (int i = 0; i < points.size(); i++) {
            trail[i * 2] = points.get(i)[0] + offsetX;
            trail[i * 2 + 1] = points.get(i)[1] + offsetY;
        }
        Intent intent = new Intent();
        intent.putExtra(EXTRA_MIN_X, circleView.minX + offsetX);
        intent.putExtra(EXTRA_MIN_Y, circleView.minY + offsetY);
        intent.putExtra(EXTRA_MAX_X, circleView.maxX + offsetX);
        intent.putExtra(EXTRA_MAX_Y, circleView.maxY + offsetY);
        intent.putExtra(EXTRA_TRAIL, trail);
        String shape = circleView.shape != null
            ? circleView.shape : circleClassify(points);
        intent.putExtra(EXTRA_SHAPE, shape);
        return intent;
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    /** Algebraic (Kasa) circle fit over the trail: {cx, cy, r} or null.
     *  Same fit as JawnCompanionOverlay.circleFit. */
    private static float[] circleFit(List<float[]> points) {
        int n = points == null ? 0 : points.size();
        if (n < 8) {
            return null;
        }
        double sx = 0, sy = 0, sxx = 0, syy = 0, sxy = 0, sz = 0, sxz = 0, syz = 0;
        for (float[] pt : points) {
            double x = pt[0], y = pt[1], z = x * x + y * y;
            sx += x; sy += y; sxx += x * x; syy += y * y; sxy += x * y;
            sz += z; sxz += x * z; syz += y * z;
        }
        double[][] a = {{sxx, sxy, sx, sxz}, {sxy, syy, sy, syz}, {sx, sy, n, sz}};
        for (int i = 0; i < 3; i++) {
            int piv = i;
            for (int r = i + 1; r < 3; r++) {
                if (Math.abs(a[r][i]) > Math.abs(a[piv][i])) {
                    piv = r;
                }
            }
            if (Math.abs(a[piv][i]) < 1e-9) {
                return null;
            }
            double[] tmp = a[i]; a[i] = a[piv]; a[piv] = tmp;
            double div = a[i][i];
            for (int j = i; j < 4; j++) {
                a[i][j] /= div;
            }
            for (int r = 0; r < 3; r++) {
                if (r == i) {
                    continue;
                }
                double f = a[r][i];
                for (int j = i; j < 4; j++) {
                    a[r][j] -= f * a[i][j];
                }
            }
        }
        double cx = a[0][3] / 2, cy = a[1][3] / 2;
        double radSq = a[2][3] + (a[0][3] * a[0][3] + a[1][3] * a[1][3]) / 4;
        if (!(radSq > 0)) {
            return null;
        }
        return new float[]{(float) cx, (float) cy, (float) Math.sqrt(radSq)};
    }

    /** What closed shape the trail drew: "circle", "ellipse", "square" or
     *  "rectangle"; "circle" when unsure. The JawnCompanionOverlay
     *  classifier, kept whole rather than reduced to a corner-distance
     *  shortcut: mean distance to the ideal rectangle perimeter versus the
     *  ideal ellipse decides rectilinear vs elliptical (tolerant of rounded
     *  corners, which a corner-proximity threshold is not - verified on
     *  synthetic rounded rectangles), and bounding-box aspect decides
     *  squareish vs elongated within the winning family. */
    private static String circleClassify(List<float[]> points) {
        if (points == null || points.size() < 12) {
            return "circle";
        }
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (float[] pt : points) {
            minX = Math.min(minX, pt[0]); maxX = Math.max(maxX, pt[0]);
            minY = Math.min(minY, pt[1]); maxY = Math.max(maxY, pt[1]);
        }
        float w = maxX - minX, h = maxY - minY;
        if (w < 1 || h < 1) {
            return "circle";
        }
        float cx = (minX + maxX) / 2, cy = (minY + maxY) / 2;
        float[][] edges = {{minX, minY, maxX, minY}, {maxX, minY, maxX, maxY},
            {maxX, maxY, minX, maxY}, {minX, maxY, minX, minY}};
        double dRect = 0, dEllipse = 0;
        for (float[] pt : points) {
            double best = Double.MAX_VALUE;
            for (float[] e : edges) {
                double vx = e[2] - e[0], vy = e[3] - e[1];
                double lenSq = vx * vx + vy * vy;
                double t = lenSq > 0
                    ? ((pt[0] - e[0]) * vx + (pt[1] - e[1]) * vy) / lenSq : 0;
                t = Math.max(0, Math.min(1, t));
                double d = Math.hypot(pt[0] - (e[0] + t * vx),
                                      pt[1] - (e[1] + t * vy));
                if (d < best) {
                    best = d;
                }
            }
            dRect += best;
            double nx = (pt[0] - cx) / (w / 2), ny = (pt[1] - cy) / (h / 2);
            double s = Math.hypot(nx, ny);
            if (s > 1e-9) {
                dEllipse += Math.hypot(pt[0] - (cx + (pt[0] - cx) / s),
                                       pt[1] - (cy + (pt[1] - cy) / s));
            }
        }
        dRect /= points.size();
        dEllipse /= points.size();
        double aspect = (double) w / h;
        boolean squareish = aspect >= 0.82 && aspect <= 1.22;
        if (dRect <= dEllipse) {
            return squareish ? "square" : "rectangle";
        }
        return squareish ? "circle" : "ellipse";
    }

    /** The drawing surface: trail plus fitted circle live, yellow while
     *  incomplete and green once complete (as the companion overlay). */
    private final class CircleView extends View {
        private final List<float[]> points = new ArrayList<>();
        private float[] fit;
        private String shape;
        private boolean started;
        private boolean complete;
        private double sweep;
        private double heading;
        private boolean hasHeading;
        private float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        private float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;

        private boolean tracking;
        private boolean moved;
        private int primaryPointerId = -1;
        private float downX;
        private float downY;

        CircleView() {
            super(JawnCircleActivity.this);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!points.isEmpty()) {
                Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                paint.setColor(complete ? COLOR_COMPLETE : COLOR_INCOMPLETE);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(2f, dp(3)));
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeCap(Paint.Cap.ROUND);
                if (points.size() >= 2) {
                    Path path = new Path();
                    path.moveTo(points.get(0)[0], points.get(0)[1]);
                    for (int i = 1; i < points.size(); i++) {
                        path.lineTo(points.get(i)[0], points.get(i)[1]);
                    }
                    canvas.drawPath(path, paint);
                }
                if (complete && shape != null) {
                    paint.setPathEffect(new DashPathEffect(
                        new float[]{dp(10), dp(7)}, 0));
                    if ("square".equals(shape) || "rectangle".equals(shape)) {
                        canvas.drawRect(minX, minY, maxX, maxY, paint);
                    } else {
                        canvas.drawOval(minX, minY, maxX, maxY, paint);
                    }
                    paint.setPathEffect(null);
                } else if (fit != null) {
                    paint.setPathEffect(new DashPathEffect(
                        new float[]{dp(10), dp(7)}, 0));
                    canvas.drawCircle(fit[0], fit[1], fit[2], paint);
                    paint.setPathEffect(null);
                }
            } else if (!completing && !finished) {
                Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
                hint.setColor(0xE6FFFFFF);
                hint.setTextAlign(Paint.Align.CENTER);
                hint.setTextSize(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 16,
                    getResources().getDisplayMetrics()));
                hint.setShadowLayer(dp(6), 0, dp(2), Color.BLACK);
                canvas.drawText("Circle what you want Jawn to look at",
                    getWidth() / 2f, dp(72), hint);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (finished || completing) {
                return true;
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    if (tracking) {
                        return true;
                    }
                    tracking = true;
                    moved = false;
                    primaryPointerId = event.getPointerId(0);
                    downX = event.getX(0);
                    downY = event.getY(0);
                    resetTrail();
                    return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN:
                    // Only the primary pointer drives the gesture.
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (!tracking) {
                        return true;
                    }
                    int index = event.findPointerIndex(primaryPointerId);
                    if (index < 0) {
                        return true;
                    }
                    float x = event.getX(index);
                    float y = event.getY(index);
                    if (!moved
                            && Math.hypot(x - downX, y - downY) < dp(TOUCH_SLOP_DP)) {
                        return true;
                    }
                    moved = true;
                    track(x, y);
                    return true;
                }
                case MotionEvent.ACTION_POINTER_UP: {
                    int index = event.getActionIndex();
                    if (tracking && event.getPointerId(index) == primaryPointerId) {
                        endGesture(event.getX(index), event.getY(index));
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    if (tracking && event.getPointerId(0) == primaryPointerId) {
                        endGesture(event.getX(0), event.getY(0));
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    tracking = false;
                    cancelAndFinish();
                    return true;
                case MotionEvent.ACTION_OUTSIDE:
                    if (!tracking) {
                        cancelAndFinish();
                    }
                    return true;
                default:
                    return true;
            }
        }

        /** One trail sample (simplified Drag.circleTrack): spacing gate,
         *  heading-delta sweep, span gate, completion by sweep or closure. */
        private void track(float x, float y) {
            if (!points.isEmpty()) {
                float[] last = points.get(points.size() - 1);
                float dx = x - last[0], dy = y - last[1];
                if (Math.hypot(dx, dy) < dp(CIRCLE_SAMPLE_MIN_DP)) {
                    return;
                }
                double newHeading = Math.atan2(dy, dx);
                if (hasHeading) {
                    double delta = newHeading - heading;
                    while (delta > Math.PI) {
                        delta -= 2 * Math.PI;
                    }
                    while (delta < -Math.PI) {
                        delta += 2 * Math.PI;
                    }
                    sweep += Math.toDegrees(delta);
                }
                heading = newHeading;
                hasHeading = true;
            }
            points.add(new float[]{x, y});
            minX = Math.min(minX, x); maxX = Math.max(maxX, x);
            minY = Math.min(minY, y); maxY = Math.max(maxY, y);
            float w = maxX - minX, h = maxY - minY;
            if (!started
                    && Math.abs(sweep) >= CIRCLE_START_DEG
                    && Math.max(w, h) >= dp(CIRCLE_MIN_SPAN_DP)) {
                started = true;
            }
            if (started) {
                fit = circleFit(points);
            }
            if (!complete && started
                    && w >= dp(CIRCLE_MIN_SPAN_DP)
                    && h >= dp(CIRCLE_MIN_SPAN_DP)) {
                double swept = Math.abs(sweep);
                float[] first = points.get(0);
                boolean closed = swept >= CIRCLE_CLOSE_DEG - 5
                    && Math.hypot(x - first[0], y - first[1])
                        <= Math.max(CLOSE_MIN_PX, Math.min(w, h) * CLOSE_FRACTION);
                if (swept >= CIRCLE_COMPLETE_DEG || closed) {
                    complete = true;
                    shape = circleClassify(points);
                    invalidate();
                    onCircleComplete();
                    return;
                }
            }
            invalidate();
        }

        private void endGesture(float x, float y) {
            tracking = false;
            primaryPointerId = -1;
            if (finished || completing) {
                return;
            }
            // Completion already fired (and scheduled the green hold) during
            // the move that crossed the threshold. Anything else lifted -
            // a tap with no drag movement, or an incomplete drag - cancels.
            boolean tap = !moved
                || Math.hypot(x - downX, y - downY) < dp(TOUCH_SLOP_DP);
            if (tap || !complete) {
                cancelAndFinish();
            }
        }

        private void resetTrail() {
            points.clear();
            fit = null;
            shape = null;
            started = false;
            complete = false;
            sweep = 0;
            heading = 0;
            hasHeading = false;
            minX = Float.MAX_VALUE; maxX = -Float.MAX_VALUE;
            minY = Float.MAX_VALUE; maxY = -Float.MAX_VALUE;
        }
    }
}
