package ai.sol.next.bg;

import android.os.Bundle;
import android.os.IBinder;
import android.view.Surface;
import ai.sol.next.bg.ISolInputGuard;

interface ISolBgShell {
    int createDisplay(in Surface surface, int width, int height, int dpi);
    void destroyDisplay(int displayId);
    boolean startAppOnDisplay(int displayId, String packageName);
    boolean startComponentOnDisplay(int displayId, String component);
    boolean startUriOnDisplay(int displayId, String action, String uri);
    boolean startIntentOnDisplay(int displayId, String action, String uri, in Bundle extras);
    boolean injectTap(int displayId, int x, int y);
    boolean injectStroke(int displayId, in int[] xs, in int[] ys, in long[] times);
    boolean injectKey(int displayId, int keyCode);
    boolean injectText(int displayId, String text);
    String dumpUiXml(int displayId);
    String topPackageOnDisplay(int displayId);
    boolean moveTopTaskToDefaultDisplay(int displayId);
    boolean ping();
    int[] identity();
    void destroyAll();
    String runShellCommand(String command);
    boolean replaceDisplaySurface(int displayId, in Surface surface);
    Bundle probeCallAudio(int mode);
    Bundle openCallAudio(int mode, IBinder owner);
    void stopCallAudio(IBinder owner);
    boolean flushCallAudio(IBinder owner);
    Bundle callAudioStats(IBinder owner);
    int getDisplayRotation(int displayId);
    String dumpUiTreeTsv(int displayId, int width, int height);
    boolean isUiAutomationReady();
    int[] getDefaultDisplaySpec();
    int performNodeAction(int displayId, String query, int actionType, String textArg);
    boolean injectPinch(int displayId, int cx, int cy, int startHalfSpanPx, int endHalfSpanPx, long durationMs);
    boolean injectMultiTouch(int displayId, in int[] tracksFlat, long totalDurationMs);
    boolean clearFocusedText(int displayId);
    boolean startLiveTouch(int displayId, int joyAnchorX, int joyAnchorY, int aimMinX, int aimMaxX, int aimMinY, int aimMaxY);
    boolean updateLiveTouch(
        int displayId,
        boolean joyDown,
        int joyTargetX,
        int joyTargetY,
        boolean aimDown,
        float aimVxPxPerSec,
        float aimVyPxPerSec,
        boolean fireHold,
        int fireBtnX,
        int fireBtnY,
        int pulseTapX,
        int pulseTapY
    );
    void stopLiveTouch(int displayId);
    oneway void commitTouchFrame(
        int displayId,
        int activeMask,
        int p0x,
        int p0y,
        int p1x,
        int p1y,
        int p2x,
        int p2y
    );
    void releaseTouchFrame(int displayId);
    // Post-action evidence for a focused, non-password editor on this display.
    @nullable String readFocusedInputText(int displayId);
    // Sub-pixel 5-pointer real-time multi-touch frame with monotonic seq guard
    // (states: 0=DOWN/POINTER_DOWN, 1=MOVE, 2=UP/POINTER_UP, 3=CANCEL).
    oneway void commitMultiTouchFrame(
        int displayId,
        in int[] pointerIds,
        in float[] xs,
        in float[] ys,
        in int[] states,
        int count,
        long seq
    );
    // Appended to preserve the transaction numbers of all existing display operations.
    int createCalibrationDisplay(in Surface surface, int width, int height, int dpi);
    // Append only. A missing method on an older helper retains the existing wake policy.
    boolean setDisplayAwakeDemand(int displayId, boolean required);
    // Append only. The caller must probe support without submitting a gesture.
    boolean injectGuardedMultiTouch(int displayId, in int[] tracksFlat, ISolInputGuard guard);
    // Append only. A counted task must not accept a cached tree from an older helper.
    String dumpFreshUiTreeTsv(int displayId, int width, int height);
}
