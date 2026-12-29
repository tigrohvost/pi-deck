package dev.pideck.app.core;

import android.content.Context;
import android.content.pm.PackageManager;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;

/** Inspect once per process, on a worker. Never modify the UI thread's GL context. */
public final class DeviceProfile {
    private static volatile DeviceProfile current;
    public final String soc;
    public final String gpu;
    public final boolean vulkan;
    public final String cores;
    public final String extensions;
    final String driver;

    private DeviceProfile(String soc, String gpu, String driver, boolean vulkan, CpuProfile cpu) {
        this.soc = soc;
        this.gpu = gpu;
        this.driver = driver;
        this.vulkan = vulkan;
        this.cores = cpu.topology();
        String flags = (CpuProfile.hasI8mm() ? "i8mm " : "")
                + (CpuProfile.hasDotProd() ? "DotProd " : "") + (CpuProfile.hasFp16() ? "FP16" : "");
        this.extensions = flags.isBlank() ? "—" : flags.trim();
    }

    public static DeviceProfile current() { return current; }

    public static synchronized DeviceProfile inspect(Context context) {
        if (current == null) {
            String soc = Build.VERSION.SDK_INT >= 31 && !Build.UNKNOWN.equals(Build.SOC_MODEL)
                    ? Build.SOC_MODEL : Build.HARDWARE;
            String[] gpu = renderer();
            boolean vk = context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION);
            current = new DeviceProfile(soc, gpu[0], gpu[1], vk, CpuProfile.detect());
        }
        return current;
    }

    private static String[] renderer() {
        String[] unknown = {"—", ""};
        try {
            EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == null || EGL14.EGL_NO_DISPLAY.equals(display)
                    || !EGL14.eglInitialize(display, null, 0, null, 0)) return unknown;
            EGLContext context = EGL14.EGL_NO_CONTEXT;
            EGLSurface surface = EGL14.EGL_NO_SURFACE;
            try {
                int[] cfg = {EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE};
                EGLConfig[] configs = new EGLConfig[1];
                int[] count = new int[1];
                if (!EGL14.eglChooseConfig(display, cfg, 0, configs, 0, 1, count, 0) || count[0] == 0) return unknown;
                context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                        new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
                if (context == null || EGL14.EGL_NO_CONTEXT.equals(context)) return unknown;
                surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                        new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
                if (surface == null || EGL14.EGL_NO_SURFACE.equals(surface)
                        || !EGL14.eglMakeCurrent(display, surface, surface, context)) return unknown;
                String name = GLES20.glGetString(GLES20.GL_RENDERER);
                return name == null ? unknown : new String[]{name, GLES20.glGetString(GLES20.GL_VERSION)};
            } finally {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (surface != null && !EGL14.EGL_NO_SURFACE.equals(surface)) EGL14.eglDestroySurface(display, surface);
                if (context != null && !EGL14.EGL_NO_CONTEXT.equals(context)) EGL14.eglDestroyContext(display, context);
                EGL14.eglTerminate(display);
            }
        } catch (RuntimeException | LinkageError ignored) {
            return unknown;
        }
    }
}
