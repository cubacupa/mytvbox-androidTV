package com.cubacupa.mytvbox

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 接口解析库（spider.jar）的试跑闸门。
 *
 * jar 里是加壳的原生库，初始化时一旦原生层崩掉，Java 的 try/catch 拦不住，整个进程直接没，
 * 用户看到的就是「一配接口就闪退」，而且没有任何提示、也拿不到日志。
 *
 * 所以真正在主进程加载之前，先在独立进程（:spiderprobe）里试跑一遍：
 *  - 试跑成功   → 记下判词，主进程照常加载；
 *  - 试跑报错   → 把原因带回主进程，主进程不加载，界面显示原因并回落到不吃 jar 的站点；
 *  - 试跑把进程崩了（原生崩溃）→ 记「本机不支持」，主进程绝不加载，界面说明原因。
 *
 * 判词按 spider 地址签名缓存，换了接口会自动重新试跑；也可以在 [forget] 里手动清掉。
 */
object SpiderProbe {

    private const val PREF = "spider_probe"
    private const val KEY_VERDICT = "verdict"

    const val RESULT_FILE = "spider_probe.result"
    const val PID_FILE = "spider_probe.pid"
    const val CRASH_FILE = "spider_crash.txt"
    const val ARG_SPIDER = "spider"
    const val ARG_BASE = "base"
    const val ARG_CLASS = "sampleClass"
    const val ARG_EXT = "sampleExt"

    /** 试跑进程把结果写这里；主进程轮询这个文件（跨进程 SharedPreferences 不可靠） */
    fun resultFile(ctx: Context) = File(ctx.filesDir, RESULT_FILE)

    /** 试跑进程的 pid：进程没了但没写结果，就是崩在这个进程里 */
    private fun pidFile(ctx: Context) = File(ctx.filesDir, PID_FILE)

    /** 原生库在本机跑不起来：这是「别再去主进程加载」的硬判词 */
    class UnsupportedException(
        /** 壳自己写的日志尾部：原生崩溃没有 Java 堆栈，这几行就是唯一的死因线索 */
        val wexLog: String = "",
    ) : Exception("接口的解析库在本机崩溃了（原生库不兼容这台设备的芯片/系统），已跳过加载")

    fun forget(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY_VERDICT).apply()
    }

    /**
     * 壳自己会往 files/AiWex/logs 里写过程日志：ABI 判定、两个代理 so 的下载、本地代理起没起来。
     * 原生崩溃没有 Java 堆栈，这几行就是唯一的死因线索。
     *
     * 只取本次试跑之后改动过的文件——否则拿到的是上一次成功运行的旧日志，反而误导。
     */
    private fun wexTail(ctx: Context, since: Long, linesPerFile: Int = 3): String {
        val dir = File(ctx.filesDir, "AiWex/logs")
        if (!dir.isDirectory) return ""
        val all = runCatching {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".log") && f.lastModified() >= since - 3_000L }
        }.getOrNull().orEmpty()
        if (all.isEmpty()) return ""
        // 路径里的包名占一整行，换成省略号，剩下的位置留给真正有用的内容
        val norm = { s: String -> s.replace(ctx.packageName, "…") }
        val java = all.filter { it.name.startsWith("NewWexJava") }.maxByOrNull { it.lastModified() }
        val go = all.filterNot { it.name.startsWith("NewWexJava") }.maxByOrNull { it.lastModified() }
        val sb = StringBuilder()
        java?.let { f ->
            tailOf(f, 6 * 1024).takeLast(linesPerFile).forEach {
                sb.append("[java] ").append(norm(it).take(72)).append('\n')
            }
        }
        go?.let { f ->
            tailOf(f, 4 * 1024).takeLast(1).forEach {
                sb.append("[go]   ").append(norm(it).take(72)).append('\n')
            }
        }
        return sb.toString().trim()
    }

    /** 判词命中时不再试跑，但上次崩的死因还留在文件里，接着显示，别每次启动都变成「没有日志」 */
    private fun lastCrashLog(ctx: Context, spec: String): String = runCatching {
        val lines = File(ctx.filesDir, CRASH_FILE).readText().lines()
        val which = lines.firstOrNull { it.startsWith("spec=") }?.removePrefix("spec=")
        if (which != null && which != spec) return ""
        lines.filter { it.isNotBlank() && !it.startsWith("time=") && !it.startsWith("spec=") }
            .joinToString("\n")
    }.getOrDefault("")

    /** 从文件尾部读，不整份读进内存：低配盒子上这些日志能到几百 KB */
    private fun tailOf(f: File, maxBytes: Int): List<String> = runCatching {
        java.io.RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            val start = (len - maxBytes).coerceAtLeast(0)
            raf.seek(start)
            val buf = ByteArray((len - start).toInt())
            raf.readFully(buf)
            String(buf, Charsets.UTF_8).lines().filter { it.isNotBlank() }
        }
    }.getOrDefault(emptyList())

    private fun sigOf(spec: String, base: String?): String =
        (base.orEmpty() + "|" + spec).hashCode().toString(16)

    /** 这台机器上曾经成功跑起来过：判词说崩也不能据此封死（老用户不能被一次误判锁住） */
    private fun everOk(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean("ever_ok", false)

    private fun markEverOk(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean("ever_ok", true).apply()
    }

    private fun verdictOf(ctx: Context, sig: String): String? {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_VERDICT, null)
            ?: return null
        val i = raw.indexOf('|')
        if (i <= 0) return null
        return if (raw.substring(0, i) == sig) raw.substring(i + 1) else null
    }

    private fun saveVerdict(ctx: Context, sig: String, v: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_VERDICT, "$sig|$v").apply()
    }

    /**
     * 主进程入口：先过闸门再加载。
     * 失败时返回 Exception，message 就是给界面直接显示的原因。
     */
    suspend fun load(
        ctx: Context,
        spec: String?,
        baseUrl: String? = null,
        sampleClass: String? = null,
        sampleExt: String? = null,
        /** 手动「体检 / 重试」时忽略上次判词，重新试跑一次 */
        retry: Boolean = false,
    ): Result<Unit> {
        if (spec.isNullOrBlank()) return SpiderEngine.load(ctx, spec, baseUrl)
        val sig = sigOf(spec, baseUrl)
        if (retry) forget(ctx)
        if (verdictOf(ctx, sig) == "crash") {
            if (everOk(ctx)) {
                Trace.i("spider", "上次判词是崩溃，但本机曾成功加载过，忽略判词再试")
            } else {
                val log = lastCrashLog(ctx, spec)
                if (log.isNotBlank()) return Result.failure(UnsupportedException(log))
                // 判词是旧版本留下的（那时还不存日志快照），直接返回就永远是「没有日志」。
                // 重跑一次把死因抓下来——试跑在独立进程里，崩了也伤不到主进程。
                Trace.i("spider", "命中旧判词但没有日志快照，重跑一次采集死因")
                forget(ctx)
            }
        }
        if (verdictOf(ctx, sig) == null) {
            val trialAt = System.currentTimeMillis()
            var r = trial(ctx, spec, baseUrl, sampleClass, sampleExt)
            // 崩溃判定要连中两次才认账：一次可能是进程启动被打断，误判会把整批站点废掉
            if (r == "crash" && !everOk(ctx)) {
                Trace.i("spider", "试跑崩了一次，再试一次确认")
                r = trial(ctx, spec, baseUrl, sampleClass, sampleExt)
            }
            when (r) {
                "crash" -> {
                    saveVerdict(ctx, sig, "crash")
                    // 原生崩溃拿不到 Java 堆栈，但壳自己把过程写进了 files/AiWex/logs，
                    // 把它最后几行带出来，用户截一张图就能定位死在哪一步
                    val log = wexTail(ctx, trialAt)
                    Trace.i("spider", "试跑进程连续两次原生崩溃，标记本机不支持：$spec\n$log")
                    runCatching {
                        File(ctx.filesDir, CRASH_FILE).writeText(
                            "time=${System.currentTimeMillis()}\nspec=$spec\n\n" +
                                log.ifBlank { "（壳没有留下日志）" },
                        )
                    }
                    return Result.failure(UnsupportedException(log))
                }
                "ok" -> saveVerdict(ctx, sig, "ok")
                // 只有「崩了」才拦。超时、Java 层报错都放行：那两种在主进程里本来就有
                // 兜底逻辑（切免 jar 站点 + 显示原因），没必要在这里提前判死。
                else -> Trace.i("spider", "试跑未通过($r)，放行主进程按原逻辑加载")
            }
        }
        val loaded = SpiderEngine.load(ctx, spec, baseUrl)
        if (loaded.isSuccess) markEverOk(ctx)
        return loaded
    }

    /** 在 :spiderprobe 进程里跑一次 Init.init，返回 ok / fail:<原因> / crash / timeout */
    private suspend fun trial(
        ctx: Context,
        spec: String,
        baseUrl: String?,
        sampleClass: String?,
        sampleExt: String?,
    ): String =
        withContext(Dispatchers.IO) {
            val f = resultFile(ctx)
            runCatching { f.delete() }
            var died = false
            var connected = false
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    connected = true
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    died = true
                }
            }
            val intent = Intent(ctx, SpiderProbeService::class.java).apply {
                putExtra(ARG_SPIDER, spec)
                putExtra(ARG_BASE, baseUrl)
                putExtra(ARG_CLASS, sampleClass)
                putExtra(ARG_EXT, sampleExt)
            }
            runCatching { pidFile(ctx).delete() }
            val bound = runCatching { ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE) }
                .getOrDefault(false)
            if (!bound) return@withContext "skip:绑定不了试跑进程"
            val t0 = System.currentTimeMillis()
            try {
                val deadline = t0 + 45_000L
                while (System.currentTimeMillis() < deadline) {
                    val txt = runCatching { f.readText().trim() }.getOrNull()
                    if (!txt.isNullOrBlank()) return@withContext txt
                    if (died) return@withContext "crash"
                    // 绑定回调偶尔会漏（进程在 onServiceConnected 之前就死了），
                    // 所以再按 pid 判一次活：pid 文件在、进程没了、又没结果 = 崩了
                    val pid = runCatching { pidFile(ctx).readText().trim().toInt() }.getOrNull()
                    if (pid != null && pid > 0 && !File("/proc/$pid").exists()) {
                        runCatching { pidFile(ctx).delete() }
                        return@withContext "crash"
                    }
                    // 连进程都没起来（没连上、也没写 pid）：早于服务代码就崩了
                    if (!connected && pid == null && System.currentTimeMillis() - t0 > 15_000L) {
                        return@withContext "crash"
                    }
                    delay(250)
                }
                "timeout"
            } finally {
                runCatching { ctx.unbindService(conn) }
            }
        }
}

/**
 * 试跑进程。只做一件事：跑一遍 SpiderEngine.load，把结果写文件后自己退出。
 * 原生崩溃时这个进程直接消失，主进程通过 ServiceConnection 的断开感知到。
 */
class SpiderProbeService : Service() {

    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? {
        val spec = intent?.getStringExtra(SpiderProbe.ARG_SPIDER) ?: return Binder()
        val base = intent.getStringExtra(SpiderProbe.ARG_BASE)
        val sampleClass = intent.getStringExtra(SpiderProbe.ARG_CLASS)
        val sampleExt = intent.getStringExtra(SpiderProbe.ARG_EXT)
        if (!started.compareAndSet(false, true)) return Binder()
        Thread {
            val ctx = applicationContext
            runCatching {
                File(ctx.filesDir, SpiderProbe.PID_FILE)
                    .writeText(android.os.Process.myPid().toString())
            }
            val r = runCatching { runBlocking { SpiderEngine.load(ctx, spec, base) } }
                .getOrElse { Result.failure(it) }
            // 光 Init.init 成功不代表用站点时不崩：顺手把一个真实站点跑一遍首页。
            // 网络失败无所谓（这里只关心原生崩溃），所以异常全吞掉。
            if (r.isSuccess && !sampleClass.isNullOrBlank()) {
                runCatching {
                    runBlocking {
                        kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                            runCatching { SpiderEngine.home(sampleClass, sampleExt) }
                        }
                    }
                }
            }
            val msg = if (r.isSuccess) "ok" else {
                "fail:" + (r.exceptionOrNull()?.message ?: "初始化失败")
            }
            runCatching { SpiderProbe.resultFile(ctx).writeText(msg) }
            stopSelf()
        }.apply { name = "spider-probe" }.start()
        return Binder()
    }
}
