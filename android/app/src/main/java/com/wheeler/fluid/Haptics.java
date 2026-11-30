package com.wheeler.fluid;

import android.content.Context;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.webkit.JavascriptInterface;

/**
 * Bridge from the web page to Android's haptics.
 * Best path: Android 16 envelope effects (smooth swells with intensity + sharpness).
 * Next: composition primitives (click, tick, low tick, thud, rise, fall, spin).
 * Fallback: amplitude waveforms, then plain on/off.
 */
public class Haptics {
    private final Vibrator vib;
    private final boolean hasAmp;
    private final boolean hasPrims;
    private final boolean hasEnvelope;
    private volatile String usage = "media";

    Haptics(Context ctx) {
        Vibrator v;
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager m = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            v = m != null ? m.getDefaultVibrator() : null;
        } else {
            v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        }
        vib = (v != null && v.hasVibrator()) ? v : null;
        hasAmp = vib != null && vib.hasAmplitudeControl();
        boolean p = false;
        if (vib != null && Build.VERSION.SDK_INT >= 31) {
            p = vib.areAllPrimitivesSupported(
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                    VibrationEffect.Composition.PRIMITIVE_TICK,
                    VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    VibrationEffect.Composition.PRIMITIVE_THUD,
                    VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                    VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                    VibrationEffect.Composition.PRIMITIVE_SLOW_RISE,
                    VibrationEffect.Composition.PRIMITIVE_SPIN);
        }
        hasPrims = p;
        boolean e = false;
        if (vib != null && Build.VERSION.SDK_INT >= 36) {
            try { e = vib.areEnvelopeEffectsSupported(); } catch (Throwable t) { e = false; }
        }
        hasEnvelope = e;
    }

    private static float clamp(float x) { return Math.max(0f, Math.min(1f, x)); }

    private void play(VibrationEffect effect) {
        if (vib == null || effect == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                int u = "touch".equals(usage) ? VibrationAttributes.USAGE_TOUCH
                        : "alarm".equals(usage) ? VibrationAttributes.USAGE_ALARM
                        : VibrationAttributes.USAGE_MEDIA;
                vib.vibrate(effect, VibrationAttributes.createForUsage(u));
            } else {
                int u = "alarm".equals(usage) ? AudioAttributes.USAGE_ALARM
                        : "touch".equals(usage) ? AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
                        : AudioAttributes.USAGE_GAME;
                vib.vibrate(effect, new AudioAttributes.Builder().setUsage(u).build());
            }
        } catch (Throwable ignored) { }
    }

    private static int primId(String name) {
        switch (name) {
            case "tick": return VibrationEffect.Composition.PRIMITIVE_TICK;
            case "lowtick": return VibrationEffect.Composition.PRIMITIVE_LOW_TICK;
            case "thud": return VibrationEffect.Composition.PRIMITIVE_THUD;
            case "rise": return VibrationEffect.Composition.PRIMITIVE_QUICK_RISE;
            case "slowrise": return VibrationEffect.Composition.PRIMITIVE_SLOW_RISE;
            case "fall": return VibrationEffect.Composition.PRIMITIVE_QUICK_FALL;
            case "spin": return VibrationEffect.Composition.PRIMITIVE_SPIN;
            default: return VibrationEffect.Composition.PRIMITIVE_CLICK;
        }
    }

    /** Rough duration in ms used when primitives are missing. */
    private static int fallbackMs(String name) {
        switch (name) {
            case "tick": return 6;
            case "lowtick": return 12;
            case "thud": return 30;
            case "rise": case "fall": return 60;
            case "slowrise": return 120;
            case "spin": return 80;
            default: return 10;
        }
    }

    private VibrationEffect fallback(String name, float scale) {
        int ms = fallbackMs(name);
        int amp = hasAmp ? Math.max(1, Math.round(clamp(scale) * 255)) : VibrationEffect.DEFAULT_AMPLITUDE;
        return VibrationEffect.createOneShot(ms, amp);
    }

    @JavascriptInterface
    public String info() {
        return "{\"sdk\":" + Build.VERSION.SDK_INT
                + ",\"vibrator\":" + (vib != null)
                + ",\"amplitude\":" + hasAmp
                + ",\"primitives\":" + hasPrims
                + ",\"envelope\":" + hasEnvelope + "}";
    }

    @JavascriptInterface
    public void setUsage(String u) { usage = u == null ? "media" : u; }

    /** One primitive, e.g. prim("click", 0.8). */
    @JavascriptInterface
    public void prim(String name, float scale) {
        if (vib == null) return;
        float s = Math.max(0.01f, clamp(scale));
        if (hasPrims && Build.VERSION.SDK_INT >= 31) {
            play(VibrationEffect.startComposition().addPrimitive(primId(name), s).compose());
        } else {
            play(fallback(name, s));
        }
    }

    /** A sequence: "click:1:0,tick:0.5:60" = name:scale:delayMsBefore. */
    @JavascriptInterface
    public void compose(String spec) {
        if (vib == null || spec == null || spec.isEmpty()) return;
        String[] parts = spec.split(",");
        if (hasPrims && Build.VERSION.SDK_INT >= 31) {
            VibrationEffect.Composition c = VibrationEffect.startComposition();
            for (String p : parts) {
                String[] f = p.split(":");
                float s = f.length > 1 ? Math.max(0.01f, clamp(parseF(f[1], 1f))) : 1f;
                int d = f.length > 2 ? (int) parseF(f[2], 0f) : 0;
                c.addPrimitive(primId(f[0].trim()), s, Math.max(0, d));
            }
            play(c.compose());
        } else {
            // Build an on/off (or amplitude) waveform that approximates the sequence.
            long[] t = new long[parts.length * 2];
            int[] a = new int[parts.length * 2];
            for (int i = 0; i < parts.length; i++) {
                String[] f = parts[i].split(":");
                float s = f.length > 1 ? clamp(parseF(f[1], 1f)) : 1f;
                int d = f.length > 2 ? (int) parseF(f[2], 0f) : 0;
                t[i * 2] = Math.max(0, d);
                a[i * 2] = 0;
                t[i * 2 + 1] = fallbackMs(f[0].trim());
                a[i * 2 + 1] = Math.max(1, Math.round(s * 255));
            }
            play(hasAmp ? VibrationEffect.createWaveform(t, a, -1) : VibrationEffect.createWaveform(t, -1));
        }
    }

    /**
     * A smooth swell: up to `intensity`, hold, back to zero over `ms`.
     * Sharpness 0 = deep/soft rumble, 1 = crisp/bright buzz (envelope devices only).
     */
    @JavascriptInterface
    public void swell(float intensity, float sharpness, int ms) {
        if (vib == null) return;
        float i = clamp(intensity), sh = clamp(sharpness);
        int total = Math.max(60, ms);
        if (hasEnvelope && Build.VERSION.SDK_INT >= 36) {
            try {
                int seg = Math.max(20, total / 3);
                VibrationEffect e = new VibrationEffect.BasicEnvelopeBuilder()
                        .setInitialSharpness(sh)
                        .addControlPoint(i, sh, seg)
                        .addControlPoint(i, sh, seg)
                        .addControlPoint(0f, sh, seg)
                        .build();
                play(e);
                return;
            } catch (Throwable ignored) { /* fall through */ }
        }
        if (hasAmp) {
            int third = total / 3;
            long[] t = {third, third, third};
            int peak = Math.max(1, Math.round(i * 255));
            int[] a = {Math.max(1, peak / 2), peak, Math.max(1, peak / 3)};
            play(VibrationEffect.createWaveform(t, a, -1));
        } else {
            play(VibrationEffect.createOneShot(Math.max(1, Math.round(total * i * 0.5f)), VibrationEffect.DEFAULT_AMPLITUDE));
        }
    }

    @JavascriptInterface
    public void stop() {
        if (vib != null) try { vib.cancel(); } catch (Throwable ignored) { }
    }

    private static float parseF(String s, float def) {
        try { return Float.parseFloat(s.trim()); } catch (Exception e) { return def; }
    }
}
