package com.xaxaxax.moonclicker;

import android.view.MotionEvent;
import android.view.KeyEvent;
import com.xaxaxax.moonclicker.MoonClickerAppTask;
import com.xaxaxax.moonclicker.MoonClickerDisplayInfo;

interface IMoonClickerService {
    boolean setOverlayAllowed(String packageName) = 1;
    boolean grantRuntimePermission(String packageName, String permissionName) = 2;
    // VirtualDisplay 管理
    /**
     * Bit in createVirtualDisplay's flags: create the display through a VirtualDevice
     * (issue #124, API 33+), so it gets its own display group and stays unlocked. Falls back
     * to a plain virtual display when that fails or below API 33.
     */
    const int FLAG_VIRTUAL_DEVICE = 0x40000000;
    int createVirtualDisplay(String name, int width, int height, int densityDpi, int flags) = 101;
    /**
     * Creates the companion association FLAG_VIRTUAL_DEVICE needs, unless one exists. It stays
     * until removeVirtualDeviceAssociations. Returns false below API 33 or when it could not be
     * created.
     */
    boolean ensureVirtualDeviceAssociation() = 115;
    /** Destroys the displays created through a VirtualDevice, then removes the associations. */
    void removeVirtualDeviceAssociations() = 116;
    /**
     * Attaches a consumer surface to the display's frames (a DisplaySink), owned by [token].
     * While attached, a display owning its display group is kept from idling off. The sink is
     * released on detachDisplaySink(token), when the display is resized or destroyed, or when
     * [token] dies. Returns false if [token] is already attached or the display has no frames.
     */
    boolean attachDisplaySink(int displayId, in Surface surface, IBinder token) = 102;
    /** Returns false if [token] is not attached (never was, already detached, or dropped). */
    boolean detachDisplaySink(IBinder token) = 103;
    boolean destroyVirtualDisplay(int displayId) = 104;

    int[] getVirtualDisplays() = 105;

    boolean acquireDisplayMirror(int displayId) = 109;
    boolean releaseDisplayMirror(int displayId) = 110;
    boolean isDisplayMirrorActive(int displayId) = 111;

    /**
     * Resizes an existing virtual display in place — same displayId, new dimensions.
     *
     * Rebuilds the native GLES distributor at the new size and swaps it in via
     * VirtualDisplay.resize()/setSurface() rather than destroying and recreating the whole
     * VirtualDisplay: callers that only know the displayId (e.g. an already-running script)
     * keep working across the resize. Any sink already attached via attachDisplaySink is
     * dropped with the old distributor and is NOT carried over — its token no longer refers to
     * anything, and the caller must attach again. Returns false (and leaves the display as it
     * was) if resize fails at any step.
     */
    boolean resizeVirtualDisplay(int displayId, int width, int height, int densityDpi) = 112;

    /**
     * Turns off the display group owned by this virtual display (DPMS sleep), without
     * destroying it — the reverse of the implicit wake done on every entry point that
     * operates the display (injected input, launchInDisplay) and of the wake lock held while
     * a sink is attached via attachDisplaySink. Only affects displays this service
     * created that own their display group; returns false otherwise.
     */
    boolean sleepVirtualDisplay(int displayId) = 113;

    /**
     * Whether windows on [displayId] get an input method. Disabled, no IME is bound there:
     * key events reach the focused view as typed, instead of being composed by the user's
     * IME (e.g. Zhuyin turning "rick" into Chinese). Only input sessions started afterwards
     * are affected, so call it before launching apps on the display. Enabling restores the
     * policy the display had before this service disabled it. API 31+; returns false below.
     */
    boolean setDisplayKeyboardEnabled(int displayId, boolean enabled) = 114;

    /**
     * Sets a virtual display's target frame rate (fps) for power saving.
     * Values <= 0 clear the limit and restore system default refresh rate.
     * Applies via Surface.setFrameRate on API 30+ (and persists across in-place resize).
     */
    boolean setVirtualDisplayFrameRate(int displayId, float fps) = 117;

    /**
     * Returns the configured target frame rate (fps) for [displayId]; 0f means unlimited/default.
     */
    float getVirtualDisplayFrameRate(int displayId) = 118;

    /**
     * Sets a virtual display's user rotation (Surface.ROTATION_*, 0..3).
     *
     * An app running on the display that declares its own orientation wins: WindowManager
     * ignores this value for it, and that is expected rather than a failure. Returns false
     * only when the call itself could not be made. See issue #16.
     */
    boolean setDisplayRotation(int displayId, int rotation) = 108;
    /**
     * Throws UnsupportedOperationException for a non-default display when the device lacks
     * FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS; returns false for other launch failures.
     *
     * [excludeFromRecents] adds FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS. It only applies when the
     * launch creates a new task: an app that already has a task (e.g. running on the main
     * display) keeps it, together with its recents visibility.
     */
    boolean launchInDisplay(String packageName, int displayId, boolean excludeFromRecents) = 106;
    /** 讀暖快取，見 [refreshLauncherApps] 與服務啟動時的初次查詢；不會即時重掃 PackageManager。 */
    List<String> getLauncherApps() = 107;
    /** 強制重新查一次 PackageManager 並更新快取，回傳結果同 [getLauncherApps]。手動刷新用。 */
    List<String> refreshLauncherApps() = 305;

    /**
     * 所有顯示器上有 task 的 app，每個 (package, displayId) 一筆，不保證順序。
     * 只有 service、沒有 activity 的 process 不在任何顯示器上，不列入。
     */
    MoonClickerAppTask[] getAppTasks() = 306;

    /**
     * 以 appops 靜音單一 package（PLAY_AUDIO deny、TAKE_AUDIO_FOCUS ignore），與顯示器無關。
     * 靜音前的 mode 由服務持有並持久化：muted = false 時還原，服務停止時全部還原，
     * 服務異常結束則在下次啟動時還原。package 未安裝或 appops 呼叫失敗時回 false。
     */
    boolean setAppMuted(String packageName, boolean muted) = 307;

    /**
     * [displayId] 上的視窗與 accessibility 節點樹，JSON 陣列，最上層的視窗在前；欄位見
     * docs/lua-api.md 的 `ui`。以 shell 的 UiAutomation 取得，系統同時只允許一個：已有
     * instrumentation 或 uiautomator 在用時拋 IllegalStateException。API 30 以下拋
     * UnsupportedOperationException。
     */
    String getViewTree(int displayId) = 308;

    /**
     * points: flattened [x1, y1, x2, y2, ...]
     */
    oneway void multiTouchSwipe(int pointerId, int displayId, in int[] points, long duration, boolean keep) = 201;

    boolean injectMotionEvent(in MotionEvent event, int displayId) = 298;
    boolean injectKeyEvent(in KeyEvent event, int displayId) = 299;

    /** Returns [width, height] in **logical** space — Display.getRealSize(), rotation applied. */
    int[] getDisplaySize(int displayId) = 301;

    /**
     * Returns [width, height] of the frames the display's distributor currently outputs —
     * the size every frame consumer (AImageReader, mirror, H.264) must open its buffer at.
     *
     * For a virtual display this service created, the distributor cancels the display's own
     * rotation (ADR-0017), so this is the creation size with width and height swapped while
     * the display is at 90/270. Both values are read here in one process, never reconstructed
     * by the caller from two reads. It therefore changes when the display rotates; callers
     * read it once when they start. For display 0 without a mirror it is the panel's natural
     * size. Any other display id returns [0, 0].
     *
     * The rotation-invariant creation size is MoonClickerDisplayInfo.surfaceWidth/Height;
     * the WindowManager (logical) size is getDisplaySize.
     */
    int[] getDisplaySurfaceSize(int displayId) = 302;

    MoonClickerDisplayInfo getDisplayInfo(int displayId) = 303;
    MoonClickerDisplayInfo[] getDisplayInfos() = 304;

    String debug(String input) = 1001;
    void destroy() = 16777114;
}
