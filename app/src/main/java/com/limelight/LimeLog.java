package com.limelight;

import com.extdesk.remote.diag.DiagLogger;

/**
 * Bridges Moonlight core logging directly into ExtDesk's in-app diagnostic log viewer.
 */
public final class LimeLog {
    private static final String TAG = "Moonlight";

    public static void info(String msg) {
        if (msg != null) DiagLogger.INSTANCE.i(TAG, msg);
    }

    public static void warning(String msg) {
        if (msg != null) DiagLogger.INSTANCE.w(TAG, msg);
    }

    public static void severe(String msg) {
        if (msg != null) DiagLogger.INSTANCE.e(TAG, msg, null);
    }
}
