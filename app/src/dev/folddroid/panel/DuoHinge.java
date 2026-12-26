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
import android.view.Choreographer;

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
 * it on the panel of the screen in use (PanelLink.hinge).
 *
 * On Samsung Galaxy Z Fold devices whose unprivileged TYPE_HINGE_ANGLE only emits quantized
 * steps (0/90/180), {@link SamsungHingeLog} streams real continuous angles (~5-10 deg / 40 ms)
 * and Hall-effect {@code device_mode(0 -> 1)} shut events from {@code sensors-hal:I} whenever
 * Shizuku, root, or {@code READ_LOGS} is available, smoothed at 120 Hz via velocity-extrapolated
 * exponential low-pass filtering on {@link Choreographer}. When no privileged log stream is
 * active, the quantized 120 Hz phased state machine runs seamlessly as fallback.
 */
final class DuoHinge implements SensorEventListener {
    /** SpringBoard's swap (swapDegreesForContinuousLiveStyle), and the angles told either side of it. */
    private static final float SWAP = 85f, OUTER_TO = SWAP - 1, INNER_FROM = SWAP + 1;
    /** Quantized (0/90/180-only) sensors: the closing start, flex rebound and after-switch settles. */
    private static final long CLOSE_START_MS = 180L, CLOSE_FINISH_MS = 90L, REBOUND_MS = 200L;
    private static final long OPEN_START_MS = 140L, SHUT_RECOVER_MS = 700L;
    private static final long SETTLE_CLOSE_MS = 260L, SETTLE_OPEN_MS = 280L;
    private static final long FLEX_RECOVER_MS = 1800L, SETTLE_FALLBACK_MS = 240L;
    private static final float CLOSE_START_TO = 110f, OPEN_START_TO = 56f;
    /** Continuous logcat smoother: 120 Hz velocity-extrapolated low-pass filter constants. */
    private static final float SMOOTH_TAU_SEC = 0.022f;
    private static final float SMOOTH_MAX_LEAD_SEC = 0.045f;
    private static final float SMOOTH_MAX_VEL_DPS = 360f;
    private static final float SMOOTH_EPS_DEG = 0.25f;
    private static final long SMOOTH_IDLE_SETTLE_MS = 80L;

    private final Context context;
    private final SensorManager manager;
    private final Sensor sensor;
    private final Runnable changed;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SamsungHingeLog samsungLog;
    // On the main thread (the listener's and the activity's).
    private float degrees = -1;  // the sensor's latest since start, degrees; -1: none yet
    private boolean listening;
    private boolean continuous;     // true for continuous hardware sensor or active SamsungHingeLog
    private boolean hwContinuous;   // true after 3 consecutive non-quantized hardware TYPE_HINGE_ANGLE samples
    private boolean logContinuous;  // true while SamsungHingeLog is feeding continuous samples
    private int continuousCount;
    // Where Android last moved to the unfolded screen opening, and to the folded one closing.
    private float opensAt = 85f, closesAt = 20f;
    private float activeInnerAnchor = 20f, activeOuterAnchor = 85f;
    private int lastScreen = -1;  // the screen last seen in use: 1 the unfolded one, 0 the folded one
    // Smooth switch animation state for quantized (0/90/180-only) sensors.
    private boolean animating;
    private int animScreen = -1;
    private float animFrom, animTo, animAngle;
    private long animStartMs, animMs = CLOSE_START_MS;
    private boolean pendingSettle;  // the host moved screens: hold the swap angle for its first frame
    private boolean halfOpen;       // closing began on the inner screen and it is still there
    private boolean flexPending;    // flexRecover is waiting for the half-open pause
    // 120 Hz velocity-extrapolated low-pass smoother for Samsung sensors-hal:I continuous samples.
    private boolean smoothing;
    private float smoothAngle = -1f;
    private float targetAngle = -1f;
    private float velDegPerSec = 0f;
    private long lastSampleTsNs = -1L;
    private long lastSampleUptimeMs = 0L;
    private long lastSmoothFrameNs = 0L;
    private int lastEmittedDeg = -1;

    private final Choreographer.FrameCallback animStep = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!animating) return;
            float t = (SystemClock.uptimeMillis() - animStartMs) / (float) animMs;
            if (t >= 1f) {
                animating = false;
                animAngle = animTo;
                changed.run();
                return;
            }
            animAngle = DuoTurns.easeOutAngle(animFrom, animTo, t);
            changed.run();
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    private final Choreographer.FrameCallback smoothStep = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!smoothing || !logContinuous) return;
            float dtSec = lastSmoothFrameNs > 0L
                    ? (frameTimeNanos - lastSmoothFrameNs) * 1e-9f
                    : (1f / 120f);
            dtSec = Math.max(0.002f, Math.min(0.050f, dtSec));
            lastSmoothFrameNs = frameTimeNanos;

            long nowMs = SystemClock.uptimeMillis();
            long elapsedMs = Math.max(0L, nowMs - lastSampleUptimeMs);
            float leadSec = Math.min(elapsedMs * 0.001f, SMOOTH_MAX_LEAD_SEC);
            float predicted = clampAngle(targetAngle + velDegPerSec * leadSec);

            float alpha = 1f - (float) Math.exp(-dtSec / SMOOTH_TAU_SEC);
            smoothAngle = clampAngle(smoothAngle + (predicted - smoothAngle) * alpha);

            boolean settled = Math.abs(smoothAngle - targetAngle) < SMOOTH_EPS_DEG
                    && elapsedMs >= SMOOTH_IDLE_SETTLE_MS;
            if (settled) {
                smoothAngle = targetAngle;
                velDegPerSec = 0f;
                smoothing = false;
                lastSmoothFrameNs = 0L;
            }

            degrees = smoothAngle;
            int rounded = Math.round(smoothAngle);
            if (rounded != lastEmittedDeg || settled) {
                lastEmittedDeg = rounded;
                changed.run();
            }
            if (smoothing) {
                Choreographer.getInstance().postFrameCallback(this);
            }
        }
    };

    /** Flex Mode: the half-open pause did not turn into a screen switch: rebound to flat. */
    private final Runnable flexRecover = new Runnable() {
        @Override
        public void run() {
            flexPending = false;
            if (continuous || pendingSettle || !halfOpen) return;
            if (!DuoDisplay.onUnfoldedScreen(context) || degrees != 90f) return;
            halfOpen = false;
            startAnim(1, animAngle, 180f, REBOUND_MS);
            changed.run();
        }
    };

    /** Defensive: if sensor reported 0 deg on inner screen but Android never switched screens. */
    private final Runnable shutRecover = new Runnable() {
        @Override
        public void run() {
            if (continuous || pendingSettle || !halfOpen) return;
            if (DuoDisplay.onUnfoldedScreen(context) && degrees <= 15f) {
                halfOpen = false;
                startAnim(1, animAngle, 180f, REBOUND_MS);
                changed.run();
            }
        }
    };

    /** The new screen's surface did not report its first frame in time: settle anyway. */
    private final Runnable settleFallback = new Runnable() {
        @Override
        public void run() {
            if (pendingSettle) settle();
        }
    };

    private final SamsungHingeLog.Callback samsungCallback = new SamsungHingeLog.Callback() {
        @Override
        public void onAngle(float deg, long timestampNs) {
            onSamsungAngle(deg, timestampNs);
        }

        @Override
        public void onDeviceMode(int mode) {
            onSamsungDeviceMode(mode);
        }

        @Override
        public void onStreamStopped() {
            onSamsungStreamStopped();
        }
    };

    /** Runs `changed` on the main thread as the angle moves. */
    DuoHinge(Context c, Runnable changed) {
        this.context = c;
        this.changed = changed;
        manager = c.getSystemService(SensorManager.class);
        sensor = manager != null && Build.VERSION.SDK_INT >= 30 ? manager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) : null;
        samsungLog = SamsungHingeLog.isSamsungDevice() ? new SamsungHingeLog(c, samsungCallback) : null;
    }

    private static float clampAngle(float d) {
        return Math.max(0f, Math.min(180f, d));
    }

    void start() {
        if (sensor != null && !listening) {
            listening = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
        }
        if (samsungLog != null) {
            samsungLog.start();
        }
    }

    void stop() {
        cancelQuantized();
        cancelSmooth();
        if (samsungLog != null) {
            samsungLog.stop();
        }
        if (listening) {
            manager.unregisterListener(this);
            listening = false;
        }
        // What the hinge did meanwhile is not seen: neither its angle nor a move of the screen.
        degrees = -1;
        lastScreen = -1;
        continuous = false;
        hwContinuous = false;
        logContinuous = false;
        continuousCount = 0;
        smoothAngle = -1f;
        targetAngle = -1f;
        velDegPerSec = 0f;
        lastSampleTsNs = -1L;
        lastSampleUptimeMs = 0L;
        lastEmittedDeg = -1;
    }

    /** Cancels the quantized path's animations and pending timers. */
    private void cancelQuantized() {
        Choreographer.getInstance().removeFrameCallback(animStep);
        handler.removeCallbacks(flexRecover);
        handler.removeCallbacks(shutRecover);
        handler.removeCallbacks(settleFallback);
        animating = false;
        pendingSettle = false;
        halfOpen = false;
        flexPending = false;
    }

    private void cancelSmooth() {
        Choreographer.getInstance().removeFrameCallback(smoothStep);
        smoothing = false;
        lastSmoothFrameNs = 0L;
    }

    private void startSmooth() {
        if (smoothing) return;
        smoothing = true;
        lastSmoothFrameNs = 0L;
        Choreographer.getInstance().postFrameCallback(smoothStep);
    }

    private void cancelFlex() {
        handler.removeCallbacks(flexRecover);
        flexPending = false;
    }

    private void startAnim(int screen, float from, float to, long ms) {
        Choreographer.getInstance().removeFrameCallback(animStep);
        animScreen = screen;
        animFrom = from;
        animTo = to;
        animAngle = from;
        animMs = ms;
        animStartMs = SystemClock.uptimeMillis();
        animating = true;
        Choreographer.getInstance().postFrameCallback(animStep);
    }

    private void onSamsungAngle(float deg, long tsNs) {
        deg = clampAngle(deg);
        if (!logContinuous) {
            logContinuous = true;
            continuous = true;
            cancelQuantized();
        }
        long nowMs = SystemClock.uptimeMillis();
        if (targetAngle >= 0f && lastSampleTsNs > 0L && tsNs > lastSampleTsNs) {
            long dtNs = tsNs - lastSampleTsNs;
            if (dtNs >= 5_000_000L && dtNs <= 250_000_000L) {
                float dtSec = dtNs * 1e-9f;
                float rawVel = (deg - targetAngle) / dtSec;
                velDegPerSec = Math.max(-SMOOTH_MAX_VEL_DPS, Math.min(SMOOTH_MAX_VEL_DPS, rawVel));
            } else if (dtNs > 250_000_000L) {
                velDegPerSec = 0f;
            }
        }
        targetAngle = deg;
        lastSampleTsNs = tsNs;
        lastSampleUptimeMs = nowMs;

        if (smoothAngle < 0f) {
            smoothAngle = deg;
            degrees = deg;
            lastEmittedDeg = Math.round(deg);
            changed.run();
            return;
        }
        startSmooth();
    }

    private void onSamsungDeviceMode(int mode) {
        if (mode == 1) {
            // Hall-effect shut: drive a crisp fast close to 0 deg immediately.
            if (logContinuous) {
                targetAngle = 0f;
                velDegPerSec = -240f;
                lastSampleUptimeMs = SystemClock.uptimeMillis();
                if (smoothAngle < 0f) smoothAngle = degrees >= 0f ? degrees : 0f;
                startSmooth();
            } else if (!continuous) {
                int screen = DuoDisplay.onUnfoldedScreen(context) ? 1 : 0;
                if (screen == 1 && !pendingSettle && !animating) {
                    halfOpen = true;
                    startAnim(1, 180f, CLOSE_START_TO, CLOSE_START_MS);
                    changed.run();
                }
            }
        }
    }

    private void onSamsungStreamStopped() {
        cancelSmooth();
        logContinuous = false;
        continuous = hwContinuous;
        velDegPerSec = 0f;
        lastSampleTsNs = -1L;
    }

    /**
     * The new screen's surface has its first settled frame (MainActivity.duoSurfaceSettled):
     * play the ease-out settle from the swap angle to the screen's end (84 -> 0 closing,
     * 86 -> 180 opening) so the whole transition is visible on the screen that now shows it.
     */
    void onSurfaceSettled() {
        if (continuous) return;
        int screen = DuoDisplay.onUnfoldedScreen(context) ? 1 : 0;
        if (screen != lastScreen) told(screen == 1);  // arm pendingSettle if not seen yet
        if (pendingSettle && animScreen == screen) settle();
    }

    private void settle() {
        pendingSettle = false;
        handler.removeCallbacks(settleFallback);
        boolean open = animScreen == 1;
        startAnim(animScreen, open ? INNER_FROM : OUTER_TO, open ? 180f : 0f,
                open ? SETTLE_OPEN_MS : SETTLE_CLOSE_MS);
        changed.run();
    }

    /**
     * The angle to tell iOS with the inner panel to show (`inner`: the unfolded screen in use)
     * or the outer one. Where Android moves to the other screen, the angle it does so at is kept.
     */
    float told(boolean inner) {
        int screen = inner ? 1 : 0;
        if (!continuous) {
            if (lastScreen < 0) {
                lastScreen = screen;
                return inner ? 180f : 0f;
            }
            if (screen != lastScreen) {
                // The host moved to the other screen: hold the swap angle until that screen's
                // surface has its first settled frame (onSurfaceSettled), then settle.
                cancelQuantized();
                lastScreen = screen;
                animScreen = screen;
                animFrom = screen == 1 ? INNER_FROM : OUTER_TO;
                animTo = screen == 1 ? 180f : 0f;
                animAngle = animFrom;
                pendingSettle = true;
                handler.postDelayed(settleFallback, SETTLE_FALLBACK_MS);
                return Math.round(animAngle);
            }
            if (pendingSettle) return Math.round(animAngle);
            if (animating && animScreen == screen) return Math.round(animAngle);
            if (halfOpen && animScreen == screen) return Math.round(animAngle);
            return inner ? 180f : 0f;
        }
        float d = degrees;
        if (d < 0) return inner ? 180f : 0f;
        if (lastScreen >= 0 && screen != lastScreen) {
            if (screen == 1) {
                opensAt = Math.max(10f, Math.min(170f, d));
                activeInnerAnchor = opensAt;
            } else {
                closesAt = Math.max(1f, Math.min(170f, d));
                activeOuterAnchor = closesAt;
            }
        }
        lastScreen = screen;
        if (inner) {
            if (d >= 175f) activeInnerAnchor = closesAt;
            float anchor = Math.max(1f, Math.min(170f, activeInnerAnchor));
            if (d <= anchor) return INNER_FROM;
            return Math.min(180f, Math.round(INNER_FROM + (d - anchor) * (180f - INNER_FROM) / (180f - anchor)));
        }
        if (d <= 5f) activeOuterAnchor = opensAt;
        float anchor = Math.max(1f, Math.min(170f, activeOuterAnchor));
        if (d >= anchor) return OUTER_TO;
        return Math.round(d * OUTER_TO / anchor);
    }

    /** Quantized sensor angles drive the phases (a continuous sensor keeps its own path above). */
    private void quantizedAngleChanged() {
        if (continuous) return;
        int screen = DuoDisplay.onUnfoldedScreen(context) ? 1 : 0;
        if (screen != lastScreen || pendingSettle) return;
        if (screen == 0) {
            // Outer screen: when unfolding begins (sensor jumps 0 -> 90 before screen switch),
            // start Duo's live open-dim preview immediately instead of staying frozen at 0 deg.
            if (degrees >= 80f) {
                if (!animating && !halfOpen) {
                    halfOpen = true;
                    startAnim(0, 0f, OPEN_START_TO, OPEN_START_MS);
                }
            } else if (degrees <= 15f && halfOpen) {
                halfOpen = false;
                startAnim(0, animAngle, 0f, REBOUND_MS);
            }
            return;
        }
        // Inner screen (screen == 1)
        if (Math.abs(degrees - 90f) <= 2f) {
            handler.removeCallbacks(shutRecover);
            if (!animating && !halfOpen && !flexPending) {
                // Closing began on the inner screen: start Duo's live fold-closing shrink now.
                halfOpen = true;
                startAnim(1, 180f, CLOSE_START_TO, CLOSE_START_MS);
                flexPending = true;
                handler.postDelayed(flexRecover, FLEX_RECOVER_MS);
            }
        } else if (degrees <= 15f) {
            // Sensor reported shut just before Android switches to the outer screen: drive the
            // inner close animation smoothly down to INNER_FROM (86 deg) instead of snapping back
            // to 180 deg! Arm a safety recovery only if Android never switches screens.
            cancelFlex();
            float from = (halfOpen || animating) ? animAngle : 180f;
            halfOpen = true;
            startAnim(1, from, INNER_FROM, CLOSE_FINISH_MS);
            handler.removeCallbacks(shutRecover);
            handler.postDelayed(shutRecover, SHUT_RECOVER_MS);
        } else if (degrees >= 180f) {
            // Reopened before the screen switch: rebound to flat instead of staying dimmed.
            // While the after-switch settle is playing (halfOpen false) it is left to finish.
            cancelFlex();
            handler.removeCallbacks(shutRecover);
            if (halfOpen) {
                halfOpen = false;
                startAnim(1, animAngle, 180f, REBOUND_MS);
            }
        }
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (logContinuous) return;
        float d = Math.max(0f, Math.min(180f, Math.round(e.values[0])));
        if (d == degrees) return;
        degrees = d;
        if (!hwContinuous) {
            if (DuoTurns.isContinuousHingeSample(d)) {
                if (++continuousCount >= 3) {
                    hwContinuous = true;
                    continuous = true;
                    cancelQuantized();
                }
            } else {
                continuousCount = 0;
            }
        }
        if (!continuous) quantizedAngleChanged();
        changed.run();
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {}
}
