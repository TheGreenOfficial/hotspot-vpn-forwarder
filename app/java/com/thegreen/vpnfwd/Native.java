package com.thegreen.vpnfwd;

/** JNI bridge. Every call is optional: the app works without the .so. */
final class Native {
    static final boolean AVAILABLE;

    static {
        boolean ok = false;
        try {
            System.loadLibrary("native");
            ok = true;
        } catch (Throwable t) {
            AppLog.i("native lib not loaded (" + t.getClass().getSimpleName() + ") - using Java fallbacks");
        }
        AVAILABLE = ok;
    }

    private Native() {}

    static native int bindToDevice(int fd, String dev);
    static native int uid();
    static native String info();

    static String describe() {
        if (!AVAILABLE) return "native lib: not loaded (Java fallbacks active)";
        try { return info(); } catch (Throwable t) { return "native lib: error " + t; }
    }
}
