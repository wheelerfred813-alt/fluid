package com.wheeler.fluid;

import android.opengl.GLES20;
import android.opengl.GLES30;
import android.opengl.GLSurfaceView;

import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** Native port of the page's fluid simulation, used by the live wallpaper. */
public class FluidRenderer implements GLSurfaceView.Renderer {

    /** Look and motion settings, filled from the same mode presets the page uses. */
    public static class Params {
        public float curl = 30, velDiss = 0.2f, dyeDiss = 0.8f, fade = 0.012f, radius = 0.25f, force = 6000,
                intensity = 0.6f, contrast = 1.4f, cutoff = 0.03f, saturation = 1, brightness = 1, glow = 0,
                buoy = 0, tintHue = 200;
        public int palette = 0, sym = 1;
        public boolean mirror = false, sparks = false;
        public String color = "random";

        public static Params fromJson(JSONObject o) {
            Params p = new Params();
            if (o == null) return p;
            p.curl = (float) o.optDouble("curl", p.curl);
            p.velDiss = (float) o.optDouble("velDiss", p.velDiss);
            p.dyeDiss = (float) o.optDouble("dyeDiss", p.dyeDiss);
            p.fade = (float) o.optDouble("fade", p.fade);
            p.radius = (float) o.optDouble("radius", p.radius);
            p.force = (float) o.optDouble("force", p.force);
            p.intensity = (float) o.optDouble("intensity", p.intensity);
            p.contrast = (float) o.optDouble("contrast", p.contrast);
            p.cutoff = (float) o.optDouble("cutoff", p.cutoff);
            p.saturation = (float) o.optDouble("saturation", p.saturation);
            p.brightness = (float) o.optDouble("brightness", p.brightness);
            p.glow = (float) o.optDouble("glow", p.glow);
            p.buoy = (float) o.optDouble("buoy", p.buoy);
            p.tintHue = (float) o.optDouble("tintHue", p.tintHue);
            p.palette = o.optInt("palette", p.palette);
            p.sym = Math.max(1, o.optInt("sym", p.sym));
            p.mirror = o.optBoolean("mirror", p.mirror);
            p.sparks = o.optBoolean("sparks", p.sparks);
            p.color = o.optString("color", p.color);
            return p;
        }
    }

    private volatile Params params = new Params();
    private volatile int simRes = 128, iters = 20;
    private volatile float dyeScale = 0.75f;
    private volatile boolean reinit = false, clearRequested = false;
    private final List<float[]> pending = new ArrayList<>();
    private final Random rnd = new Random();
    private float hueClock = rnd.nextFloat();

    private int width = 1, height = 1;
    private boolean ready = false;
    private long lastNs = 0;

    private FloatBuffer quad;
    private Prog pCopy, pClear, pSplat, pAdvect, pDiv, pCurl, pVort, pBuoy, pPressure, pGrad, pDisplay;
    private Double dye, vel, pressure;
    private Fbo divergence, curlT;

    // ---------- public API (any thread) ----------
    public void setParams(Params p) { params = p; }
    public void setQuality(int sim, float dye, int it) {
        if (sim != simRes || dye != dyeScale) reinit = true;
        simRes = sim; dyeScale = dye; iters = it;
    }
    public void requestClear() { clearRequested = true; }
    public float hue() { return hueClock; }

    /** x,y in 0..1 (y up), dx,dy velocity, rgb colour, radius. */
    public void splat(float x, float y, float dx, float dy, float r, float g, float b, float radius) {
        synchronized (pending) { pending.add(new float[]{x, y, dx, dy, r, g, b, radius}); }
    }

    /** Colour for a new splat, following the mode's colour rule. */
    public float[] pickColor(float seed) {
        Params p = params;
        float I = p.intensity;
        switch (p.color) {
            case "white": return new float[]{I, I, I};
            case "cycle": return hsv(hueClock + seed * 0.08f, 1, I);
            case "aurora": {
                float[][] A = {{0.1f, 1, 0.45f}, {0.05f, 0.9f, 0.8f}, {0.5f, 0.2f, 1}, {0.85f, 0.15f, 0.75f}, {0.2f, 1, 0.25f}};
                float[] c = A[rnd.nextInt(A.length)];
                return new float[]{c[0] * I, c[1] * I, c[2] * I};
            }
            default: return hsv(rnd.nextFloat(), 1, I);
        }
    }

    public static float[] hsv(float h, float s, float v) {
        h = h - (float) Math.floor(h);
        int i = (int) Math.floor(h * 6);
        float f = h * 6 - i, p = v * (1 - s), q = v * (1 - f * s), t = v * (1 - (1 - f) * s);
        switch (i % 6) {
            case 0: return new float[]{v, t, p};
            case 1: return new float[]{q, v, p};
            case 2: return new float[]{p, v, t};
            case 3: return new float[]{p, q, v};
            case 4: return new float[]{t, p, v};
            default: return new float[]{v, p, q};
        }
    }

    public Params params() { return params; }
    public int width() { return width; }
    public int height() { return height; }

    // ---------- GL ----------
    private static final String VS =
            "precision highp float;\n" +
            "attribute vec2 aPos; uniform vec2 texelSize;\n" +
            "varying vec2 vUv,vL,vR,vT,vB;\n" +
            "void main(){vUv=aPos*.5+.5;vL=vUv-vec2(texelSize.x,0.);vR=vUv+vec2(texelSize.x,0.);vT=vUv+vec2(0.,texelSize.y);vB=vUv-vec2(0.,texelSize.y);gl_Position=vec4(aPos,0.,1.);}";
    private static final String H = "precision highp float; precision highp sampler2D; varying vec2 vUv,vL,vR,vT,vB;\n";

    private static final String FS_COPY = H + "uniform sampler2D uT; void main(){gl_FragColor=texture2D(uT,vUv);}";
    private static final String FS_CLEAR = H + "uniform sampler2D uT; uniform float value; void main(){gl_FragColor=value*texture2D(uT,vUv);}";
    private static final String FS_SPLAT = H + "uniform sampler2D uT; uniform float aspect,radius; uniform vec3 color; uniform vec2 point;\n" +
            "void main(){vec2 p=vUv-point;p.x*=aspect;vec3 s=exp(-dot(p,p)/radius)*color;gl_FragColor=vec4(texture2D(uT,vUv).xyz+s,1.);}";
    private static final String FS_ADVECT = H + "uniform sampler2D uVel,uSrc; uniform vec2 texelSize; uniform float dt,diss,fade;\n" +
            "void main(){vec2 co=vUv-dt*texture2D(uVel,vUv).xy*texelSize;vec4 r=texture2D(uSrc,co);r/=1.+diss*dt;if(fade>0.){r=max(r-fade*dt,0.);}gl_FragColor=r;}";
    private static final String FS_DIV = H + "uniform sampler2D uVel;\n" +
            "void main(){float L=texture2D(uVel,vL).x,R=texture2D(uVel,vR).x,T=texture2D(uVel,vT).y,B=texture2D(uVel,vB).y;vec2 C=texture2D(uVel,vUv).xy;\n" +
            "if(vL.x<0.)L=-C.x;if(vR.x>1.)R=-C.x;if(vT.y>1.)T=-C.y;if(vB.y<0.)B=-C.y;gl_FragColor=vec4(.5*(R-L+T-B),0.,0.,1.);}";
    private static final String FS_CURL = H + "uniform sampler2D uVel;\n" +
            "void main(){float L=texture2D(uVel,vL).y,R=texture2D(uVel,vR).y,T=texture2D(uVel,vT).x,B=texture2D(uVel,vB).x;gl_FragColor=vec4(.5*(R-L-T+B),0.,0.,1.);}";
    private static final String FS_VORT = H + "uniform sampler2D uVel,uCurl; uniform float curl,dt;\n" +
            "void main(){float L=texture2D(uCurl,vL).x,R=texture2D(uCurl,vR).x,T=texture2D(uCurl,vT).x,B=texture2D(uCurl,vB).x,C=texture2D(uCurl,vUv).x;\n" +
            "vec2 f=.5*vec2(abs(T)-abs(B),abs(R)-abs(L));f/=length(f)+1e-4;f*=curl*C;f.y*=-1.;\n" +
            "vec2 v=texture2D(uVel,vUv).xy+f*dt;v=clamp(v,-1000.,1000.);gl_FragColor=vec4(v,0.,1.);}";
    private static final String FS_BUOY = H + "uniform sampler2D uVel,uDye; uniform float k,dt;\n" +
            "void main(){vec3 d=texture2D(uDye,vUv).rgb;float h=max(d.r,max(d.g,d.b));vec2 v=texture2D(uVel,vUv).xy;v.y+=k*min(h,2.)*dt*60.;gl_FragColor=vec4(v,0.,1.);}";
    private static final String FS_PRESSURE = H + "uniform sampler2D uP,uDiv;\n" +
            "void main(){float L=texture2D(uP,vL).x,R=texture2D(uP,vR).x,T=texture2D(uP,vT).x,B=texture2D(uP,vB).x,d=texture2D(uDiv,vUv).x;gl_FragColor=vec4((L+R+B+T-d)*.25,0.,0.,1.);}";
    private static final String FS_GRAD = H + "uniform sampler2D uP,uVel;\n" +
            "void main(){float L=texture2D(uP,vL).x,R=texture2D(uP,vR).x,T=texture2D(uP,vT).x,B=texture2D(uP,vB).x;vec2 v=texture2D(uVel,vUv).xy-vec2(R-L,T-B);gl_FragColor=vec4(v,0.,1.);}";
    private static final String FS_DISPLAY = H + "uniform sampler2D uT; uniform vec2 texelSize; uniform float cutoff,contrast,sat,bright,glow; uniform int palette; uniform vec3 tint;\n" +
            "vec3 fire(float v){v=clamp(v,0.,1.6);return vec3(clamp(v*2.2,0.,1.),clamp(v*2.2-.75,0.,1.),clamp(v*2.2-1.9,0.,1.));}\n" +
            "void main(){vec3 c=texture2D(uT,vUv).rgb;\n" +
            "if(glow>0.){vec3 g=vec3(0.);vec2 o=texelSize*5.;\n" +
            "g+=texture2D(uT,vUv+vec2(o.x,0.)).rgb+texture2D(uT,vUv-vec2(o.x,0.)).rgb+texture2D(uT,vUv+vec2(0.,o.y)).rgb+texture2D(uT,vUv-vec2(0.,o.y)).rgb;\n" +
            "g+=texture2D(uT,vUv+o).rgb+texture2D(uT,vUv-o).rgb+texture2D(uT,vUv+vec2(o.x,-o.y)).rgb+texture2D(uT,vUv+vec2(-o.x,o.y)).rgb;c+=g*.125*glow;}\n" +
            "c=max(c,0.);\n" +
            "if(palette==1){c=fire(max(c.r,max(c.g,c.b)));}else if(palette==2){c=tint*max(c.r,max(c.g,c.b));}\n" +
            "float l=dot(c,vec3(.299,.587,.114));c=max(mix(vec3(l),c,sat),0.);c*=bright;\n" +
            "float m=max(c.r,max(c.g,c.b));if(m>0.){c*=pow(m,contrast)/m;}\n" +
            "m=max(c.r,max(c.g,c.b));c*=smoothstep(cutoff,cutoff*1.25+.002,m);\n" +
            "float mm=max(m,1.);c=mix(c/mm,clamp(c,0.,1.),.35);gl_FragColor=vec4(c,1.);}";

    private static class Prog {
        final int id;
        final Map<String, Integer> u = new HashMap<>();
        Prog(int id) { this.id = id; }
        int u(String n) {
            Integer l = u.get(n);
            if (l == null) { l = GLES20.glGetUniformLocation(id, n); u.put(n, l); }
            return l;
        }
        void use() { GLES20.glUseProgram(id); }
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Shader: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private int vsId;
    private Prog prog(String fs) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vsId);
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs));
        GLES20.glBindAttribLocation(p, 0, "aPos");
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Link: " + GLES20.glGetProgramInfoLog(p));
        return new Prog(p);
    }

    private static class Fbo {
        int tex, fbo, w, h;
        Fbo(int w, int h) {
            this.w = w; this.h = h;
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            tex = t[0];
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null);
            int[] f = new int[1];
            GLES20.glGenFramebuffers(1, f, 0);
            fbo = f[0];
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0);
            GLES20.glViewport(0, 0, w, h);
            GLES20.glClearColor(0, 0, 0, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        }
        int attach(int unit) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            return unit;
        }
        void delete() {
            GLES20.glDeleteTextures(1, new int[]{tex}, 0);
            GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0);
        }
    }

    private static class Double {
        Fbo read, write;
        final int w, h;
        Double(int w, int h) { this.w = w; this.h = h; read = new Fbo(w, h); write = new Fbo(w, h); }
        void swap() { Fbo t = read; read = write; write = t; }
        void delete() { read.delete(); write.delete(); }
    }

    @Override
    public void onSurfaceCreated(GL10 unused, EGLConfig config) {
        float[] v = {-1, -1, -1, 1, 1, -1, 1, 1};
        quad = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(v).position(0);
        vsId = shader(GLES20.GL_VERTEX_SHADER, VS);
        pCopy = prog(FS_COPY); pClear = prog(FS_CLEAR); pSplat = prog(FS_SPLAT); pAdvect = prog(FS_ADVECT);
        pDiv = prog(FS_DIV); pCurl = prog(FS_CURL); pVort = prog(FS_VORT); pBuoy = prog(FS_BUOY);
        pPressure = prog(FS_PRESSURE); pGrad = prog(FS_GRAD); pDisplay = prog(FS_DISPLAY);
        GLES20.glDisable(GLES20.GL_DITHER);   // no dither noise in the blacks
        GLES20.glDisable(GLES20.GL_BLEND);
        dye = null; vel = null; pressure = null; divergence = null; curlT = null;
        ready = false;
    }

    @Override
    public void onSurfaceChanged(GL10 unused, int w, int h) {
        width = Math.max(1, w); height = Math.max(1, h);
        initFbos();
    }

    private int[] resOf(int r) {
        float a = (float) width / height;
        if (a < 1) a = 1 / a;
        int mn = r, mx = Math.round(r * a);
        return width > height ? new int[]{mx, mn} : new int[]{mn, mx};
    }

    private void initFbos() {
        if (dye != null) dye.delete();
        if (vel != null) vel.delete();
        if (pressure != null) pressure.delete();
        if (divergence != null) divergence.delete();
        if (curlT != null) curlT.delete();
        int[] s = resOf(simRes);
        int dw = Math.max(16, Math.round(width * dyeScale)), dh = Math.max(16, Math.round(height * dyeScale));
        dye = new Double(dw, dh);
        vel = new Double(s[0], s[1]);
        pressure = new Double(s[0], s[1]);
        divergence = new Fbo(s[0], s[1]);
        curlT = new Fbo(s[0], s[1]);
        reinit = false;
        ready = true;
    }

    private void blit(Fbo t) {
        if (t != null) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, t.fbo);
            GLES20.glViewport(0, 0, t.w, t.h);
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(0, 0, width, height);
        }
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void rawSplat(float x, float y, float dx, float dy, float r, float g, float b, float radius) {
        float aspect = (float) width / height;
        float rad = radius / 100f;
        if (aspect > 1) rad *= aspect;
        pSplat.use();
        GLES20.glUniform1i(pSplat.u("uT"), vel.read.attach(0));
        GLES20.glUniform1f(pSplat.u("aspect"), aspect);
        GLES20.glUniform2f(pSplat.u("point"), x, y);
        GLES20.glUniform3f(pSplat.u("color"), dx, dy, 0);
        GLES20.glUniform1f(pSplat.u("radius"), rad);
        GLES20.glUniform2f(pSplat.u("texelSize"), 1f / vel.w, 1f / vel.h);
        blit(vel.write); vel.swap();
        if (r != 0 || g != 0 || b != 0) {
            GLES20.glUniform1i(pSplat.u("uT"), dye.read.attach(0));
            GLES20.glUniform3f(pSplat.u("color"), r, g, b);
            GLES20.glUniform2f(pSplat.u("texelSize"), 1f / dye.w, 1f / dye.h);
            blit(dye.write); dye.swap();
        }
    }

    private void symSplat(float[] s) {
        Params p = params;
        int n = p.sym;
        float cx = (s[0] - 0.5f) * width, cy = (s[1] - 0.5f) * height;
        for (int k = 0; k < n; k++) {
            double a = k * 2 * Math.PI / n;
            float ca = (float) Math.cos(a), sa = (float) Math.sin(a);
            float px = cx * ca - cy * sa, py = cx * sa + cy * ca, vx = s[2] * ca - s[3] * sa, vy = s[2] * sa + s[3] * ca;
            rawSplat(px / width + 0.5f, py / height + 0.5f, vx, vy, s[4], s[5], s[6], s[7]);
            if (p.mirror) rawSplat(-px / width + 0.5f, py / height + 0.5f, -vx, vy, s[4], s[5], s[6], s[7]);
        }
    }

    private void clearAll() {
        pClear.use();
        GLES20.glUniform1f(pClear.u("value"), 0);
        for (Double d : new Double[]{dye, vel, pressure}) {
            GLES20.glUniform2f(pClear.u("texelSize"), 1f / d.w, 1f / d.h);
            GLES20.glUniform1i(pClear.u("uT"), d.read.attach(0));
            blit(d.write); d.swap();
        }
    }

    private void step(float dt) {
        Params p = params;
        float tx = 1f / vel.w, ty = 1f / vel.h;

        pCurl.use();
        GLES20.glUniform2f(pCurl.u("texelSize"), tx, ty);
        GLES20.glUniform1i(pCurl.u("uVel"), vel.read.attach(0));
        blit(curlT);

        pVort.use();
        GLES20.glUniform2f(pVort.u("texelSize"), tx, ty);
        GLES20.glUniform1i(pVort.u("uVel"), vel.read.attach(0));
        GLES20.glUniform1i(pVort.u("uCurl"), curlT.attach(1));
        GLES20.glUniform1f(pVort.u("curl"), p.curl);
        GLES20.glUniform1f(pVort.u("dt"), dt);
        blit(vel.write); vel.swap();

        if (p.buoy > 0) {
            pBuoy.use();
            GLES20.glUniform2f(pBuoy.u("texelSize"), tx, ty);
            GLES20.glUniform1i(pBuoy.u("uVel"), vel.read.attach(0));
            GLES20.glUniform1i(pBuoy.u("uDye"), dye.read.attach(1));
            GLES20.glUniform1f(pBuoy.u("k"), p.buoy);
            GLES20.glUniform1f(pBuoy.u("dt"), dt);
            blit(vel.write); vel.swap();
        }

        pDiv.use();
        GLES20.glUniform2f(pDiv.u("texelSize"), tx, ty);
        GLES20.glUniform1i(pDiv.u("uVel"), vel.read.attach(0));
        blit(divergence);

        pClear.use();
        GLES20.glUniform2f(pClear.u("texelSize"), tx, ty);
        GLES20.glUniform1i(pClear.u("uT"), pressure.read.attach(0));
        GLES20.glUniform1f(pClear.u("value"), 0.8f);
        blit(pressure.write); pressure.swap();

        pPressure.use();
        GLES20.glUniform2f(pPressure.u("texelSize"), tx, ty);
        GLES20.glUniform1i(pPressure.u("uDiv"), divergence.attach(0));
        for (int i = 0; i < iters; i++) {
            GLES20.glUniform1i(pPressure.u("uP"), pressure.read.attach(1));
            blit(pressure.write); pressure.swap();
        }

        pGrad.use();
        GLES20.glUniform2f(pGrad.u("texelSize"), tx, ty);
        GLES20.glUniform1i(pGrad.u("uP"), pressure.read.attach(0));
        GLES20.glUniform1i(pGrad.u("uVel"), vel.read.attach(1));
        blit(vel.write); vel.swap();

        pAdvect.use();
        GLES20.glUniform2f(pAdvect.u("texelSize"), tx, ty);
        GLES20.glUniform1i(pAdvect.u("uVel"), vel.read.attach(0));
        GLES20.glUniform1i(pAdvect.u("uSrc"), vel.read.attach(0));
        GLES20.glUniform1f(pAdvect.u("dt"), dt);
        GLES20.glUniform1f(pAdvect.u("diss"), p.velDiss);
        GLES20.glUniform1f(pAdvect.u("fade"), 0);
        blit(vel.write); vel.swap();

        GLES20.glUniform1i(pAdvect.u("uVel"), vel.read.attach(0));
        GLES20.glUniform1i(pAdvect.u("uSrc"), dye.read.attach(1));
        GLES20.glUniform1f(pAdvect.u("diss"), p.dyeDiss);
        GLES20.glUniform1f(pAdvect.u("fade"), p.fade);
        blit(dye.write); dye.swap();
    }

    private void display() {
        Params p = params;
        pDisplay.use();
        GLES20.glUniform2f(pDisplay.u("texelSize"), 1f / dye.w, 1f / dye.h);
        GLES20.glUniform1i(pDisplay.u("uT"), dye.read.attach(0));
        GLES20.glUniform1f(pDisplay.u("cutoff"), p.cutoff);
        GLES20.glUniform1f(pDisplay.u("contrast"), p.contrast);
        GLES20.glUniform1f(pDisplay.u("sat"), p.saturation);
        GLES20.glUniform1f(pDisplay.u("bright"), p.brightness);
        GLES20.glUniform1f(pDisplay.u("glow"), p.glow);
        GLES20.glUniform1i(pDisplay.u("palette"), p.palette);
        float[] t = hsv(p.tintHue / 360f, 0.85f, 1);
        GLES20.glUniform3f(pDisplay.u("tint"), t[0], t[1], t[2]);
        blit(null);
    }

    @Override
    public void onDrawFrame(GL10 unused) {
        if (!ready || reinit) initFbos();
        long now = System.nanoTime();
        float dt = lastNs == 0 ? 1f / 60 : Math.min((now - lastNs) / 1e9f, 1f / 30);
        lastNs = now;
        hueClock += dt * 0.08f;
        if (clearRequested) {
            clearRequested = false;
            synchronized (pending) { pending.clear(); }
            clearAll();
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(0, 0, width, height);
            GLES20.glClearColor(0, 0, 0, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            lastNs = 0;
            return;
        }
        List<float[]> todo;
        synchronized (pending) { todo = new ArrayList<>(pending); pending.clear(); }
        for (float[] s : todo) symSplat(s);
        step(dt);
        display();
    }

    /** Call when rendering resumes after a pause so the first frame doesn't jump. */
    public void resetClock() { lastNs = 0; }
}
