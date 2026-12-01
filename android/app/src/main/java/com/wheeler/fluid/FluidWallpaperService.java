package com.wheeler.fluid;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.wallpaper.WallpaperService;
import android.util.SparseArray;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.SurfaceHolder;

import org.json.JSONObject;

/**
 * Live wallpaper. Battery rules:
 *  - draws only while visible;
 *  - in touch mode it stops drawing completely once the colour has faded to black;
 *  - frame rate is capped; quality is lower than the full app.
 */
public class FluidWallpaperService extends WallpaperService {

    public static final String PREFS = "fluid";
    public static final String KEY = "wallpaper";

    @Override
    public Engine onCreateEngine() { return new FluidEngine(); }

    /** Settings written by the app's wallpaper screen. */
    static class Config {
        FluidRenderer.Params params = new FluidRenderer.Params();
        boolean drift = false, splash = true, haptic = false, paused = false;
        int fps = 60, sim = 128, iters = 20;
        float dyeScale = 0.75f;

        static Config load(Context c) {
            Config k = new Config();
            String s = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "");
            if (s == null || s.isEmpty()) return k;
            try {
                JSONObject o = new JSONObject(s);
                k.params = FluidRenderer.Params.fromJson(o.optJSONObject("params"));
                k.drift = "drift".equals(o.optString("motion", "touch"));
                k.splash = o.optBoolean("splash", true);
                k.haptic = o.optBoolean("haptic", false);
                k.paused = o.optBoolean("paused", false);
                k.fps = Math.max(15, Math.min(120, o.optInt("fps", 60)));
                String q = o.optString("quality", "medium");
                if ("low".equals(q)) { k.sim = 64; k.dyeScale = 0.5f; k.iters = 12; }
                else if ("high".equals(q)) { k.sim = 256; k.dyeScale = 1f; k.iters = 30; }
                else { k.sim = 128; k.dyeScale = 0.75f; k.iters = 20; }
            } catch (Exception ignored) { }
            return k;
        }

        /** How long colour takes to fade fully to black, from the mode's fade settings. */
        long fadeMs() {
            float d = params.dyeDiss, f = Math.max(params.fade, 1e-4f), peak = 3f;
            double t = d > 0.001f ? Math.log(1 + d * peak / f) / d : peak / f;
            return (long) (Math.min(60, t) * 1000) + 1000;
        }
    }

    class FluidEngine extends Engine implements SharedPreferences.OnSharedPreferenceChangeListener, Choreographer.FrameCallback {

        /** GLSurfaceView that draws into the wallpaper's surface. */
        class WallpaperGLView extends GLSurfaceView {
            WallpaperGLView(Context c) { super(c); }
            @Override public SurfaceHolder getHolder() { return getSurfaceHolder(); }
            void destroy() { super.onDetachedFromWindow(); }
        }

        private WallpaperGLView view;
        private FluidRenderer renderer;
        private SharedPreferences prefs;
        private Config cfg;
        private Haptics haptics;
        private boolean visible = false, scheduled = false;
        private long lastFrameNs = 0, activeUntil = 0, driftStart = 0;
        private float lastXOffset = -1;
        private final SparseArray<float[]> ptrs = new SparseArray<>();

        @Override
        public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
            setTouchEventsEnabled(true);
            prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            prefs.registerOnSharedPreferenceChangeListener(this);
            cfg = Config.load(FluidWallpaperService.this);
            haptics = new Haptics(FluidWallpaperService.this);
            renderer = new FluidRenderer();
            applyConfig();
            view = new WallpaperGLView(FluidWallpaperService.this);
            view.setEGLContextClientVersion(3);
            view.setPreserveEGLContextOnPause(true);
            view.setRenderer(renderer);
            view.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        }

        private void applyConfig() {
            renderer.setParams(cfg.params);
            renderer.setQuality(cfg.sim, cfg.dyeScale, cfg.iters);
        }

        @Override
        public void onSharedPreferenceChanged(SharedPreferences p, String key) {
            if (!KEY.equals(key)) return;
            cfg = Config.load(FluidWallpaperService.this);
            applyConfig();
            if (cfg.paused) renderer.requestClear();
            if (visible) { if (!cfg.paused) splash(); wake(cfg.fadeMs()); if (cfg.paused) view.requestRender(); }
        }

        @Override
        public void onVisibilityChanged(boolean v) {
            visible = v;
            if (v) {
                view.onResume();
                renderer.resetClock();
                if (cfg.paused) { renderer.requestClear(); view.requestRender(); return; }
                if (cfg.splash) splash();
                wake(cfg.splash ? cfg.fadeMs() : 600);
            } else {
                scheduled = false;
                Choreographer.getInstance().removeFrameCallback(this);
                view.onPause();
            }
        }

        private void splash() {
            float[] c = renderer.pickColor(0);
            float x = 0.3f + (float) Math.random() * 0.4f, y = 0.35f + (float) Math.random() * 0.3f;
            double a = Math.random() * Math.PI * 2;
            float f = cfg.params.force * 0.12f;
            renderer.splat(x, y, (float) Math.cos(a) * f, (float) Math.sin(a) * f, c[0] * 0.9f, c[1] * 0.9f, c[2] * 0.9f, Math.max(0.12f, cfg.params.radius));
        }

        private void wake(long ms) {
            activeUntil = Math.max(activeUntil, SystemClock.uptimeMillis() + ms);
            if (!scheduled && visible) {
                scheduled = true;
                lastFrameNs = 0;
                renderer.resetClock();
                Choreographer.getInstance().postFrameCallback(this);
            }
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (!visible) { scheduled = false; return; }
            long now = SystemClock.uptimeMillis();
            if (cfg.paused) { scheduled = false; return; }
            if (!cfg.drift && now > activeUntil) {
                // Faded to black: draw one clean black frame, then stop completely.
                renderer.requestClear();
                view.requestRender();
                scheduled = false;
                return;
            }
            long minGap = 1_000_000_000L / cfg.fps - 2_000_000L;
            if (lastFrameNs == 0 || frameTimeNanos - lastFrameNs >= minGap) {
                lastFrameNs = frameTimeNanos;
                if (cfg.drift) drift(now);
                view.requestRender();
            }
            Choreographer.getInstance().postFrameCallback(this);
        }

        /** Two slow wandering emitters for the always-moving mode. */
        private void drift(long now) {
            if (driftStart == 0) driftStart = now;
            float t0 = (now - driftStart) / 1000f;
            for (int i = 0; i < 2; i++) {
                float t = t0 * (0.12f + i * 0.05f), ph = i * 2.4f;
                float x = 0.5f + 0.36f * (float) (Math.sin(t * 1.3 + ph) * Math.cos(t * 0.37 + ph * 0.5));
                float y = 0.5f + 0.34f * (float) Math.sin(t * 0.9 + ph * 1.7);
                float vx = (float) Math.cos(t * 1.3 + ph) * 0.4f, vy = (float) Math.cos(t * 0.9 + ph * 1.7) * 0.3f;
                float[] c = FluidRenderer.hsv(renderer.hue() + i * 0.5f, 1, cfg.params.intensity * 0.25f);
                renderer.splat(x, y, vx * cfg.params.force * 0.15f, vy * cfg.params.force * 0.15f, c[0], c[1], c[2], cfg.params.radius * 0.6f);
            }
        }

        @Override
        public void onTouchEvent(MotionEvent e) {
            if (cfg.paused || renderer == null) return;
            Rect f = getSurfaceHolder().getSurfaceFrame();
            float w = Math.max(1, f.width()), h = Math.max(1, f.height()), minD = Math.min(w, h);
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                int i = e.getActionIndex();
                float x = e.getX(i), y = e.getY(i);
                float[] c = renderer.pickColor(0);
                ptrs.put(e.getPointerId(i), new float[]{x, y, c[0], c[1], c[2]});
                renderer.splat(x / w, 1 - y / h, 0, 0, c[0] * 0.6f, c[1] * 0.6f, c[2] * 0.6f, cfg.params.radius);
                if (cfg.haptic) haptics.prim("tick", 0.5f);
                wake(cfg.fadeMs());
            } else if (action == MotionEvent.ACTION_MOVE) {
                for (int i = 0; i < e.getPointerCount(); i++) {
                    float[] p = ptrs.get(e.getPointerId(i));
                    if (p == null) continue;
                    float x = e.getX(i), y = e.getY(i), dx = x - p[0], dy = y - p[1];
                    if (Math.abs(dx) + Math.abs(dy) < 0.5f) continue;
                    float fx = dx / minD * cfg.params.force, fy = -dy / minD * cfg.params.force;
                    float[] c = "cycle".equals(cfg.params.color) ? renderer.pickColor(0) : new float[]{p[2], p[3], p[4]};
                    renderer.splat(x / w, 1 - y / h, fx, fy, c[0] * 0.25f, c[1] * 0.25f, c[2] * 0.25f, cfg.params.radius);
                    p[0] = x; p[1] = y;
                }
                wake(cfg.fadeMs());
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                ptrs.clear();
            } else if (action == MotionEvent.ACTION_POINTER_UP) {
                ptrs.remove(e.getPointerId(e.getActionIndex()));
            }
        }

        @Override
        public Bundle onCommand(String action, int x, int y, int z, Bundle extras, boolean resultRequested) {
            // Some launchers only send taps.
            if ("android.wallpaper.tap".equals(action) && !cfg.paused && ptrs.size() == 0) {
                Rect f = getSurfaceHolder().getSurfaceFrame();
                float[] c = renderer.pickColor(0);
                renderer.splat(x / (float) Math.max(1, f.width()), 1 - y / (float) Math.max(1, f.height()), 0, 0, c[0] * 0.7f, c[1] * 0.7f, c[2] * 0.7f, cfg.params.radius);
                wake(cfg.fadeMs());
            }
            return super.onCommand(action, x, y, z, extras, resultRequested);
        }

        @Override
        public void onOffsetsChanged(float xOffset, float yOffset, float xStep, float yStep, int xPixels, int yPixels) {
            // Swiping between home screen pages stirs whatever colour is still there.
            if (lastXOffset >= 0 && !cfg.paused) {
                float d = xOffset - lastXOffset;
                if (Math.abs(d) > 0.0005f) {
                    for (int i = 0; i < 3; i++) {
                        renderer.splat(0.5f, 0.2f + i * 0.3f, -d * cfg.params.force * 4f, 0, 0, 0, 0, 0.6f);
                    }
                    wake(1200);
                }
            }
            lastXOffset = xOffset;
        }

        @Override
        public void onDestroy() {
            Choreographer.getInstance().removeFrameCallback(this);
            if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(this);
            if (view != null) view.destroy();
            super.onDestroy();
        }
    }
}
