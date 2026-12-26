// SPDX-License-Identifier: GPL-3.0-or-later
package dev.folddroid.panel;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * The foldable's own hinge, for an iPhone Duo's (Sensor.TYPE_HINGE_ANGLE, Android 11 and later:
 * degrees, 0 shut and 180 flat). SpringBoard plays the Duo's fold transition by the angle
 * (SBFDevicePosePTSettings' defaults): opening begins past 5 degrees and closing below 175,
 * and the picture moves from one panel to the other at 85, the panel it leaves dimming to
 * black on the way. The Android foldable shows one screen at a time and moves to the other at
 * angles of its own (a Xiaomi 18 Fold: the unfolded screen from about 85 degrees opening, the
 * folded one below about 20 closing). So the angle iOS is told is the foldable's, stretched so
 * that iOS reaches its swap where Android moves to the other screen: with the folded screen in
 * use, 0 to 84 up to where Android left it last; with the unfolded one, 86 to 180 from where
 * Android left it last. Each transition then plays on the screen that shows it, and iOS ends
 * it on the panel of the screen in use (PanelLink.hinge). On foldables whose unprivileged
 * TYPE_HINGE_ANGLE only emits quantized steps (0/90/180, e.g. Samsung Galaxy Z Fold 8),
 * half-fold readings are ignored while stationary so SpringBoard never freezes dimmed mid-fold,
 * and a short ease-out animation plays across each actual screen switch.
 */
final class DuoHinge implements SensorEventListener {
    /** SpringBoard's swap (swapDegreesForContinuousLiveStyle), and the angles told either side of it. */
    private static final float SWAP = 85f, OUTER_TO = SWAP - 1, INNER_FROM = SWAP + 1;
    private static final long ANIM_MS = 240L, ANIM_STEP_MS = 16L;

    private final Context context;
    private final SensorManager manager;
    private final Sensor sensor;
    private final Runnable changed;
    private final Handler handler = new Handler(Looper.getMainLooper());
    // On the main thread (the listener's and the activity's).
    private float degrees = -1;  // the sensor's latest since start, whole degrees; -1: none yet
    private boolean listening;
    private boolean continuous;  // true once a non-quantized angle (outside {0, 90, 180}) is seen
    // Where Android last moved to the unfolded screen opening, and to the folded one closing.
    private float opensAt = 85f, closesAt = 20f;
    private int lastScreen = -1;  // the screen last seen in use: 1 the unfolded one, 0 the folded one
    // Smooth switch animation state for quantized (0/90/180-only) sensors.
    private boolean animating;
    private int animScreen = -1;
    private float animFrom, animTo, animAngle;
    private long animStartMs;

    private final Runnable animStep = new Runnable() {
        @Override
        public void run() {
            if (!animating) return;
            float t = (SystemClock.uptimeMillis() - animStartMs) / (float) ANIM_MS;
            if (t >= 1f) {
                animating = false;
                animAngle = animTo;
                changed.run();
                return;
            }
            animAngle = DuoTurns.easeOutAngle(animFrom, animTo, t);
            changed.run();
            handler.postDelayed(this, ANIM_STEP_MS);
        }
    };

    /** Runs `changed` on the main thread as the angle moves. */
    DuoHinge(Context c, Runnable changed) {
        this.context = c;
        this.changed = changed;
        manager = c.getSystemService(SensorManager.class);
        sensor = manager != null && Build.VERSION.SDK_INT >= 30 ? manager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) : null;
    }

    void start() {
        if (sensor == null || listening) return;
        listening = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
    }

    void stop() {
        cancelAnim();
        if (!listening) return;
        manager.unregisterListener(this);
        listening = false;
        // What the hinge did meanwhile is not seen: neither its angle nor a move of the screen.
        degrees = -1;
        lastScreen = -1;
    }

    private void cancelAnim() {
        handler.removeCallbacks(animStep);
        animating = false;
    }

    /**
     * The angle to tell iOS with the inner panel to show (`inner`: the unfolded screen in use)
     * or the outer one. Where Android moves to the other screen, the angle it does so at is kept.
     */
    float told(boolean inner) {
        int screen = DuoDisplay.onUnfoldedScreen(context) ? 1 : 0;
        if (!continuous) {
            if (lastScreen >= 0 && screen != lastScreen) {
                cancelAnim();
                animScreen = screen;
                animFrom = screen == 1 ? INNER_FROM : OUTER_TO;
                animTo = screen == 1 ? 180f : 0f;
                animAngle = animFrom;
                animStartMs = SystemClock.uptimeMillis();
                animating = true;
                handler.postDelayed(animStep, ANIM_STEP_MS);
            }
            lastScreen = screen;
            if (animating && animScreen == screen) return Math.round(animAngle);
            return inner ? 180f : 0f;
        }
        float d = degrees;
        if (d < 0) return inner ? 180f : 0f;
        if (lastScreen >= 0 && screen != lastScreen) {
            if (screen == 1) opensAt = Math.max(10f, Math.min(170f, d));
            else closesAt = Math.max(1f, Math.min(170f, d));
        }
        lastScreen = screen;
        if (inner) {
            if (d <= closesAt) return INNER_FROM;
            return Math.min(180f, Math.round(INNER_FROM + (d - closesAt) * (180f - INNER_FROM) / (180f - closesAt)));
        }
        if (d >= opensAt) return OUTER_TO;
        return Math.round(d * OUTER_TO / opensAt);
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        float d = Math.max(0f, Math.min(180f, Math.round(e.values[0])));
        if (d == degrees) return;
        degrees = d;
        if (!continuous && DuoTurns.isContinuousHingeSample(d)) {
            continuous = true;
            cancelAnim();
        }
        if (continuous) changed.run();
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {}
}
