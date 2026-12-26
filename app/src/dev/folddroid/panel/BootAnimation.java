// SPDX-License-Identifier: GPL-3.0-or-later

package dev.folddroid.panel;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

/**
 * FoldDroid boot emblem animation: two minimal panels unfolding along a central hinge.
 * Original vector drawing for the FoldDroid fork.
 */
final class BootAnimation {
    /** Seconds after which the unfold animation finishes and idles. */
    static final float INTRO = 2.4f;
    /** Drawing units matching PanelView's centering calculations. */
    static final float WIDTH = 220, TOP = -100, BOTTOM = 100;

    private static final int LEFT_COLOR = 0xFF0A84FF;
    private static final int RIGHT_COLOR = 0xFF30D158;
    private static final int HINGE_COLOR = 0xFFF5F5F7;
    private static final int BAR_COLOR = 0xCCFFFFFF;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF panel = new RectF();

    BootAnimation() {
        fill.setStyle(Paint.Style.FILL);
    }

    /** Draws the unfolding dual-panel emblem at `t` seconds, centered at (cx, cy). */
    void draw(Canvas c, float cx, float cy, float unit, float t) {
        c.save();
        c.translate(cx, cy);
        c.scale(unit, unit);

        float open = clamp01(t / 1.1f);
        float ease = 1f - (1f - open) * (1f - open) * (1f - open);
        float fade = clamp01(t / 0.35f);
        float pulse = t > INTRO - 0.2f ? 0.90f + 0.10f * (float) Math.sin((t - INTRO) * 2.2f) : 1f;
        int alpha = Math.round(255f * fade * pulse);

        float panelW = 12f + 68f * ease;
        float gap = 5f * ease;
        float halfH = 74f;
        float radius = 16f;

        // Left panel
        fill.setColor(LEFT_COLOR);
        fill.setAlpha(alpha);
        panel.set(-gap - panelW, -halfH, -gap, halfH);
        c.drawRoundRect(panel, radius, radius, fill);

        // Right panel
        fill.setColor(RIGHT_COLOR);
        fill.setAlpha(alpha);
        panel.set(gap, -halfH, gap + panelW, halfH);
        c.drawRoundRect(panel, radius, radius, fill);

        // Center hinge
        fill.setColor(HINGE_COLOR);
        fill.setAlpha(alpha);
        panel.set(-2.5f, -halfH + 4f, 2.5f, halfH - 4f);
        c.drawRoundRect(panel, 2.5f, 2.5f, fill);

        // Subtle UI hint bars once mostly open
        if (ease > 0.55f) {
            int barAlpha = Math.round(alpha * clamp01((ease - 0.55f) / 0.45f));
            fill.setColor(BAR_COLOR);
            fill.setAlpha(barAlpha);
            panel.set(-gap - panelW + 14f, -halfH + 22f, -gap - 14f, -halfH + 30f);
            c.drawRoundRect(panel, 4f, 4f, fill);
            panel.set(-gap - panelW + 14f, -halfH + 40f, -gap - 24f, -halfH + 48f);
            c.drawRoundRect(panel, 4f, 4f, fill);
            panel.set(gap + 14f, halfH - 48f, gap + panelW - 14f, halfH - 40f);
            c.drawRoundRect(panel, 4f, 4f, fill);
            panel.set(gap + 24f, halfH - 30f, gap + panelW - 14f, halfH - 22f);
            c.drawRoundRect(panel, 4f, 4f, fill);
        }

        c.restore();
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }
}
