package com.wheeler.fluid;

import android.app.Activity;
import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;

import java.io.OutputStream;

/** Lets the page turn the live wallpaper on/off, change its settings and save images. */
public class WallpaperBridge {
    private final Activity activity;

    WallpaperBridge(Activity a) { activity = a; }

    @JavascriptInterface
    public boolean isActive() {
        try {
            WallpaperInfo i = WallpaperManager.getInstance(activity).getWallpaperInfo();
            return i != null && activity.getPackageName().equals(i.getPackageName());
        } catch (Throwable t) { return false; }
    }

    /** Opens Android's live wallpaper preview with Fluid selected. */
    @JavascriptInterface
    public void open() {
        activity.runOnUiThread(() -> {
            try {
                Intent it = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
                it.putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                        new ComponentName(activity, FluidWallpaperService.class));
                activity.startActivity(it);
            } catch (Throwable t) {
                try { activity.startActivity(new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)); }
                catch (Throwable ignored) { }
            }
        });
    }

    @JavascriptInterface
    public void save(String json) {
        activity.getSharedPreferences(FluidWallpaperService.PREFS, Context.MODE_PRIVATE)
                .edit().putString(FluidWallpaperService.KEY, json).apply();
    }

    @JavascriptInterface
    public String load() {
        return activity.getSharedPreferences(FluidWallpaperService.PREFS, Context.MODE_PRIVATE)
                .getString(FluidWallpaperService.KEY, "");
    }

    /** Removes Fluid and goes back to the phone's default wallpaper. */
    @JavascriptInterface
    public boolean remove() {
        try { WallpaperManager.getInstance(activity).clear(); return true; }
        catch (Throwable t) { return false; }
    }

    /** Saves a PNG (base64) into Pictures/Fluid. */
    @JavascriptInterface
    public boolean saveImage(String base64) {
        if (Build.VERSION.SDK_INT < 29) return false;
        try {
            byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
            ContentValues v = new ContentValues();
            v.put(MediaStore.Images.Media.DISPLAY_NAME, "fluid-" + System.currentTimeMillis() + ".png");
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Fluid");
            ContentResolver r = activity.getContentResolver();
            Uri uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return false;
            try (OutputStream out = r.openOutputStream(uri)) {
                if (out == null) return false;
                out.write(bytes);
            }
            return true;
        } catch (Throwable t) { return false; }
    }
}
