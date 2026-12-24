package com.snapswitch;

import android.hardware.HardwareBuffer;
import com.snapswitch.RecentTaskInfo;

interface ISwitcherService {
    // Shizuku UserService standard destroy transaction code
    void destroy() = 16777114;

    List<RecentTaskInfo> getRecentTasks(int maxCount) = 1;

    boolean switchToApp(
        int taskId,
        String componentName,
        String packageName,
        boolean zeroAnim,
        int restoreDelayMs
    ) = 2;

    String getDiagnostics() = 3;

    oneway void prepareZeroAnim(int maxHoldMs) = 4;

    oneway void cancelZeroAnim() = 5;

    byte[] getTaskThumbnail(int taskId, int maxWidth, int maxHeight) = 6;

    boolean removeTask(int taskId, String packageName) = 7;

    HardwareBuffer getTaskSnapshotBuffer(int taskId) = 8;

    boolean ensureAccessibilityAndPersistence(
        String packageName,
        String serviceComponent,
        boolean enableOrRestart
    ) = 9;
}
