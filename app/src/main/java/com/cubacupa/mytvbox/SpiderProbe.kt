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
    const val STAGE_FILE = "spider_probe.stage"
    /** 试跑进程每 400ms 写一次时间戳。判活不看 /proc（部分定制固件对别的进程不可见，会误判成崩溃） */
    const val HEART_FILE = "spider_probe.heart"
    const val ARG_SPIDER = "spider"
    const val ARG_BASE = "base"
    const val ARG_CLASS = "sampleClass"
    const val ARG_EXT = "sampleExt"

    /** 试跑进程把结果写这里；主进程轮询这个文件（跨进程 SharedPreferences 不可靠） */
    fun resultFile(ctx: Context) = File(ctx.filesDir, RESULT_FILE)

    /** 试跑进程的 pid：只用于日志记录，判活改看心跳文件 */
    private fun pidFile(ctx: Context) = File(ctx.filesDir, PID_FILE)

    private fun heartFile(ctx: Context) = File(ctx.filesDir, HEART_FILE)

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

    /**
     * 系统侧退出记录：原生崩溃会留下 reason=原生崩溃 + 信号号。
     * 阶段打点说明「死在哪一步」，信号号说明「怎么死的」——
     * SIGILL(4) 是指令集不兼容，SIGSEGV(11) 是空指针或库被拒载，SIGABRT(6) 是壳自己 abort。
     */
    private suspend fun exitInfo(ctx: Context, since: Long): String {
        if (android.os.Build.VERSION.SDK_INT < 30) return ""
        return withContext(Dispatchers.IO) {
            runCatching {
                delay(400)   // 系统落记录有延迟，问太早会拿到空
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                val names = setOf(ctx.packageName, ctx.packageName + ":spiderprobe")
                val info = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 20)
                    .filter { it.processName in names && it.timestamp >= since - 5_000L }
                    .maxByOrNull { it.timestamp } ?: return@runCatching ""
                buildString {
                    append("系统记录：")
                        .append(if (info.processName == ctx.packageName) "主进程" else "试跑进程")
                        .append(' ').append(reasonText(info.reason))
                    if (info.status != 0) append("，信号 ").append(info.status)
                    val d = info.description
                    if (!d.isNullOrBlank()) append('\n').append(d.take(120))
                }
            }.getOrDefault("")
        }
    }

    private fun reasonText(r: Int): String = when (r) {
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
        android.app.ApplicationExitInfo.REASON_CRASH -> "Java 崩溃"
        android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足被杀"
        android.app.ApplicationExitInfo.REASON_SIGNALED -> "被信号杀死"
        android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "自行退出"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "被停止"
        else -> "reason=$r"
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
            if (r.startsWith("crash") && !everOk(ctx)) {
                Trace.i("spider", "试跑崩了一次，再试一次确认")
                r = trial(ctx, spec, baseUrl, sampleClass, sampleExt)
            }
            when {
                r.startsWith("crash") -> {
                    saveVerdict(ctx, sig, "crash")
                    // 原生崩溃拿不到 Java 堆栈，三路取证拼起来：
                    //  阶段打点 = 死在哪一步；系统退出记录 = 死法（SIGILL/SIGSEGV）；壳日志 = 它自己看到了什么
                    val stage = runCatching {
                        tailOf(File(ctx.filesDir, STAGE_FILE), 8 * 1024).takeLast(8).joinToString("\n")
                    }.getOrNull().orEmpty()
                    val log = wexTail(ctx, trialAt)
                    val exit = exitInfo(ctx, trialAt)
                    val detail = buildString {
                        append("判定：").append(r)
                        if (stage.isNotBlank()) append("\n最后阶段：").append(stage.lineSequence().last())
                        if (exit.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append(exit)
                        }
                        if (log.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append(log)
                        }
                    }.ifBlank { "（没有任何线索：崩在起进程之前）" }
                    Trace.i("spider", "试跑进程连续两次原生崩溃，标记本机不支持：$spec\n$detail")
                    runCatching {
                        File(ctx.filesDir, CRASH_FILE).writeText(
                            "time=${System.currentTimeMillis()}\nspec=$spec\n\n$detail",
                        )
                    }
                    return Result.failure(UnsupportedException(detail))
                }
                r == "ok" -> saveVerdict(ctx, sig, "ok")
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
            runCatching { heartFile(ctx).delete() }
            val bound = runCatching { ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE) }
                .getOrDefault(false)
            if (!bound) return@withContext "skip:绑定不了试跑进程"
            val t0 = System.currentTimeMillis()
            try {
                val deadline = t0 + 45_000L
                while (System.currentTimeMillis() < deadline) {
                    val txt = runCatching { f.readText().trim() }.getOrNull()
                    if (!txt.isNullOrBlank()) return@withContext txt
                    // 判活只看自己的心跳文件：不依赖 /proc/PID 是否可见。
                    // 有些定制固件把别的进程的 /proc 藏起来，旧逻辑 250ms 就误判成崩溃，
                    // 试跑进程其实还在下载 jar——这就成了「配一个站点就闪退」的假象。
                    val beat = runCatching { heartFile(ctx).readText().trim().toLong() }.getOrNull()
                    if (beat != null && System.currentTimeMillis() - beat > 5_000L) {
                        Trace.i("spider", "试跑心跳停了 ${System.currentTimeMillis() - beat}ms，判崩溃")
                        return@withContext "crash:心跳停止"
                    }
                    if (died) return@withContext "crash:服务断开"
                    // 还没写第一个心跳：给足 15s 宽限，别把开机慢误判成崩溃
                    if (beat == null && !connected && System.currentTimeMillis() - t0 > 15_000L) {
                        return@withContext "crash:服务未启动"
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
            // 心跳：主进程靠它判活，不再去 /proc 看别的进程（定制固件会藏起来，导致误判崩溃）
            val me = android.os.Process.myPid()
            val heart = File(ctx.filesDir, SpiderProbe.HEART_FILE)
            val beater = Thread {
                while (!Thread.currentThread().isInterrupted) {
                    runCatching { heart.writeText(System.currentTimeMillis().toString()) }
                    try {
                        Thread.sleep(400)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            beater.isDaemon = true
            beater.start()

            // 每走到一步追加写完整轨迹并落盘：原生崩溃时主进程读它就知道死在哪一步
            val stageFile = File(ctx.filesDir, SpiderProbe.STAGE_FILE)
            if (stageFile.length() > 16_000L) runCatching { stageFile.delete() }
            fun logStage(s: String) {
                runCatching {
                    java.io.FileOutputStream(stageFile, true).use { out ->
                        out.write("${System.currentTimeMillis()} p$me $s\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                }
            }
            logStage("=== 试跑开始 pid=$me ===")
            SpiderEngine.stage = { s -> logStage(s) }
            val r = try {
                runCatching { runBlocking { SpiderEngine.load(ctx, spec, base) } }
                    .getOrElse { Result.failure(it) }
            } finally {
                SpiderEngine.stage = null
            }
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
            // 结果落盘之后再停心跳，避免主进程先看到心跳断、误判成崩溃
            beater.interrupt()
            runCatching { heart.delete() }
            // stopSelf 只停 Service，进程里一旦有 WebView / jar 起的常驻线程就不会退出，
            // 它会一直占着 WebView 数据目录锁，主进程随后创建 WebView 直接崩。
            // 结果已经落盘、心跳已停，这里直接结束进程。
            stopSelf()
            android.os.Process.killProcess(android.os.Process.myPid())
        }.apply { name = "spider-probe" }.start()
        return Binder()
    }
}
