// SPDX-License-Identifier: GPL-3.0-or-later
package dev.folddroid.panel;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.Shizuku;

/**
 * Streams Samsung foldables' real continuous hinge angle from {@code sensors-hal:I} logcat
 * ({@code folding_angle}, {@code lid_angle_fusion}, and Hall-effect {@code device_mode(0 -> 1)}).
 *
 * <p>Samsung Galaxy Z Fold devices quantize unprivileged {@code Sensor.TYPE_HINGE_ANGLE} to
 * {@code 0/90/180}, while {@code sensors-hal:I} emits real angles (~5-10 deg / ~40 ms) with
 * nanosecond boottime timestamps. When Shizuku, root ({@code su}), or {@code READ_LOGS} is
 * available, this helper streams those events into {@link DuoHinge}; otherwise it stays quiet
 * and {@link DuoHinge} falls back seamlessly to its quantized 120 Hz state machine.
 */
final class SamsungHingeLog {
    private static final String TAG = "iDroid";

    /** Clean up any orphaned sensors-hal logcat (ppid == 1) and exec logcat directly so destroy() kills it. */
    private static final String ORPHAN_CLEAN_AND_EXEC =
            "for p in /proc/[0-9]*; do "
            + "[ -r \"$p/stat\" ] && [ -r \"$p/cmdline\" ] || continue; "
            + "ppid=$(awk '{print $4}' \"$p/stat\" 2>/dev/null); "
            + "[ \"$ppid\" = \"1\" ] || continue; "
            + "tr '\\0' ' ' < \"$p/cmdline\" 2>/dev/null | grep -q 'sensors-hal:I' && kill \"${p#/proc/}\" 2>/dev/null; "
            + "done; exec logcat -v raw -T 1 -s sensors-hal:I";

    // Verified against live Galaxy Z Fold 8 (SM-F971Q, Android 17) sensors-hal:I output:
    //   ]folding_angle ts=123456789000 ns value [ 142/ ...
    //   ]lid_angle_fusion ts=123456789000 ns value [0/ 138/ ...
    //   ]folding_angle device_mode(0 -> 1)
    private static final Pattern FOLDING_ANGLE =
            Pattern.compile("\\]folding_angle ts=(\\d+) ns value \\[\\s*(\\d+)/");
    private static final Pattern LID_ANGLE_FUSION =
            Pattern.compile("\\]lid_angle_fusion ts=(\\d+) ns value \\[\\d+/\\s*(\\d+)/");
    private static final Pattern HINGE_ANGLE =
            Pattern.compile("hinge_angle ts=(\\d+) ns value\\s+\\d+/\\s*(\\d+)/");
    private static final Pattern DEVICE_MODE =
            Pattern.compile("\\]folding_angle device_mode\\(\\d+ -> (\\d+)\\)");

    interface Callback {
        void onAngle(float degrees, long timestampNs);
        void onDeviceMode(int mode);
        void onStreamStopped();
    }

    static final class ParsedLine {
        final int angleDeg;      // 0..180, or -1 if not an angle line
        final long timestampNs;  // boottime ns, or -1
        final int deviceMode;    // 0 (unshut), 1 (shut), or -1
        final boolean primary;   // true for folding_angle/lid_angle_fusion; false for lagged hinge_angle

        ParsedLine(int angleDeg, long timestampNs, int deviceMode, boolean primary) {
            this.angleDeg = angleDeg;
            this.timestampNs = timestampNs;
            this.deviceMode = deviceMode;
            this.primary = primary;
        }
    }

    static boolean isSamsungDevice() {
        return "samsung".equalsIgnoreCase(Build.MANUFACTURER);
    }

    /** Pure parser for unit testing and hot-loop line matching. */
    static ParsedLine parseLine(String line) {
        if (line == null || line.isEmpty()) return null;
        if (line.contains("folding_angle")) {
            Matcher m = FOLDING_ANGLE.matcher(line);
            if (m.find()) {
                try {
                    long ts = Long.parseLong(m.group(1));
                    int deg = Math.max(0, Math.min(180, Integer.parseInt(m.group(2))));
                    return new ParsedLine(deg, ts, -1, true);
                } catch (NumberFormatException ignored) {
                }
            }
            Matcher dm = DEVICE_MODE.matcher(line);
            if (dm.find()) {
                try {
                    int mode = Integer.parseInt(dm.group(1));
                    return new ParsedLine(-1, -1L, mode, true);
                } catch (NumberFormatException ignored) {
                }
            }
            return null;
        }
        if (line.contains("lid_angle_fusion")) {
            Matcher m = LID_ANGLE_FUSION.matcher(line);
            if (m.find()) {
                try {
                    long ts = Long.parseLong(m.group(1));
                    int deg = Math.max(0, Math.min(180, Integer.parseInt(m.group(2))));
                    return new ParsedLine(deg, ts, -1, true);
                } catch (NumberFormatException ignored) {
                }
            }
            return null;
        }
        if (line.contains("hinge_angle")) {
            Matcher m = HINGE_ANGLE.matcher(line);
            if (m.find()) {
                try {
                    long ts = Long.parseLong(m.group(1));
                    int deg = Math.max(0, Math.min(180, Integer.parseInt(m.group(2))));
                    return new ParsedLine(deg, ts, -1, false);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    private final Context context;
    private final Callback callback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static volatile boolean shizukuPrompted;
    private final Object lock = new Object();

    private boolean started;
    private int generation;
    private Thread readerThread;
    private InputStream activeStream;
    private Runnable activeKill;

    private final HostPrivilege.Listener privilegeListener = tier -> {
        synchronized (lock) {
            if (!started || readerThread != null) return;
        }
        mainHandler.post(this::tryLaunchIfNeeded);
    };

    SamsungHingeLog(Context context, Callback callback) {
        this.context = context.getApplicationContext();
        this.callback = callback;
    }

    boolean isStreaming() {
        synchronized (lock) {
            return started && readerThread != null;
        }
    }

    void start() {
        synchronized (lock) {
            if (started) return;
            started = true;
            generation++;
        }
        HostPrivilege.init(context);
        HostPrivilege.addListener(privilegeListener);
        tryLaunchIfNeeded();
    }

    void stop() {
        Runnable kill;
        InputStream in;
        Thread t;
        synchronized (lock) {
            if (!started) return;
            started = false;
            generation++;
            kill = activeKill;
            in = activeStream;
            t = readerThread;
            activeKill = null;
            activeStream = null;
            readerThread = null;
        }
        HostPrivilege.removeListener(privilegeListener);
        if (in != null) {
            try { in.close(); } catch (IOException ignored) { }
        }
        if (kill != null) {
            try { kill.run(); } catch (Throwable ignored) { }
        }
        if (t != null) {
            t.interrupt();
        }
    }

    private void tryLaunchIfNeeded() {
        final int gen;
        synchronized (lock) {
            if (!started || readerThread != null) return;
            gen = generation;
        }

        // Priority: 1. Shizuku (UID 2000 shell)  2. Root (su)  3. Direct READ_LOGS
        String backend = null;
        InputStream stream = null;
        Runnable kill = null;

        if (!HostPrivilege.isShizukuGranted() && HostPrivilege.isShizukuRunning() && !shizukuPrompted) {
            shizukuPrompted = true;
            try {
                Shizuku.requestPermission(HostPrivilege.REQUEST_CODE_SHIZUKU);
            } catch (Throwable ignored) { }
        }

        if (HostPrivilege.isShizukuGranted()) {
            try {
                IShizukuService service = IShizukuService.Stub.asInterface(Shizuku.getBinder());
                if (service != null) {
                    IRemoteProcess p = service.newProcess(
                            new String[] {"sh", "-c", ORPHAN_CLEAN_AND_EXEC}, null, null);
                    stream = new ParcelFileDescriptor.AutoCloseInputStream(p.getInputStream());
                    kill = () -> {
                        try { p.destroy(); } catch (Throwable ignored) { }
                    };
                    backend = "shizuku";
                }
            } catch (Throwable t) {
                Log.w(TAG, "SamsungHingeLog: Shizuku launch failed", t);
            }
        }

        if (stream == null && HostPrivilege.hasRootCapability() && HostPrivilege.hasSuBinary()) {
            try {
                Process p = new ProcessBuilder("su", "-c", ORPHAN_CLEAN_AND_EXEC)
                        .redirectErrorStream(true)
                        .start();
                stream = p.getInputStream();
                kill = () -> {
                    try { p.destroyForcibly(); } catch (Throwable ignored) { }
                };
                backend = "root";
            } catch (Throwable t) {
                Log.w(TAG, "SamsungHingeLog: root launch failed", t);
            }
        }

        // Android 13+ logd shows LogAccessDialogActivity for app-UID READ_LOGS; use Shizuku/root there.
        if (stream == null && Build.VERSION.SDK_INT < 33 && hasReadLogsPermission()) {
            try {
                Process p = new ProcessBuilder("logcat", "-v", "raw", "-T", "1", "-s", "sensors-hal:I")
                        .redirectErrorStream(true)
                        .start();
                stream = p.getInputStream();
                kill = () -> {
                    try { p.destroyForcibly(); } catch (Throwable ignored) { }
                };
                backend = "read_logs";
            } catch (Throwable t) {
                Log.w(TAG, "SamsungHingeLog: direct logcat launch failed", t);
            }
        }

        if (stream == null) {
            return;
        }

        final InputStream finalStream = stream;
        final Runnable finalKill = kill;
        final String finalBackend = backend;

        Thread reader = new Thread(() -> runReader(gen, finalStream, finalKill, finalBackend), "samsung-hinge-log");
        reader.setDaemon(true);
        synchronized (lock) {
            if (!started || generation != gen || readerThread != null) {
                try { finalStream.close(); } catch (IOException ignored) { }
                try { finalKill.run(); } catch (Throwable ignored) { }
                return;
            }
            activeStream = finalStream;
            activeKill = finalKill;
            readerThread = reader;
        }
        Log.i(TAG, "SamsungHingeLog: streaming sensors-hal:I via " + finalBackend);
        reader.start();
    }

    private boolean hasReadLogsPermission() {
        try {
            return context.checkSelfPermission(Manifest.permission.READ_LOGS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void runReader(int gen, InputStream in, Runnable kill, String backend) {
        boolean loggedFirstSample = false;
        long lastPrimaryMs = 0L;
        long lastPrimaryTsNs = -1L;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                synchronized (lock) {
                    if (!started || generation != gen) break;
                }
                ParsedLine parsed = parseLine(line);
                if (parsed == null) continue;
                if (parsed.angleDeg >= 0) {
                    long nowMs = SystemClock.uptimeMillis();
                    if (parsed.primary) {
                        // Drop out-of-order stale timestamps between folding_angle & lid_angle_fusion.
                        if (parsed.timestampNs > 0L && lastPrimaryTsNs > 0L && parsed.timestampNs < lastPrimaryTsNs) {
                            continue;
                        }
                        if (parsed.timestampNs > 0L) lastPrimaryTsNs = parsed.timestampNs;
                        lastPrimaryMs = nowMs;
                    } else if (lastPrimaryMs > 0L && (nowMs - lastPrimaryMs) < 500L) {
                        // Drop lagged hinge_angle while primary folding_angle/lid_angle_fusion is active.
                        continue;
                    }
                    if (!loggedFirstSample) {
                        loggedFirstSample = true;
                        Log.i(TAG, "SamsungHingeLog (" + backend + "): first continuous sample deg=" + parsed.angleDeg);
                    }
                    final float deg = parsed.angleDeg;
                    final long ts = parsed.timestampNs;
                    mainHandler.post(() -> {
                        synchronized (lock) {
                            if (!started || generation != gen) return;
                        }
                        callback.onAngle(deg, ts);
                    });
                } else if (parsed.deviceMode >= 0) {
                    final int mode = parsed.deviceMode;
                    mainHandler.post(() -> {
                        synchronized (lock) {
                            if (!started || generation != gen) return;
                        }
                        callback.onDeviceMode(mode);
                    });
                }
            }
        } catch (IOException e) {
            boolean active;
            synchronized (lock) {
                active = started && generation == gen;
            }
            if (active) {
                Log.w(TAG, "SamsungHingeLog (" + backend + ") stream ended: " + e.getMessage());
            }
        } finally {
            try { kill.run(); } catch (Throwable ignored) { }
            boolean notifyStopped = false;
            synchronized (lock) {
                if (readerThread == Thread.currentThread()) {
                    readerThread = null;
                    activeStream = null;
                    activeKill = null;
                    notifyStopped = started && generation == gen;
                }
            }
            if (notifyStopped) {
                mainHandler.post(() -> {
                    synchronized (lock) {
                        if (!started || generation != gen) return;
                    }
                    callback.onStreamStopped();
                });
            }
        }
    }
}
