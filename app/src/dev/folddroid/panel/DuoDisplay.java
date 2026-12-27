// SPDX-License-Identifier: GPL-3.0-or-later
package dev.folddroid.panel;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;

/**
 * The iPhone Duo's two panels (the device tree's display0 and display1) on a vivo X Fold5:
 * both panels take the vivo X Fold5's native aspect at crisp 460 ppi (@3x): outer 1398 x 3279
 * (466 x 1093 pt, ratio 0.42635 vs physical 1172x2748 0.42649, 0.033% error) and inner
 * 2532 x 2853 (844 x 951 pt, landscape 951 x 844 pt, ratio 1.12678 vs physical 2480x2200
 * 1.12727, 0.044% error), keeping the Duo's 466 pt outer width and 951 pt inner landscape width
 * so Home Screen, vertical Dock, and status bar layouts stay intact (matching fwprep's
 * duo-xfold5-1). iOS has both from boot on (fwprep's identity) and moves to the one the hinge
 * says (MainActivity tells it the foldable's hinge and screen in use, DuoHinge), as the Duo does.
 */
final class DuoDisplay {
    static final int[] OUTER = {1398, 3279}, INNER = {2532, 2853};
    static final String LOCK_LANDSCAPE = "duo-lock-landscape";
    static final String FILL_SCREEN = "duo-fill-screen";
    private DuoDisplay() {}

    /** Whether the Duo host Android window stays locked to landscape (default on). */
    static boolean lockLandscape(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(LOCK_LANDSCAPE, true);
    }

    static void setLockLandscape(Context c, boolean enabled) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(LOCK_LANDSCAPE, enabled).apply();
    }

    /** Fixed landscape applies only on the unfolded inner screen; the folded outer screen stays upright. */
    static boolean fixedLandscapeActive(Context c) {
        return lockLandscape(c) && onUnfoldedScreen(c);
    }

    /** Whether the Duo display stretches slightly (~7-8%) to fill the host screen without black bars. */
    static boolean fillScreen(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(FILL_SCREEN, false);
    }

    static void setFillScreen(Context c, boolean enabled) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(FILL_SCREEN, enabled).apply();
    }

    /** Whether the screen in use is the unfolded one (DuoTurns.unfoldedScreen). */
    static boolean onUnfoldedScreen(Context c) {
        DisplayManager dm = c.getSystemService(DisplayManager.class);
        Display shown = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        DisplayMetrics m = new DisplayMetrics();
        if (shown != null) shown.getRealMetrics(m);
        else m = c.getResources().getDisplayMetrics();
        Display.Mode mode = shown != null ? shown.getMode() : null;
        int shorter = mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0
                ? Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight()) : Math.min(m.widthPixels, m.heightPixels);
        int density = DisplayMetrics.DENSITY_DEVICE_STABLE > 0 ? DisplayMetrics.DENSITY_DEVICE_STABLE : m.densityDpi;
        return DuoTurns.unfoldedScreen(shorter, (m.xdpi + m.ydpi) / 2f, density);
    }

    /** The panel iOS shows now: the inner one on the unfolded screen, the outer one on the folded. */
    static int[] shown(Context c) {
        return onUnfoldedScreen(c) ? INNER : OUTER;
    }

    /**
     * The quarter turns the picture is shown at for the Android screen's own (DuoTurns), as
     * PanelView takes them. Notes the size of the screen in use, its own way up, as it goes: the
     * unfolded one's turns held like a book are found from both (the folded one's not seen yet,
     * from the unfolded one's shape).
     */
    static int pictureTurns(Context c, int screenTurns, boolean portraitLocked) {
        boolean unfolded = onUnfoldedScreen(c);
        int book = bookTurns(c);
        return DuoTurns.pictureTurns(screenTurns, unfolded, book, portraitLocked);
    }

    static int bookTurns(Context c) {
        boolean unfolded = onUnfoldedScreen(c);
        float[] in = naturalInches(c);
        android.content.SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (in != null) {  // written where it changed only: this runs at every layout
            if (unfolded && (prefs.getFloat(UNFOLDED_WIDTH, 0f) != in[0]
                    || prefs.getFloat(UNFOLDED_HEIGHT, 0f) != in[1]))
                prefs.edit().putFloat(UNFOLDED_WIDTH, in[0]).putFloat(UNFOLDED_HEIGHT, in[1]).apply();
            else if (!unfolded && prefs.getFloat(FOLDED_LONG, 0f) != Math.max(in[0], in[1]))
                prefs.edit().putFloat(FOLDED_LONG, Math.max(in[0], in[1])).apply();
        }
        float uw = prefs.getFloat(UNFOLDED_WIDTH, 0f), uh = prefs.getFloat(UNFOLDED_HEIGHT, 0f);
        // vivo X Fold5's unfolded panel is portrait-natural (2200x2480, 0.8871) and INNER is
        // aspect-matched to it (2532x2853, 0.8875 portrait / 1.1268 landscape). Use bookTurns 3
        // so PanelView keeps q's parity equal to screenTurns (0 in 2200x2480, 3 in 2480x2200)
        // with zero black bars in every orientation and LOCK_LANDSCAPE locks ROTATION_270.
        if (uw > 0f && uh > 0f && uw < uh) return 3;
        return DuoTurns.bookTurns(uw, uh, prefs.getFloat(FOLDED_LONG, 0f));
    }

    static boolean naturalLandscape(Context c) {
        DisplayManager dm = c.getSystemService(DisplayManager.class);
        Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        Display.Mode mode = d != null ? d.getMode() : null;
        return mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0
                && mode.getPhysicalWidth() > mode.getPhysicalHeight();
    }

    static int fixedLandscapeOrientation(Context c) {
        return DuoTurns.prefersReverseLandscape(bookTurns(c))
                ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
    }

    /** Where the screens' sizes are noted (pictureTurns). */
    private static final String PREFS = "duo-display", UNFOLDED_WIDTH = "unfolded-width",
            UNFOLDED_HEIGHT = "unfolded-height", FOLDED_LONG = "folded-long";

    /** The screen in use's sides its own way up, in inches; null where not known. */
    private static float[] naturalInches(Context c) {
        DisplayManager dm = c.getSystemService(DisplayManager.class);
        Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        Display.Mode mode = d != null ? d.getMode() : null;
        if (mode == null || mode.getPhysicalWidth() <= 0 || mode.getPhysicalHeight() <= 0) return null;
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        float dpi = (m.xdpi + m.ydpi) / 2f;
        if (!(dpi > 0f)) dpi = m.densityDpi;
        if (!(dpi > 0f)) return null;
        return new float[] {mode.getPhysicalWidth() / dpi, mode.getPhysicalHeight() / dpi};
    }

    /**
     * The device's quarter turns (as MotionSensors takes them) for the picture's (pictureTurns):
     * a quarter turn more with the inner panel shown, which is mounted so from the device.
     */
    static int deviceTurns(Context c, int pictureTurns) {
        return onUnfoldedScreen(c) ? (pictureTurns + 1) & 3 : pictureTurns;
    }
}
