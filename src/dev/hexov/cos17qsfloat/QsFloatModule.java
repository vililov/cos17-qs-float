package dev.hexov.cos17qsfloat;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Turns the brightness/volume fill columns into liquid: the pill movement
 * feeds a small spring, and the fill surface becomes a travelling wave whose
 * amplitude follows that spring. Only the top edge of the fill is reshaped,
 * the column itself does not slide.
 *
 * <p>No host class is looked up by name through the framework's class loader
 * (on some builds it does not see the app's own classes). Instead the module
 * hooks {@link View#onAttachedToWindow()} from the boot class path, recognises
 * the pill by its class name and takes every other class from the live view
 * instances.</p>
 */
public final class QsFloatModule implements IXposedHookLoadPackage {

    private static final String TAG = "QsFloat";
    private static final String TARGET_PACKAGE = "com.android.systemui";

    private static final String PILL_CLASS =
            "com.oplus.systemui.qs.base.seek.OplusQsBaseToggleSliderLayout";

    /** Liquid lag behind the pill movement, seconds. */
    private static final float LAG_S = 0.012f;
    /** Spring stiffness and damping of the liquid. */
    private static final float SPRING = 140f;
    private static final float DAMPING = 14f;
    /** Maximum liquid displacement in dp (feeds the wave amplitude). */
    private static final float MAX_OFFSET_DP = 10f;
    /** Maximum wave amplitude in dp. */
    private static final float WAVE_MAX_AMP_DP = 5f;
    /** Waves across the pill width (below one full wave on purpose). */
    private static final float WAVE_COUNT = 0.5f;
    /** Wave speed, radians per second. */
    private static final float WAVE_SPEED = 6f;
    /** Redraw threshold for the wave, px. */
    private static final float WAVE_MIN_AMP = 0.3f;
    /** Permanent glow amplitude when the pill is at rest, dp. */
    private static final float IDLE_GLOW_AMP_DP = 1.2f;
    /** Width of the soft edge drawn over the hard cut, dp. */
    private static final float FEATHER_DP = 2.5f;
    /** Distance between wave samples, px. */
    private static final int WAVE_STEP = 1;

    private static final boolean DEBUG = true;
    private static final long DEBUG_INTERVAL_MS = 500L;

    /** Liquid state per seek bar: {offsetX, velocityX}. */
    private static final Map<View, float[]> LIQUID = new WeakHashMap<>();

    /** Pre-draw listeners per pill, so they can be removed on detach. */
    private static final Map<View, ViewTreeObserver.OnPreDrawListener> LISTENERS = new WeakHashMap<>();

    /** Seek bar methods already hooked, as "class#method". */
    private static final Set<String> HOOKED = new HashSet<>();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        try {
            Method attach = View.class.getDeclaredMethod("onAttachedToWindow");
            XposedBridge.hookMethod(attach, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    View self = (View) param.thisObject;
                    if (isPill(self.getClass())) {
                        onPillAttached(self);
                    }
                }
            });
            Method detach = View.class.getDeclaredMethod("onDetachedFromWindow");
            XposedBridge.hookMethod(detach, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    View self = (View) param.thisObject;
                    if (isPill(self.getClass())) {
                        onPillDetached(self);
                    }
                }
            });
            Log.i(TAG, "hooks installed");
        } catch (Throwable t) {
            XposedBridge.log("[QsFloat] hook failed: " + t);
        }
    }

    private static boolean isPill(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (PILL_CLASS.equals(c.getName())) {
                return true;
            }
        }
        return false;
    }

    private static void onPillAttached(View pill) {
        synchronized (LISTENERS) {
            if (LISTENERS.containsKey(pill)) {
                return;
            }
        }
        ViewTreeObserver observer = pill.getViewTreeObserver();
        if (!observer.isAlive()) {
            return;
        }
        ViewTreeObserver.OnPreDrawListener listener = new PillPreDraw(pill);
        observer.addOnPreDrawListener(listener);
        synchronized (LISTENERS) {
            LISTENERS.put(pill, listener);
        }
        try {
            Object slider = XposedHelpers.callMethod(pill, "getSlider");
            if (slider instanceof View) {
                hookSeekBar(slider.getClass());
            }
        } catch (Throwable t) {
            Log.w(TAG, "pill setup failed", t);
        }
    }

    private static void onPillDetached(View pill) {
        ViewTreeObserver.OnPreDrawListener listener;
        synchronized (LISTENERS) {
            listener = LISTENERS.remove(pill);
        }
        if (listener != null && pill.getViewTreeObserver().isAlive()) {
            pill.getViewTreeObserver().removeOnPreDrawListener(listener);
        }
    }

    /** Hooks the fill drawing methods found in the seek bar class hierarchy. */
    private static void hookSeekBar(Class<?> seekBar) {
        for (Class<?> c = seekBar; c != null && c != Object.class; c = c.getSuperclass()) {
            hookDrawMethod(c, "drawActiveMixColorTrack");
            hookDrawMethod(c, "drawActiveTrack");
        }
    }

    private static void hookDrawMethod(Class<?> type, String name) {
        String key = type.getName() + "#" + name;
        synchronized (HOOKED) {
            if (HOOKED.contains(key)) {
                return;
            }
        }
        try {
            Method method = type.getDeclaredMethod(name, Canvas.class);
            XposedBridge.hookMethod(method, new ActiveTrackDrawHook());
            synchronized (HOOKED) {
                HOOKED.add(key);
            }
            Log.d(TAG, "hooked " + key);
        } catch (NoSuchMethodException ignored) {
            // Not this class; the loop will try its parent.
        } catch (Throwable t) {
            Log.w(TAG, "hook " + key + " failed", t);
        }
    }

    /** Simulates the liquid inside one pill and stores the result per seek bar. */
    private static final class PillPreDraw implements ViewTreeObserver.OnPreDrawListener {
        private final WeakReference<View> pillRef;
        private final int[] location = new int[2];
        private float lastX;
        private long lastAt;
        private float velocityX;
        private float offsetX;
        private float liquidVelocityX;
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
                float dt = lastAt == 0 ? 0f : Math.min(0.05f, (now - lastAt) / 1000f);
                if (dt > 0f) {
                    float instantVx = (x - lastX) / dt;
                    velocityX = velocityX * 0.6f + instantVx * 0.4f;
                    float maxOffset = MAX_OFFSET_DP * pill.getResources()
                            .getDisplayMetrics().density;
                    float targetX = -velocityX * LAG_S;
                    targetX = Math.max(-maxOffset, Math.min(maxOffset, targetX));

                    liquidVelocityX += ((targetX - offsetX) * SPRING
                            - liquidVelocityX * DAMPING) * dt;
                    offsetX += liquidVelocityX * dt;
                    offsetX = Math.max(-maxOffset, Math.min(maxOffset, offsetX));

                    Object slider = XposedHelpers.callMethod(pill, "getSlider");
                    if (slider instanceof View) {
                        View seekbar = (View) slider;
                        synchronized (LIQUID) {
                            LIQUID.put(seekbar, new float[]{offsetX, liquidVelocityX});
                        }
                        if (Math.abs(offsetX - lastLoggedOffset) > 0.5f) {
                            lastLoggedOffset = offsetX;
                            if (now - lastLoggedAt > DEBUG_INTERVAL_MS) {
                                lastLoggedAt = now;
                                if (DEBUG) {
                                    Log.d(TAG, "offsetX=" + offsetX + " vx=" + velocityX);
                                }
                            }
                        }
                        if (Math.abs(offsetX) > WAVE_MIN_AMP) {
                            seekbar.invalidate();
                        }
                    }
                }
                lastX = x;
                lastAt = now;
            } catch (Throwable t) {
                Log.w(TAG, "pre-draw failed", t);
            }
            return true;
        }
    }

    /** Surface data kept between the before/after halves of one draw call. */
    private static final class SurfaceState {
        final Path line;
        final Rect background;
        final float radius;
        final float surfaceY;
        final int color;
        final float density;

        SurfaceState(Path line, Rect background, float radius, float surfaceY,
                     int color, float density) {
            this.line = line;
            this.background = background;
            this.radius = radius;
            this.surfaceY = surfaceY;
            this.color = color;
            this.density = density;
        }
    }

    /**
     * Reshapes the top edge of the active track into a travelling wave with a
     * clip to the pill, then feathers the cut edge with a short gradient stroke
     * so the hard clip does not read as a staircase.
     */
    private static final class ActiveTrackDrawHook extends XC_MethodHook {
        private final ThreadLocal<SurfaceState> surface = new ThreadLocal<>();

        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            View self = (View) param.thisObject;
            float[] liquid;
            synchronized (LIQUID) {
                liquid = LIQUID.get(self);
            }
            if (liquid == null) {
                return;
            }
            float density = self.getResources().getDisplayMetrics().density;
            float amplitude = Math.max(IDLE_GLOW_AMP_DP * density,
                    Math.min(WAVE_MAX_AMP_DP * density, Math.abs(liquid[0]) * 0.8f));
            try {
                Rect background = (Rect) XposedHelpers.callMethod(self, "getBackgroundRect");
                float radius = (Float) XposedHelpers.callMethod(self, "getBackgroundRadius");
                Rect progress = (Rect) XposedHelpers.getObjectField(self, "mProgressRect");
                if (background == null || progress == null) {
                    return;
                }
                float phase = (SystemClock.uptimeMillis() / 1000f) * WAVE_SPEED;
                float lambda = Math.max(1f, background.width() / WAVE_COUNT);
                float surfaceY = progress.top;

                Canvas canvas = (Canvas) param.args[0];
                canvas.save();

                Path pillClip = new Path();
                pillClip.addRoundRect(new RectF(background), radius, radius, Path.Direction.CW);
                canvas.clipPath(pillClip);

                Path line = new Path();
                boolean started = false;
                for (int x = background.left; x <= background.right; x += WAVE_STEP) {
                    float y = surfaceY + amplitude
                            * (float) Math.sin(((x - background.left) / lambda)
                            * 2f * Math.PI + phase);
                    if (!started) {
                        line.moveTo(x, y);
                        started = true;
                    } else {
                        line.lineTo(x, y);
                    }
                }
                Path wave = new Path(line);
                wave.lineTo(background.right + 1, background.bottom + radius);
                wave.lineTo(background.left, background.bottom + radius);
                wave.close();
                canvas.clipPath(wave);

                int color = 0xFFFFFFFF;
                try {
                    int progressColor = XposedHelpers.getIntField(self, "mProgressColor");
                    if ((progressColor >>> 24) != 0) {
                        color = progressColor;
                    }
                } catch (Throwable ignored) {
                }
                surface.set(new SurfaceState(line, background, radius, surfaceY,
                        color, density));
            } catch (Throwable t) {
                Log.w(TAG, "wave clip failed", t);
            }
        }

        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            SurfaceState state = surface.get();
            if (state == null) {
                return;
            }
            surface.remove();
            Canvas canvas = (Canvas) param.args[0];
            canvas.restore();

            float feather = FEATHER_DP * state.density;
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(feather * 2f);
            paint.setShader(new android.graphics.LinearGradient(
                    0f, state.surfaceY - feather,
                    0f, state.surfaceY + feather,
                    state.color & 0x00FFFFFF,
                    state.color | 0xFF000000,
                    android.graphics.Shader.TileMode.CLAMP));

            canvas.save();
            Path pillClip = new Path();
            pillClip.addRoundRect(new RectF(state.background), state.radius, state.radius,
                    Path.Direction.CW);
            canvas.clipPath(pillClip);
            canvas.drawPath(state.line, paint);
            canvas.restore();
        }
    }
}
