package com.github.catvod.crawler;

import android.util.Log;

/** spider.jar 里通过静态方法打日志，转发到 logcat 便于真机排错。 */
public final class SpiderDebug {

    private static final String TAG = "SpiderDebug";

    public static void log(String msg) {
        Log.d(TAG, msg);
    }

    public static void log(Throwable throwable) {
        Log.e(TAG, "spider error", throwable);
    }

    private SpiderDebug() {
    }
}
