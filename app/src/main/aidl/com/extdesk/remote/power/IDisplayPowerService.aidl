package com.extdesk.remote.power;

interface IDisplayPowerService {
    /**
     * Queries physical display IDs discovered via DisplayControl / SurfaceControl.
     * Returns formatted diagnostic info string.
     */
    String queryPhysicalDisplays() = 1;

    /**
     * Sets internal built-in display power mode.
     * @param powerOn true -> POWER_MODE_NORMAL (2), false -> POWER_MODE_OFF (0)
     * @return "OK:<details>" on success or "ERR:<reason>" on failure.
     */
    String setInternalDisplayPower(boolean powerOn) = 2;

    /**
     * Destroys the UserService cleanly (Shizuku reserved transaction code).
     */
    void destroy() = 16777114;
}
