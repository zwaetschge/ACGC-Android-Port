package com.acpc.port;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.RelativeLayout;

import org.libsdl.app.SDLActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

public class GameActivity extends SDLActivity {

    /** Pushes the on-screen pad state into PADRead (android_glue.c). */
    public static native void nativeTouchPad(int buttons, int stickX, int stickY, int cstickX, int cstickY);

    private static final int[] RENDER_HEIGHTS = {480, 540, 720, 0};
    private static final int DEFAULT_RENDER_HEIGHT = 540;

    static final String ORIENT_AUTO = "auto";
    static final String ORIENT_LANDSCAPE = "landscape";
    static final String ORIENT_PORTRAIT = "portrait";
    private static final String[] ORIENTATIONS = {ORIENT_AUTO, ORIENT_LANDSCAPE, ORIENT_PORTRAIT};

    private TouchControlsView touchControls;
    private int lastFixedW = -1;
    private int lastFixedH = -1;

    @Override
    protected String[] getLibraries() {
        // single library: game code + SDL2 static
        return new String[]{"AnimalCrossing"};
    }

    @Override
    protected String[] getArguments() {
        return new String[0]; // "--verbose" enables the diagnostic logs in stdout.log
    }

    @Override
    public void setOrientationBis(int w, int h, boolean resizable, String hint) {
        // SDL_CreateWindow calls this from SDLThread; enforce the launcher's orientation choice.
        runOnUiThread(this::applyOrientation);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        applyOrientation();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        extractAssetsOnce();
        super.onCreate(savedInstanceState);
        setupRenderResolution();
        lockRefreshRate();
        if (mLayout != null && touchOverlayEnabled(this)) {
            touchControls = new TouchControlsView(this);
            mLayout.addView(touchControls, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mSurface != null && mSurface.getWidth() > 0 && mSurface.getHeight() > 0) {
            applyFixedSurfaceSize(mSurface.getWidth(), mSurface.getHeight());
        }
    }

    /** Internal render short-side resolution in pixels, 0 = native. */
    static int renderHeight(Context ctx) {
        return ctx.getSharedPreferences("video", MODE_PRIVATE).getInt("render_height", DEFAULT_RENDER_HEIGHT);
    }

    static void setRenderHeight(Context ctx, int height) {
        ctx.getSharedPreferences("video", MODE_PRIVATE).edit().putInt("render_height", height).apply();
    }

    static int nextRenderHeight(int current) {
        for (int i = 0; i < RENDER_HEIGHTS.length; i++) {
            if (RENDER_HEIGHTS[i] == current) return RENDER_HEIGHTS[(i + 1) % RENDER_HEIGHTS.length];
        }
        return DEFAULT_RENDER_HEIGHT;
    }

    static String orientation(Context ctx) {
        return ctx.getSharedPreferences("video", MODE_PRIVATE).getString("orientation", ORIENT_AUTO);
    }

    static void setOrientation(Context ctx, String mode) {
        ctx.getSharedPreferences("video", MODE_PRIVATE).edit().putString("orientation", mode).apply();
    }

    static String nextOrientation(String current) {
        for (int i = 0; i < ORIENTATIONS.length; i++) {
            if (ORIENTATIONS[i].equals(current)) return ORIENTATIONS[(i + 1) % ORIENTATIONS.length];
        }
        return ORIENT_AUTO;
    }

    private void applyOrientation() {
        String mode = orientation(this);
        if (ORIENT_LANDSCAPE.equals(mode)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        } else if (ORIENT_PORTRAIT.equals(mode)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        } else {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_USER);
        }
    }

    /**
     * A fixed-size surface is upscaled by the display compositor, so the GPU only fills the smaller
     * buffer. Tracking actual view bounds keeps the buffer aspect ratio exact across rotations,
     * portrait mode, foldables, and split-screen.
     */
    private void setupRenderResolution() {
        if (mSurface == null) return;
        // SDL adds the surface as wrap_content, which would show a smaller fixed buffer unscaled.
        mSurface.setLayoutParams(new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mSurface.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int vw = r - l, vh = b - t;
            if (vw > 0 && vh > 0) applyFixedSurfaceSize(vw, vh);
        });
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        if (dm.widthPixels > 0 && dm.heightPixels > 0) {
            applyFixedSurfaceSize(dm.widthPixels, dm.heightPixels);
        }
    }

    private void applyFixedSurfaceSize(int vw, int vh) {
        if (mSurface == null) return;
        int target = renderHeight(this);
        int shortSide = Math.min(vw, vh);
        if (target <= 0 || shortSide <= target) {
            if (lastFixedW != 0 || lastFixedH != 0) {
                lastFixedW = 0;
                lastFixedH = 0;
                mSurface.getHolder().setSizeFromLayout();
            }
            return;
        }
        float scale = (float) target / shortSide;
        int fw = Math.round(vw * scale) & ~1;
        int fh = Math.round(vh * scale) & ~1;
        if (fw == lastFixedW && fh == lastFixedH) return;
        lastFixedW = fw;
        lastFixedH = fh;
        mSurface.getHolder().setFixedSize(fw, fh);
    }

    /** The game is paced at 60 fps; on a 90/120 Hz panel that judders unless the display runs at 60. */
    private void lockRefreshRate() {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.preferredRefreshRate = 60f;
        getWindow().setAttributes(lp);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mSurface != null) {
            mSurface.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override
                public void surfaceCreated(SurfaceHolder holder) {
                    holder.getSurface().setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
                }

                @Override
                public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                }

                @Override
                public void surfaceDestroyed(SurfaceHolder holder) {
                }
            });
        }
    }

    static boolean touchOverlayEnabled(Context ctx) {
        return ctx.getSharedPreferences("controls", MODE_PRIVATE).getBoolean("touch_overlay", true);
    }

    static void setTouchOverlayEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences("controls", MODE_PRIVATE).edit().putBoolean("touch_overlay", on).apply();
    }

    /** A physical controller or keyboard hides the overlay; touching the screen shows it again. */
    private void hideTouchControls() {
        if (touchControls != null && touchControls.getAlpha() > 0f) {
            touchControls.setAlpha(0f);
            touchControls.reset();
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (touchControls != null && touchControls.getAlpha() == 0f
                && ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            touchControls.setAlpha(1f);
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int vol = event.getKeyCode();
        if (vol != KeyEvent.KEYCODE_VOLUME_UP && vol != KeyEvent.KEYCODE_VOLUME_DOWN
                && vol != KeyEvent.KEYCODE_BACK && event.getDeviceId() > 0) {
            hideTouchControls();
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if ((ev.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            hideTouchControls();
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    /** The native layer loads shaders and writes saves relative to the data dir. */
    private void extractAssetsOnce() {
        Storage.migrate(this);
        File dir = Storage.dataDir(this);
        try {
            android.system.Os.setenv("ACPC_DATA_DIR", dir.getAbsolutePath(), true);
            android.system.Os.setenv("ACPC_ROM_DIR", RomManager.romDir(this).getAbsolutePath(), true);
        } catch (android.system.ErrnoException e) {
            throw new IllegalStateException(e);
        }
        File[] dirs = {
                RomManager.romDir(this), new File(dir, "save"),
                new File(dir, "save/card_a"), new File(dir, "save/card_b"),
                new File(dir, "texture_pack"), new File(dir, "shaders"),
        };
        for (File d : dirs) if (!d.exists()) d.mkdirs();

        copyAssetIfNeeded("shaders/default.vert", new File(dir, "shaders/default.vert"));
        copyAssetIfNeeded("shaders/default.frag", new File(dir, "shaders/default.frag"));
    }

    private void copyAssetIfNeeded(String asset, File target) {
        if (target.exists() && target.length() > 0) return;
        try (InputStream in = getAssets().open(asset);
             OutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (Exception ignored) {
        }
    }
}
