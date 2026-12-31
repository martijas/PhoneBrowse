package com.ngrok;

import android.util.Log;

/**
 * Stands in for the class of the same name in ngrok-java-native, which the build leaves out.
 *
 * The original unpacks its native library to a writable temp file and loads that, which Android 17
 * refuses. Here the library is packaged as a normal app library. The native code looks up this
 * class, {@link #init} and the two Logger methods by name, so keep their signatures.
 */
class Runtime {
    private static final Logger LOGGER = new Logger();

    public static Logger getLogger() {
        return LOGGER;
    }

    public static void load() {
        System.loadLibrary("ngrok_java");
    }

    static native void init(Logger logger);

    static class Logger {
        public String getLevel() {
            return "WARN";
        }

        public void log(String level, String target, String message) {
            Log.w("ngrok", level + " [" + target + "] " + message);
        }
    }
}
