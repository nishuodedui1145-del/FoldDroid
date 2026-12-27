// SPDX-License-Identifier: GPL-3.0-or-later
package dev.folddroid.panel;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;

/**
 * The foldable's own hinge, for an iPhone Duo's (Sensor.TYPE_HINGE_ANGLE, Android 11 and later:
 * degrees, 0 shut and 180 flat). SpringBoard plays the Duo's fold transition by the angle
 * (SBFDevicePosePTSettings' defaults): opening begins past 5 degrees and closing below 175,
 * and the picture moves from one panel to the other at 85, the panel it leaves dimming to
 * black on the way.
 *
 * On foldables with a real continuous TYPE_HINGE_ANGLE sensor (3 consecutive non-quantized
 * samples), the angle iOS is told is the foldable's, stretched so that iOS reaches its swap
 * where Android moves to the other screen (0..84 on the outer screen, 86..180 on the inner).
 *
 * On foldables whose unprivileged TYPE_HINGE_ANGLE only emits quantized steps (e.g. Samsung
 * Galaxy Z Fold 0/90/180), or devices without a hinge sensor, iOS is told the screen in use
 * directly: 180 (flat) for the unfolded inner screen and 0 (shut) for the folded outer screen,
 * avoiding quantized hover rebounds, stale angle latches, and screen/hinge desync.
 */
final class DuoHinge implements SensorEventListener {
    /** SpringBoard's swap (swapDegreesForContinuousLiveStyle), and the angles told either side of it. */
    private static final float SWAP = 85f, OUTER_TO = SWAP - 1, INNER_FROM = SWAP + 1;

    private final Context context;
    private final SensorManager manager;
    private final Sensor sensor;
    private final Runnable changed;
    // On the main thread (the listener's and the activity's).
    private float degrees = -1;  // the sensor's latest since start, whole degrees; -1: none yet
    private boolean listening;
    private boolean continuous;  // true only after 3 consecutive non-quantized hardware samples
    private int continuousCount;
    // Where Android last moved to the unfolded screen opening, and to the folded one closing.
    private float opensAt = 85f, closesAt = 20f;
    private int lastScreen = -1;  // the screen last seen in use: 1 the unfolded one, 0 the folded one

    /** Runs `changed` on the main thread as the continuous angle moves. */
    DuoHinge(Context c, Runnable changed) {
        this.context = c;
        this.changed = changed;
        manager = c.getSystemService(SensorManager.class);
        sensor = manager != null && Build.VERSION.SDK_INT >= 30 ? manager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) : null;
    }

    void start() {
        if (sensor == null || listening) return;
        listening = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI);
    }

    void stop() {
        if (!listening) return;
        manager.unregisterListener(this);
        listening = false;
        // What the hinge did meanwhile is not seen: neither its angle nor a move of the screen.
        degrees = -1;
        lastScreen = -1;
        continuous = false;
        continuousCount = 0;
    }

    /**
     * The angle to tell iOS with the inner panel to show (`inner`: the unfolded screen in use)
     * or the outer one. For quantized or absent sensors, returns 180 (inner) or 0 (outer).
     */
    float told(boolean inner) {
        if (!continuous) return inner ? 180f : 0f;
        float d = degrees;
        if (d < 0) return inner ? 180f : 0f;
        int screen = inner ? 1 : 0;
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
        if (!continuous) {
            if (DuoTurns.isContinuousHingeSample(d)) {
                if (++continuousCount >= 3) {
                    continuous = true;
                    changed.run();
                }
            } else {
                continuousCount = 0;
            }
            return;
        }
        changed.run();
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {}
}
