package android.app;

import android.content.Intent;

// Compile-time copy of the framework's hidden android.app.IActivityController (same method order
// as AOSP). The shell process loads classes parent-first, so at runtime GeminiVeto's controller
// extends the framework's own Stub; this copy only lets it compile. Do not use it in the app process.
interface IActivityController {
    boolean activityStarting(in Intent intent, String pkg);
    boolean activityResuming(String pkg);
    boolean appCrashed(String processName, int pid, String shortMsg, String longMsg, long timeMillis, String stackTrace);
    int appEarlyNotResponding(String processName, int pid, String annotation);
    int appNotResponding(String processName, int pid, String processStats);
    int systemNotResponding(String msg);
}
