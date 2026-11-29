package com.cubacupa.mytvbox

import android.util.Log
import java.io.File

/** logcat 在这台盒子上被 PackageManager 刷屏冲掉，关键流程同时落一份文件 */
object Trace {
    @Volatile
    var file: File? = null

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        write(tag, msg)
    }

    fun e(tag: String, msg: String) {
        Log.e(tag, msg)
        write(tag, msg)
    }

    private fun write(tag: String, msg: String) {
        val f = file ?: return
        try {
            if (f.length() > 256 * 1024) f.writeText("")
            f.appendText("${System.currentTimeMillis() % 100000} $tag $msg\n")
        } catch (_: Throwable) {
        }
    }
}
