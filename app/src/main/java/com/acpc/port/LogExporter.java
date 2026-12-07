package com.acpc.port;

import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.ConfigurationInfo;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Process;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Builds self-describing diagnostic logs (header + runtime logs + filtered logcat)
 * for 1-tap clipboard copy and Android SAF export to attach to GitHub issues.
 */
final class LogExporter {

    private static final int CLIPBOARD_STDOUT_MAX = 128 * 1024;
    private static final int EXPORT_STDOUT_MAX = 512 * 1024;
    private static final int STDERR_MAX = 64 * 1024;
    private static final int CLIPBOARD_TOTAL_MAX = 200 * 1024;

    private static volatile String cachedGpu;

    private LogExporter() {
    }

    static String suggestedFilename() {
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        return "acgc-log-" + stamp + ".txt";
    }

    static boolean hasRuntimeLog(Context ctx) {
        return findLogFile(ctx, "stdout.log") != null || findLogFile(ctx, "stderr.log") != null;
    }

    /** Copies the diagnostic header + filtered runtime/logcat log to the system clipboard. */
    static void copyToClipboard(Context ctx) {
        String full = collectLog(ctx, true);
        if (full.length() > CLIPBOARD_TOTAL_MAX) {
            int headerEnd = full.indexOf("\n===");
            String header = headerEnd > 0 ? full.substring(0, headerEnd + 1) : "";
            int keepTail = Math.max(4096, CLIPBOARD_TOTAL_MAX - header.length() - 64);
            full = header + "\n[... truncated for clipboard; use Export Log (GitHub) for full file ...]\n"
                    + full.substring(full.length() - keepTail);
        }
        ClipboardManager cm = ctx.getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Animal Crossing Android Log", full));
        }
    }

    /** Writes the full diagnostic header + runtime logs + logcat to a SAF document URI. */
    static void exportToUri(Context ctx, Uri uri) throws IOException {
        String content = collectLog(ctx, false);
        try (OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new IOException("cannot open destination");
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    static String collectLog(Context ctx, boolean forClipboard) {
        StringBuilder sb = new StringBuilder(16384);
        sb.append(buildDiagnosticHeader(ctx));

        File stderr = findLogFile(ctx, "stderr.log");
        sb.append("\n=== stderr.log ===\n");
        if (stderr != null) {
            sb.append(readTailFiltered(stderr, STDERR_MAX, false));
        } else {
            sb.append("(none yet)\n");
        }

        File stdout = findLogFile(ctx, "stdout.log");
        sb.append("\n=== stdout.log ===\n");
        if (stdout != null) {
            sb.append(readTailFiltered(stdout, forClipboard ? CLIPBOARD_STDOUT_MAX : EXPORT_STDOUT_MAX, true));
        } else {
            sb.append("(none yet)\n");
        }

        sb.append("\n=== logcat (app & crashes) ===\n");
        sb.append(readLogcat(ctx));
        return sb.toString();
    }

    /** Compact 6-line diagnostic header always prepended to copied and exported logs. */
    static String buildDiagnosticHeader(Context ctx) {
        String verName = "?";
        long verCode = 0;
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (pi.versionName != null) verName = pi.versionName;
            verCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception ignored) {
        }

        String abis = Build.SUPPORTED_ABIS != null ? String.join(",", Build.SUPPORTED_ABIS) : "?";
        int res = GameActivity.renderHeight(ctx);
        String resStr = res > 0 ? res + "p" : "native";
        String orient = GameActivity.orientation(ctx);
        boolean touch = GameActivity.touchOverlayEnabled(ctx);

        File rom = RomManager.findRom(ctx);
        String romStr = "missing";
        if (rom != null) {
            RomManager.Info info = RomManager.readInfo(rom);
            romStr = info.id + " rev" + info.revision;
        }
        String hd = HdPack.installed(ctx);
        String uiLang = Tools.uiLanguage(ctx);
        String gameLang = Tools.getLanguage(ctx);
        boolean hasSave = SaveManager.hasSave(ctx);

        StringBuilder h = new StringBuilder(512);
        h.append("App: ACGC-Android v").append(verName)
                .append(" (versionCode=").append(verCode)
                .append(", pkg=").append(ctx.getPackageName()).append(")\n");
        h.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" | Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(") | ABIs: ").append(abis).append('\n');
        h.append("GPU: ").append(probeGpuInfo(ctx)).append('\n');
        h.append("Video: resolution=").append(resStr)
                .append(" | orientation=").append(orient)
                .append(" | touch_overlay=").append(touch ? "on" : "off").append('\n');
        h.append("Setup: disc=").append(romStr)
                .append(" | hd_pack=").append(hd != null ? hd : "none")
                .append(" | lang=").append(uiLang).append('/').append(gameLang)
                .append(" | save=").append(hasSave ? "yes" : "no").append('\n');
        h.append("Storage: ").append(Storage.dataDir(ctx).getAbsolutePath()).append('\n');
        return h.toString();
    }

    private static File findLogFile(Context ctx, String name) {
        File f = new File(Storage.dataDir(ctx), name);
        if (f.isFile() && f.length() > 0) return f;
        File legacy = new File(ctx.getFilesDir(), name);
        if (legacy.isFile() && legacy.length() > 0) return legacy;
        return null;
    }

    private static String readTailFiltered(File file, int maxBytes, boolean collapseNeos) {
        String raw;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - maxBytes);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            raw = new String(buf, StandardCharsets.UTF_8);
            if (start > 0) {
                int nl = raw.indexOf('\n');
                if (nl >= 0 && nl + 1 < raw.length()) raw = raw.substring(nl + 1);
                raw = "[... earlier " + (start >> 10) + " KB omitted ...]\n" + raw;
            }
        } catch (IOException e) {
            return "(read failed: " + e.getMessage() + ")\n";
        }
        if (!collapseNeos) {
            return raw.endsWith("\n") ? raw : raw + "\n";
        }
        StringBuilder out = new StringBuilder(raw.length());
        int skippedNeos = 0;
        String lastNeos = null;
        for (String line : raw.split("\n")) {
            if (line.startsWith("[NEOS_OUT] ")) {
                skippedNeos++;
                lastNeos = line;
                continue;
            }
            if (skippedNeos > 0) {
                if (skippedNeos > 1) {
                    out.append("[... ").append(skippedNeos - 1).append(" NEOS_OUT heartbeats collapsed ...]\n");
                }
                out.append(lastNeos).append('\n');
                skippedNeos = 0;
                lastNeos = null;
            }
            out.append(line).append('\n');
        }
        if (skippedNeos > 0) {
            if (skippedNeos > 1) {
                out.append("[... ").append(skippedNeos - 1).append(" NEOS_OUT heartbeats collapsed ...]\n");
            }
            out.append(lastNeos).append('\n');
        }
        return out.toString();
    }

    private static String readLogcat(Context ctx) {
        String pkg = ctx.getPackageName();
        String pidToken = "(" + Process.myPid() + ")";
        StringBuilder out = new StringBuilder(4096);
        ProcessBuilder pb = new ProcessBuilder("logcat", "-d", "-v", "time", "-t", "500");
        pb.redirectErrorStream(true);
        java.lang.Process proc = null;
        try {
            proc = pb.start();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int kept = 0;
                while ((line = br.readLine()) != null) {
                    if (isRelevantLogcatLine(line, pkg, pidToken)) {
                        out.append(line).append('\n');
                        kept++;
                    }
                }
                if (kept == 0) out.append("(no matching app logcat entries)\n");
            }
            proc.waitFor();
        } catch (Exception e) {
            out.append("(logcat unavailable: ").append(e.getMessage()).append(")\n");
        } finally {
            if (proc != null) proc.destroy();
        }
        return out.toString();
    }

    private static boolean isRelevantLogcatLine(String line, String pkg, String pidToken) {
        return line.contains(pkg)
                || line.contains(pidToken)
                || line.contains("SDL")
                || line.contains("AnimalCrossing")
                || line.contains("AC/Android")
                || line.contains("AndroidRuntime")
                || line.contains("Fatal signal")
                || line.contains("F/DEBUG")
                || line.contains("F/libc")
                || line.contains("Storage")
                || line.contains("HdPack");
    }

    private static String probeGpuInfo(Context ctx) {
        if (cachedGpu != null) return cachedGpu;
        String fallback = "OpenGL ES";
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ConfigurationInfo ci = am.getDeviceConfigurationInfo();
                if (ci != null) fallback = "OpenGL ES " + ci.getGlEsVersion();
            }
        } catch (Exception ignored) {
        }

        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        EGLContext eglCtx = EGL14.EGL_NO_CONTEXT;
        EGLSurface surf = EGL14.EGL_NO_SURFACE;
        try {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (dpy == EGL14.EGL_NO_DISPLAY) return cachedGpu = fallback;
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return cachedGpu = fallback;

            int[] cfgAttr = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE
            };
            EGLConfig[] cfgs = new EGLConfig[1];
            int[] nCfg = new int[1];
            if (!EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, nCfg, 0) || nCfg[0] == 0) {
                return cachedGpu = fallback;
            }
            int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE};
            eglCtx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
            if (eglCtx == EGL14.EGL_NO_CONTEXT) {
                ctxAttr[1] = 2;
                eglCtx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
            }
            if (eglCtx == EGL14.EGL_NO_CONTEXT) return cachedGpu = fallback;

            int[] surfAttr = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
            surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], surfAttr, 0);
            if (surf == EGL14.EGL_NO_SURFACE) return cachedGpu = fallback;

            if (EGL14.eglMakeCurrent(dpy, surf, surf, eglCtx)) {
                String renderer = GLES20.glGetString(GLES20.GL_RENDERER);
                String vendor = GLES20.glGetString(GLES20.GL_VENDOR);
                String glVer = GLES20.glGetString(GLES20.GL_VERSION);
                if (renderer != null && !renderer.isEmpty()) {
                    cachedGpu = renderer
                            + (vendor != null && !vendor.isEmpty() ? " (" + vendor + ")" : "")
                            + (glVer != null && !glVer.isEmpty() ? " | " + glVer : "");
                    return cachedGpu;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                if (dpy != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                    if (eglCtx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, eglCtx);
                    EGL14.eglTerminate(dpy);
                }
            } catch (Throwable ignored) {
            }
        }
        return cachedGpu = fallback;
    }
}
