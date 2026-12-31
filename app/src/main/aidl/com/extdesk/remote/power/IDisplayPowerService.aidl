package com.extdesk.remote.power;

import android.os.ParcelFileDescriptor;

interface IDisplayPowerService {
    /** Queries physical display IDs discovered via DisplayControl / SurfaceControl. */
    String queryPhysicalDisplays() = 1;

    /**
     * Sets internal built-in display power mode.
     * @param powerOn true -> POWER_MODE_NORMAL (2), false -> POWER_MODE_OFF (0)
     * @return "OK:<details>" on success or "ERR:<reason>" on failure.
     */
    String setInternalDisplayPower(boolean powerOn) = 2;

    /** Runs the native evdev helper with --list under the Shizuku (shell) identity. */
    String listInputDevices(String helperBinaryPath) = 3;

    /**
     * Starts an exclusive EVIOCGRAB on the given /dev/input/eventX nodes under the Shizuku
     * (shell) identity. Returns the read end of a pipe streaming the helper's event lines.
     */
    ParcelFileDescriptor startInputGrab(String helperBinaryPath, in String[] eventPaths) = 4;

    /** Stops the active grab and releases EVIOCGRAB. */
    void stopInputGrab() = 5;

    /**
     * Probes /dev/hidraw* and Logitech BLE HID++ 2.0 GATT (including privileged 0x1812)
     * under the Shizuku (com.android.shell) identity.
     * @param macAddress Optional BLE MAC address discovered by the app process (may be empty).
     * @param targetHostIndex -1 for read-only probe, or 0..2 to trigger Easy-Switch Ch1..Ch3.
     */
    String probeLogitechBleHidpp(String macAddress, int targetHostIndex) = 6;

    /**
     * Silently installs an APK streamed via ParcelFileDescriptor using `pm install -r -d`
     * under the Shizuku (shell) identity, bypassing OEM password prompts and relaunching the app.
     */
    String installApkFromFd(in ParcelFileDescriptor apkFd, long expectedBytes) = 7;

    /** Destroys the UserService cleanly (Shizuku reserved transaction code). */
    void destroy() = 16777114;
}
