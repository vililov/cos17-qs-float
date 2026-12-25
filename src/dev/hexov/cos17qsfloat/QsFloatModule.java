package dev.hexov.cos17qsfloat;

import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Turns the brightness/volume fill columns into a liquid that sloshes inside
 * its pill when the shade swipes between Control Center and notifications.
 *
 * <p>The pill position in the window is tracked every frame. Its velocity feeds
 * a small spring: the liquid lags behind the movement and then wobbles back,
 * tilting around the bottom of the pill. The fill drawing is translated and
 * rotated with a clip to the pill shape, so it always stays inside the capsule
 * while the pill background itself does not move.</p>
 */
public final class QsFloatModule implements IXposedHookLoadPackage {

    private static final String TAG = "QsFloat";
    private static final String TARGET_PACKAGE = "com.android.systemui";

    private static final String PILL_CLASS =
            "com.oplus.systemui.qs.base.seek.OplusQsBaseToggleSliderLayout";
    private static final String SEEKBAR_CLASS =
            "com.oplus.systemui.qs.base.seek.OplusQsVerticalSeekBar";
    private static final String COUI_SEEKBAR_CLASS =
            "com.coui.appcompat.seekbar.COUIVerticalSeekBar";

    /** Liquid lag behind the pill movement, seconds. */
    private static final float LAG_S = 0.012f;
    /** Spring stiffness and damping of the liquid. */
    private static final float SPRING = 140f;
    private static final float DAMPING = 14f;
    /** Maximum liquid displacement in dp. */
    private static final float MAX_OFFSET_DP = 10f;
    /** Maximum surface tilt in degrees. */
    private static final float MAX_TILT_DEG = 12f;

    private static final boolean DEBUG = true;
    private static final long DEBUG_INTERVAL_MS = 500L;

    /** Liquid state per seek bar: {offsetX, offsetY, angleDeg}. */
    private static final Map<View, float[]> LIQUID = new WeakHashMap<>();

    /** Pre-draw listeners per pill, so they can be removed on detach. */
    private static final Map<View, ViewTreeObserver.OnPreDrawListener> LISTENERS = new WeakHashMap<>();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        try {
            Class<?> pill = XposedHelpers.findClass(PILL_CLASS, lpparam.classLoader);
            XposedHelpers.findAndHookMethod(pill, "onAttachedToWindow", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    View self = (View) param.thisObject;
                    ViewTreeObserver observer = self.getViewTreeObserver();
                    if (!observer.isAlive()) {
                        return;
                    }
                    ViewTreeObserver.OnPreDrawListener listener = new PillPreDraw(self);
                    observer.addOnPreDrawListener(listener);
                    synchronized (LISTENERS) {
                        LISTENERS.put(self, listener);
                    }
                }
            });
            XposedHelpers.findAndHookMethod(pill, "onDetachedFromWindow", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    View self = (View) param.thisObject;
                    ViewTreeObserver.OnPreDrawListener listener;
                    synchronized (LISTENERS) {
                        listener = LISTENERS.remove(self);
                    }
                    if (listener != null && self.getViewTreeObserver().isAlive()) {
                        self.getViewTreeObserver().removeOnPreDrawListener(listener);
                    }
                }
            });

            Class<?> seekbar = XposedHelpers.findClass(SEEKBAR_CLASS, lpparam.classLoader);
            XposedHelpers.findAndHookMethod(seekbar, "drawActiveMixColorTrack", Canvas.class,
                    new ActiveTrackDrawHook());

            Class<?> couiSeekbar = XposedHelpers.findClass(COUI_SEEKBAR_CLASS, lpparam.classLoader);
            XposedHelpers.findAndHookMethod(couiSeekbar, "drawActiveTrack", Canvas.class,
                    new ActiveTrackDrawHook());

            Log.i(TAG, "hooks installed");
        } catch (Throwable t) {
            XposedBridge.log("[QsFloat] hook failed: " + t);
        }
    }

    /** Simulates the liquid inside one pill and stores the result per seek bar. */
    private static final class PillPreDraw implements ViewTreeObserver.OnPreDrawListener {
        private final WeakReference<View> pillRef;
        private final int[] location = new int[2];
        private float lastX;
        private float lastY;
        private long lastAt;
        private float velocityX;
        private float offsetX;
        private float offsetY;
        private float velocityLiquidX;
        private float lastLoggedOffset;
        private long lastLoggedAt;

        PillPreDraw(View pill) {
            this.pillRef = new WeakReference<>(pill);
        }

        @Override
        public boolean onPreDraw() {
            View pill = pillRef.get();
            if (pill == null) {
                return true;
            }
            try {
                long now = SystemClock.uptimeMillis();
                pill.getLocationInWindow(location);
                float x = location[0];
                float y = location[1];
                float dt = lastAt == 0 ? 0f : Math.min(0.05f, (now - lastAt) / 1000f);
                if (dt > 0f) {
                    float instantVx = (x - lastX) / dt;
                    velocityX = velocityX * 0.6f + instantVx * 0.4f;
                    float targetX = -velocityX * LAG_S;
                    float maxOffset = MAX_OFFSET_DP * pill.getResources()
                            .getDisplayMetrics().density;
                    targetX = Math.max(-maxOffset, Math.min(maxOffset, targetX));

                    velocityLiquidX += ((targetX - offsetX) * SPRING - velocityLiquidX * DAMPING) * dt;
                    offsetX += velocityLiquidX * dt;
                    offsetX = Math.max(-maxOffset, Math.min(maxOffset, offsetX));
                    offsetY *= Math.max(0f, 1f - dt * 10f);

                    Object slider = XposedHelpers.callMethod(pill, "getSlider");
                    if (slider instanceof View) {
                        View seekbar = (View) slider;
                        float halfWidth = Math.max(1f, seekbar.getWidth() / 2f);
                        float angle = Math.max(-MAX_TILT_DEG, Math.min(MAX_TILT_DEG,
                                (offsetX / halfWidth) * MAX_TILT_DEG * 2f));
                        synchronized (LIQUID) {
                            LIQUID.put(seekbar, new float[]{offsetX, offsetY, angle});
                        }
                        if (Math.abs(offsetX - lastLoggedOffset) > 0.5f) {
                            lastLoggedOffset = offsetX;
                            if (now - lastLoggedAt > DEBUG_INTERVAL_MS) {
                                lastLoggedAt = now;
                                if (DEBUG) {
                                    Log.d(TAG, "offsetX=" + offsetX + " angle=" + angle
                                            + " vx=" + velocityX);
                                }
                            }
                        }
                        if (Math.abs(offsetX) > 0.05f || Math.abs(angle) > 0.05f) {
                            seekbar.invalidate();
                        }
                    }
                }
                lastX = x;
                lastY = y;
                lastAt = now;
            } catch (Throwable t) {
                Log.w(TAG, "pre-draw failed", t);
            }
            return true;
        }
    }

    /**
     * Translates and tilts the active track (fill) with the liquid state,
     * clipped to the pill so it never leaves its capsule.
     */
    private static final class ActiveTrackDrawHook extends XC_MethodHook {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            View self = (View) param.thisObject;
            float[] liquid;
            synchronized (LIQUID) {
                liquid = LIQUID.get(self);
            }
            if (liquid == null || (liquid[0] == 0f && liquid[1] == 0f && liquid[2] == 0f)) {
                return;
            }
            Canvas canvas = (Canvas) param.args[0];
            canvas.save();
            try {
                Rect rect = (Rect) XposedHelpers.callMethod(self, "getBackgroundRect");
                float radius = (Float) XposedHelpers.callMethod(self, "getBackgroundRadius");
                if (rect != null) {
                    Path clip = new Path();
                    clip.addRoundRect(new RectF(rect), radius, radius, Path.Direction.CW);
                    canvas.clipPath(clip);
                    canvas.translate(liquid[0], liquid[1]);
                    canvas.rotate(liquid[2], rect.centerX(), rect.bottom);
                } else {
                    canvas.translate(liquid[0], liquid[1]);
                }
            } catch (Throwable t) {
                Log.w(TAG, "clip failed", t);
            }
        }

        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            View self = (View) param.thisObject;
            float[] liquid;
            synchronized (LIQUID) {
                liquid = LIQUID.get(self);
            }
            if (liquid == null || (liquid[0] == 0f && liquid[1] == 0f && liquid[2] == 0f)) {
                return;
            }
            ((Canvas) param.args[0]).restore();
        }
    }
}
