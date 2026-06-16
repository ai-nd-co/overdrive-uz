package com.overdrive.app.surveillance;

/**
 * Pure blind-spot / reverse view-selection rules.
 *
 * Kept separate from {@link GpuSurveillancePipeline} so the reverse/manual/wheel
 * state machine can be covered by plain JVM tests without requiring EGL, Android
 * services, or the BYD camera stack.
 */
public final class BlindSpotModeLogic {

    private BlindSpotModeLogic() {}

    public static boolean isSelectableManualView(int mode) {
        return mode == 1 || mode == 2 || mode == 3 || mode == 4
            || mode == 7 || mode == 8
            || mode == 9 || mode == 10 || mode == 11 || mode == 12;
    }

    public static int resolveSupportedViewMode(int mode, boolean odAvailable) {
        if (odAvailable) return mode;
        if (mode == 7) return 4;
        if (mode == 8) return 2;
        return mode;
    }

    public static boolean isLeftSideView(int mode, boolean odAvailable) {
        int resolved = resolveSupportedViewMode(mode, odAvailable);
        return resolved == 4 || resolved == 11;
    }

    public static boolean isRightSideView(int mode, boolean odAvailable) {
        int resolved = resolveSupportedViewMode(mode, odAvailable);
        return resolved == 2 || resolved == 12;
    }

    /**
     * Reverse auto mode:
     * - NaN / near-center steering -> rear
     * - strong left/right lock -> stitched rear+side (or side fallback)
     * - hysteresis band keeps the current side view until steering returns
     *   past the center threshold
     */
    public static int computeReverseAutoView(
            double steeringDeg,
            int thresholdDeg,
            int hysteresisDeg,
            int currentView,
            boolean odAvailable) {

        final int leftView = resolveSupportedViewMode(7, odAvailable);
        final int rightView = resolveSupportedViewMode(8, odAvailable);
        if (Double.isNaN(steeringDeg)) return 3;

        double abs = Math.abs(steeringDeg);
        int sideThreshold = clamp(thresholdDeg, 10, 360);
        int centerThreshold = Math.max(0, sideThreshold - clamp(hysteresisDeg, 0, sideThreshold - 1));

        if (abs < centerThreshold) return 3;
        if (abs >= sideThreshold) return steeringDeg < 0 ? leftView : rightView;
        if (currentView == leftView || currentView == rightView) return currentView;
        return 3;
    }

    public static boolean clearManualOverrideOnReverseExit(boolean manualOverride, boolean resetOnExit) {
        return manualOverride && !resetOnExit;
    }

    private static int clamp(int value, int lo, int hi) {
        return Math.max(lo, Math.min(hi, value));
    }
}
