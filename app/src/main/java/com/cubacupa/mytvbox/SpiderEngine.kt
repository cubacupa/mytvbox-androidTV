package com.cubacupa.mytvbox

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Method
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Spider ABI 宿主内核。
 *
 * spider.jar 自带所有 csp_Xxx 实现、Init、bean、FishNative（加壳 so 解密），
 * 但 catvod-api（crawler.Spider/SpiderDebug）是 compileOnly 不打包——由宿主 App
 * 提供同名同签名的精简类（见 com.github.catvod.crawler 包）。经 dexdump 全量核对，
 * jar 内子类只用到基类的无参构造 + init(Context,String)，无字段访问。
 *
 * 宿主流程：下载 jar + md5 → DexClassLoader → Init.init(context) →
 * 反射实例化 csp_Xxx → 调 home/category/detail/search/player。
 */
object SpiderEngine {

    private const val TAG = "SpiderEngine"
    private const val JAR_NAME = "spider.jar"

    /** 调试用：把 spider 原始返回落到 cacheDir/dbg，便于 adb run-as 拉取比对 */
    @Volatile
    var debugDir: File? = null

    private fun dump(name: String, json: String) {
        val d = debugDir ?: return
        try {
            d.mkdirs()
            // 详情 id 常常是 /index.php/vod/detail/id/1827.html 这种带斜杠的，直接拼会写失败
            val safe = name.replace(Regex("[^A-Za-z0-9_.-]"), "_").takeLast(80)
            File(d, "$safe.json").writeText(json)
        } catch (_: Throwable) {
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var loader: dalvik.system.DexClassLoader? = null
    @Volatile
    private var initDone = false
    /** 已成功加载过的 spider 签名 + jar md5，用来跳过重复 Init.init（它要起本地代理） */
    @Volatile
    private var loadedSignature: String? = null
    @Volatile
    private var loadedJarMd5: String? = null
    private val spiderCache = HashMap<String, Any>()

    private fun jarFile(ctx: Context) = File(ctx.cacheDir, JAR_NAME)

    /**
     * jar 缓存只有一个固定文件名，不记来源就会串台：先用了 A 接口的解析库，再换 B 接口，
     * 只要旧文件还是个合法 jar 就继续用它，于是报「Didn't find class ...XBPQ」。
     * 旁边存一份下载地址，地址变了就重下。
     */
    private fun jarSrcFile(ctx: Context) = File(ctx.cacheDir, "$JAR_NAME.src")

    private fun jarFrom(ctx: Context, url: String?): Boolean {
        if (url == null) return true
        val f = jarSrcFile(ctx)
        if (!f.isFile) return false
        return runCatching { f.readText().trim() == url }.getOrDefault(false)
    }

    /**
     * 只凭「文件存在且非空」判断 jar 可用太松：接口返回 404 网页、半截下载、旧版本残留
     * 都会被当成 jar 直接喂给 DexClassLoader，ART 解 zip 时就地崩掉，连 Java 异常都没有。
     * 这里先验 zip 魔数和 classes.dex，坏包当场作废重下。
     */
    private fun jarUsable(f: File): Boolean {
        if (!f.isFile || f.length() < 1024) return false
        return try {
            val head = ByteArray(4)
            java.io.FileInputStream(f).use { headFound ->
                if (headFound.read(head) != 4) return false
            }
            if (head[0] != 0x50.toByte() || head[1] != 0x4b.toByte()) return false
            java.util.zip.ZipFile(f).use { zip -> zip.getEntry("classes.dex") != null }
        } catch (_: Throwable) {
            false
        }
    }

    /** 下载并落盘一份 jar，失败抛异常（由调用方决定是否沿用旧缓存） */
    private fun downloadJar(
        ctx: Context,
        url: String,
        expectMd5: String?,
        dest: File = jarFile(ctx),
    ) {
        val req = Request.Builder().url(url).build()
        // 老电视的证书库验不过新证书链，宽松通道兜一次（见 NetFallback）
        NetFallback.execute(client, req, "spider").use { resp ->
            mark("下载响应 HTTP ${resp.code}")
            if (!resp.isSuccessful) throw Exception("下载失败 HTTP ${resp.code}")
            val body = resp.body ?: throw Exception("下载返回空")
            val tmp = File(ctx.cacheDir, dest.name + ".tmp")
            body.byteStream().use { input -> tmp.outputStream().use { out -> input.copyTo(out) } }
            mark("下载完成 ${tmp.length()} 字节")
            // 404 页面 / 跳转页 / 半截包都不能喂给 DexClassLoader，ART 解 zip 时会原生崩
            if (!jarUsable(tmp)) {
                tmp.delete()
                mark("下载内容不是有效 jar")
                throw Exception("接口返回的解析库不是有效 jar（可能返回了网页或 404 页面）")
            }
            if (expectMd5 != null && md5(tmp) != expectMd5) {
                tmp.delete()
                throw Exception("jar md5 校验失败，源站可能已更新")
            }
            if (!tmp.renameTo(dest)) {
                dest.delete()
                if (!tmp.renameTo(dest)) throw Exception("jar 落盘失败")
            }
            // 只有主 jar 需要记来源（同名固定文件，换接口会串台）；
            // 站点级 jar 文件名按地址哈希，本身就分得开
            if (dest.name == JAR_NAME) runCatching { jarSrcFile(ctx).writeText(url) }
            mark("jar 已就位 ${dest.length()} 字节")
        }
    }

    /** spider 字段形如 "https://...jar;md5;实际md5"，取三段 */
    /**
     * 解析 spider 三段式。第一段可能是绝对 URL，也可能是相对配置地址（如 `./jar/fan.txt`），
     * 这时按配置 URL 的目录补全。TVBox 配置里两种写法都有。
     */
    private fun parseSpider(spec: String, baseUrl: String? = null): Triple<String, String?, String?>? {
        val parts = spec.split(";").map { it.trim() }
        if (parts.isEmpty() || parts[0].isEmpty()) return null
        var url = parts[0]
        if (!url.startsWith("http")) {
            url = joinRel(baseUrl, url) ?: return null
        }
        var mode: String? = null
        var expectMd5: String? = null
        for (i in 1 until parts.size) {
            when (parts[i].lowercase()) {
                "md5" -> { mode = "md5"; if (i + 1 < parts.size) expectMd5 = parts[i + 1].lowercase() }
            }
        }
        return Triple(url, mode, expectMd5)
    }

    /**
     * 站点 ext 可能是相对配置地址的路径（`./h/6Vip.json`）。
     * 原版宿主会先按配置文件所在目录补全再传给 spider：像 XBPQ 这种类拿到相对串
     * 直接当 url 请求就 NPE（异常 message 是 null，界面上只能看到「失败：null」）。
     * 补不出来就原样给，别把绝对地址的 ext 也改坏。
     */
    private fun absExt(ext: String?): String? {
        val e = ext?.trim() ?: return null
        if (e.isEmpty()) return null
        if (!(e.startsWith("./") || e.startsWith("../") || e.startsWith("/"))) return e
        val base = appContext?.let { ConfigRepository.getConfigUrl(it) }
        return joinRel(base, e) ?: e
    }

    /**
     * 相对地址补全。这里不能用 URI.resolve：配置走镜像前缀时（如
     * `https://ghfast.top/https://raw.githubusercontent.com/.../vip2.json`），
     * resolve 会把它规范化成 `https://ghfast.top/https:/raw...`，少一个斜杠，下载必然 404。
     * 直接按目录字符串拼接并处理 ./ 与 ../。
     */
    private fun joinRel(base: String?, rel: String): String? {
        if (base.isNullOrBlank() || !base.startsWith("http")) return null
        // 配置地址可能带 query/token，先截掉再找目录
        val clean = base.substringBefore('?').substringBefore('#')
        // 以 / 开头是「相对域名根」，不是相对目录
        if (rel.startsWith("/")) {
            val s = clean.indexOf("://") + 3
            val e = clean.indexOf('/', s)
            val origin = if (e < 0) clean else clean.substring(0, e)
            return (origin + rel).takeIf { it.startsWith("http") }
        }
        val cut = clean.lastIndexOf('/')
        if (cut <= 7) return null
        val out = StringBuilder(clean.substring(0, cut + 1))
        for (seg in rel.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> {
                    if (out.length < 9) return null
                    val slash = out.lastIndexOf("/", out.length - 2)
                    if (slash < 0) return null
                    out.setLength(slash + 1)
                }
                else -> out.append(seg).append('/')
            }
        }
        if (out.isNotEmpty() && out[out.length - 1] == '/') out.setLength(out.length - 1)
        return out.toString().takeIf { it.startsWith("http") }
    }

    /** 把 spider 字段补全成绝对下载地址（含 md5 三段式也认）。拼不出来返回 null */
    fun absSpiderUrl(spec: String?, baseUrl: String?): String? =
        if (spec.isNullOrBlank()) null else parseSpider(spec, baseUrl)?.first

    private fun md5(file: File): String {
        val md = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            var n: Int
            while (input.read(buf).also { n = it } > 0) md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 加载 jar。返回是否成功。可在主线程调用，内部已切 IO。 */
    suspend fun load(ctx: Context, spiderSpec: String?, baseUrl: String? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val spec = spiderSpec.orEmpty().trim()
        // 相对 spider 地址（如 ./jar/vip.jar）按当前配置 URL 补全；调用方没传就从 prefs 读
        val cfgUrl = baseUrl?.takeIf { it.startsWith("http") } ?: ConfigRepository.getConfigUrl(ctx)
        val parsed = if (spec.isEmpty()) null else parseSpider(spec, cfgUrl)
        // 地址缺失或拼不出来也先别报错：本地已经有一份能用的 jar 时照样能起
        // （内置接口带收集站、老版本只存了相对串，都是这种）
        val jar = jarFile(ctx)
        val url: String? = parsed?.first
        val expectMd5: String? = parsed?.third
        if (url == null && !jarUsable(jar)) {
            val why = if (spec.isEmpty()) "配置里没有 spider 地址" else "解析库地址无法定位：$spec"
            return@withContext Result.failure(Exception(why))
        }
        try {
            // 同一份 jar + 同一个地址已经初始化过就直接返回，不重复起本地代理。
            // 切回点播页 / 设置页改了别的东西都会整页 reload，Init.init 每次重跑没必要。
            if (loader != null && initDone) {
                val sig = "${url ?: "local"}|$expectMd5"
                val actual = if (jar.exists() && jar.length() > 0) md5(jar) else null
                if (sig == loadedSignature && actual != null && actual == loadedJarMd5) {
                    Log.i(TAG, "jar 未变，跳过重复 Init.init")
                    return@withContext Result.success(Unit)
                }
            }
            mark("检查 jar 缓存：存在=${jar.exists()} 大小=${if (jar.exists()) jar.length() else 0}")
            var valid = jarUsable(jar) && jarFrom(ctx, url)
            mark("jar 结构校验：${if (valid) "通过" else "不通过（作废重下）"}")
            if (valid && expectMd5 != null) {
                val actual = md5(jar)
                mark("jar md5：${if (actual == expectMd5) "一致" else "不一致"}")
                valid = actual == expectMd5
            }
            if (!valid) {
                if (url == null) {
                    mark("没有可下载地址，本地 jar 也不可用")
                    return@withContext Result.failure(Exception("解析库地址无法定位：$spiderSpec"))
                }
                mark("开始下载 jar：$url")
                Log.w(TAG, "jar 不存在或校验不过，下载：$url")
                // 地址换过但新 jar 拿不下来时，本地那份结构还完整就先顶着用。
                // 升级前本来就是「有文件就用」，不能因为多了一道来源校验反而让原本能跑的接口彻底打不开。
                val got = runCatching { downloadJar(ctx, url, expectMd5) }
                if (got.isFailure) {
                    val err = got.exceptionOrNull()
                    if (jarUsable(jar)) {
                        Log.w(TAG, "jar 下载失败，沿用本地缓存：${err?.message}")
                        mark("下载失败（${err?.message}），沿用本地缓存 jar")
                    } else {
                        return@withContext Result.failure(Exception("解析库下载失败：${err?.message}"))
                    }
                }
            }

            // jar 到位了就把补全后的绝对地址记下来。内置 Default 拼装收集站时要用它，
            // 记相对串（./jar/vip.jar）的话它不知道相对谁，会直接拼不出来。
            url?.let { ConfigRepository.rememberSpiderUrl(ctx, it) }

            mark("准备 dex 缓存目录")
            val optimizedDir = File(ctx.cacheDir, "dex_opt").apply { mkdirs() }
            mark("构造 DexClassLoader")
            val cl = dalvik.system.DexClassLoader(
                jar.absolutePath,
                optimizedDir.absolutePath,
                null,
                ctx.classLoader,
            )
            loader = cl
            mark("dex 已加载")

            // Init.init(context) — jar 内自包含。
            // 它要给 Guard 站起本地代理（9995 / 9968…），偶尔时序没赶上就连不上：
            // 异常被吞掉之后这批站点整场 0 源，只能重启 App，所以隔一会儿补几次。
            mark("Init.init")
            var ok = initJar(cl, ctx)
            var wait = 1_200L
            var tryCount = 0
            while (!ok && tryCount < 2) {
                delay(wait)
                ok = initJar(cl, ctx)
                wait += 1_300L
                tryCount++
            }
            initDone = ok
            mark("Init 完成 ok=$ok")
            if (ok) {
                loadedSignature = "${url ?: "local"}|$expectMd5"
                loadedJarMd5 = md5(jar)
            }
            spiderCache.clear()
            Result.success(Unit)
        } catch (e: Throwable) {
            Log.e(TAG, "load 失败", e)
            Result.failure(e)
        }
    }

    fun isLoaded() = loader != null

    // ---------- 站点自带解析库 ----------

    /**
     * 配置里很多站自己带一份 jar（`"jar": "./jar/XYQ1.jar"` / `spider.txt;md5;…`）。
     * 这些站的类（csp_XYQHiker 之类）顶层 spider 那个 jar 里根本没有，不按站点换 jar，
     * 点进去就是「分类加载失败」，日志里是 Didn't find class。
     *
     * 同一份 jar 可能被十几个站共用，按绝对地址缓存，只加载一次。
     */
    private class SiteJar(val cl: dalvik.system.DexClassLoader, val file: File) {
        @Volatile var initOk = false
    }

    private val siteJars = java.util.concurrent.ConcurrentHashMap<String, SiteJar>()

    /** 站点 jar 的缓存文件名：按地址哈希，不同站点的 jar 不会互相覆盖 */
    private fun siteJarFile(ctx: Context, url: String): File {
        val digest = MessageDigest.getInstance("MD5").digest(url.toByteArray())
        val key = digest.take(6).joinToString("") { "%02x".format(it) }
        return File(ctx.cacheDir, "spider-$key.jar")
    }

    /** 把站点的 jar 字段补全成绝对地址；没有就返回 null（用顶层那份） */
    fun siteJarUrl(siteJar: String?): String? {
        if (siteJar.isNullOrBlank()) return null
        val base = appContext?.let { ConfigRepository.getConfigUrl(it) }
        return absSpiderUrl(siteJar, base)
    }

    /**
     * 确保站点自己的 jar 已经加载并 Init 过。没有 jar 字段的站点直接返回 true。
     * 加载失败返回 false，调用方按「这个站打不开」处理，不影响其它站。
     */
    suspend fun ensureSiteJar(siteJar: String?): Boolean = withContext(Dispatchers.IO) {
        if (siteJar.isNullOrBlank()) return@withContext true
        val ctx = appContext ?: return@withContext false
        val parsed = parseSpider(siteJar, ConfigRepository.getConfigUrl(ctx))
            ?: run {
                Log.w(TAG, "站点 jar 地址无法定位：$siteJar")
                return@withContext false
            }
        val url = parsed.first
        val expectMd5 = parsed.third
        siteJars[url]?.let { if (it.initOk) return@withContext true }
        loadLock.withLock {
            siteJars[url]?.let { if (it.initOk) return@withContext true }
            val file = siteJarFile(ctx, url)
            try {
                var usable = jarUsable(file)
                if (usable && expectMd5 != null) usable = md5(file) == expectMd5
                if (!usable) {
                    mark("下载站点 jar：$url")
                    Log.i(TAG, "站点 jar 下载：$url")
                    downloadJar(ctx, url, expectMd5, file)
                }
                val optimizedDir = File(ctx.cacheDir, "dex_opt").apply { mkdirs() }
                val cl = dalvik.system.DexClassLoader(
                    file.absolutePath,
                    optimizedDir.absolutePath,
                    null,
                    ctx.classLoader,
                )
                val holder = SiteJar(cl, file)
                // 和其它 jar 各自 Init：规则引擎类没有代理，Guard 类才有，冲突面很小
                holder.initOk = initJar(cl, ctx)
                if (!holder.initOk) {
                    mark("站点 jar Init 失败")
                    Log.w(TAG, "站点 jar Init.init 失败：$url")
                }
                siteJars[url] = holder
                holder.initOk
            } catch (e: Throwable) {
                Log.e(TAG, "站点 jar 加载失败 $url", e)
                mark("站点 jar 加载失败：${e.message}")
                false
            }
        }
    }

    /** 取站点该用的加载器：有站点 jar 用站点的，否则用顶层那份 */
    private fun loaderFor(siteJar: String?): dalvik.system.DexClassLoader {
        val url = siteJarUrl(siteJar)
        if (url != null) siteJars[url]?.let { return it.cl }
        return loader ?: error("jar 未加载")
    }

    /**
     * 首次用站点时补齐加载。
     *
     * 场景：刚在设置页换完接口就回首页点站点。接口是瞬间换好的，但 jar 要下载、
     * dex 要加载、Init.init 要起本地代理，几十秒内 `loader` 还是空——原来这时候
     * 直接抛「jar 未加载」，用户看到的是「站点打不开」，过一分钟再点又好了。
     * 这里在真正调用前等一次加载完成，把它变成「慢一点但一定能开」。
     */
    private val loadLock = Mutex()

    suspend fun ensureLoaded() {
        if (loader != null && initDone) return
        val ctx = appContext ?: return
        loadLock.withLock {
            if (loader != null && initDone) return
            val spec = ConfigRepository.getSpiderSpec(ctx).takeIf { it.isNotBlank() }
                ?: runCatching { ConfigRepository.cachedConfig(ctx)?.spider }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
            if (spec == null) {
                Log.w(TAG, "ensureLoaded：没有可用的解析库地址")
                return
            }
            Log.i(TAG, "首次调用站点，先补齐解析库：$spec")
            load(ctx, spec).onFailure { Log.w(TAG, "补齐解析库失败：${it.rootMessage()}") }
        }
    }

    /**
     * 阶段打点：只在试跑进程里装。原生崩溃拿不到任何堆栈，但「最后走到哪一步」能记下来，
     * 下次就能知道是死在加载 dex、还是死在 Init.init。
     */
    @Volatile
    var stage: ((String) -> Unit)? = null

    private fun mark(s: String) {
        runCatching { stage?.invoke(s) }
    }

    /** 调 jar 里的 Init.init，返回是否成功（Guard 系的本地代理靠它起来） */
    private fun initJar(cl: dalvik.system.DexClassLoader, ctx: Context): Boolean = try {
        val initClass = cl.loadClass("com.github.catvod.spider.Init")
        initClass.getMethod("init", Context::class.java).invoke(null, ctx.applicationContext)
        Log.i(TAG, "Init.init() 成功")
        true
    } catch (e: Throwable) {
        Log.w(TAG, "Init.init 失败: ${e.rootMessage()}")
        false
    }

    /** 没初始化成功时 Guard 系站点会全空，界面据此换个说法 */
    fun initFailed() = !initDone

    /** 用站点前补初始化，起来了就清缓存重来（调用方已持锁） */
    private fun ensureInit(cl: dalvik.system.DexClassLoader) {
        val ctx = appContext ?: return
        if (initJar(cl, ctx)) {
            initDone = true
            spiderCache.clear()
        }
    }

    @Synchronized
    private fun spider(clazzName: String, extend: String?, siteJar: String? = null): Any {
        val cl = loaderFor(siteJar)
        // 初始化没成功时，这里再补一次：站点是用的时候才真正需要代理，
        // 补起来就不用让用户重启 App
        if (!initDone && cl === loader) ensureInit(cl)
        val ext = absExt(extend)
        val key = "$clazzName|$ext|${siteJarUrl(siteJar) ?: ""}"
        spiderCache[key]?.let { return it }
        val cls = cl.loadClass("com.github.catvod.spider.$clazzName")
        val inst = cls.getDeclaredConstructor().newInstance()
        // init(Context, String)
        try {
            cls.getMethod("init", Context::class.java, String::class.java)
                .invoke(inst, appContext, ext ?: "")
        } catch (e: NoSuchMethodException) {
            cls.getMethod("init", Context::class.java).invoke(inst, appContext)
        }
        spiderCache[key] = inst
        return inst
    }

    private var appContext: Context? = null
    fun bind(ctx: Context) { appContext = ctx.applicationContext }

    /** 反射调用 spider 上返回 String 的 ABI 方法 */
    private fun call(inst: Any, name: String, vararg args: Any?): String {
        val paramTypes = args.map { it?.javaClass ?: Any::class.java }.toTypedArray()
        val m: Method = findMethod(inst.javaClass, name, args) ?: error("方法不存在: $name")
        return (m.invoke(inst, *args) as? String) ?: ""
    }

    /** 按实参值匹配方法（忽略接口/实现差异，如 List vs ArrayList） */
    private fun findMethod(cls: Class<*>, name: String, args: Array<out Any?>): Method? {
        for (m in cls.methods) {
            if (m.name != name) continue
            val ps = m.parameterTypes
            if (ps.size != args.size) continue
            var ok = true
            for (i in ps.indices) {
                val a = args[i]
                if (a == null) continue
                if (ps[i].isAssignableFrom(a.javaClass)) continue
                // 基本类型 boolean
                if (ps[i] == java.lang.Boolean.TYPE && a is Boolean) continue
                ok = false; break
            }
            if (ok) return m
        }
        return null
    }

    suspend fun home(clazz: String, extend: String?, jar: String? = null): HomeResult =
        withContext(Dispatchers.IO) {
            ensureLoaded()
            ensureSiteJar(jar)
            val inst = spider(clazz, extend, jar)
            val json = call(inst, "homeContent", true)
            dump("home_${clazz}", json)
            parseHome(json)
        }

    /**
     * 分类列表。tvbox 的 categoryContent 一页固定 20 条左右，
     * 靠 page/pagecount 翻页；filters 是二级分类（年份/地区/语言…），按字段值透传。
     */
    suspend fun categoryPage(
        clazz: String,
        tid: String,
        pg: String,
        extend: String?,
        filters: Map<String, String> = emptyMap(),
        jar: String? = null,
    ): CategoryPage = withContext(Dispatchers.IO) {
        ensureLoaded()
        ensureSiteJar(jar)
        withTimeout(25_000) {
            val inst = spider(clazz, extend, jar)
            val ext = HashMap<String, String>()
            filters.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) ext[k] = v }
            val json = call(inst, "categoryContent", tid, pg, true, ext)
            dump("cat_${clazz}_${tid}_$pg", json)
            parseCategoryPage(json)
        }
    }

    suspend fun category(
        clazz: String, tid: String, pg: String, extend: String?, jar: String? = null,
    ): List<Vod> = categoryPage(clazz, tid, pg, extend, jar = jar).videos

    /** 详情含豆瓣评分等慢请求，加超时；超时抛 TimeoutCancellationException，调用方降级用列表数据 */
    suspend fun detail(
        clazz: String, id: String, extend: String?,
        timeoutMs: Long = 12000, jar: String? = null,
    ): Vod? =
        withContext(Dispatchers.IO) {
            ensureLoaded()
            ensureSiteJar(jar)
            withTimeout(timeoutMs) {
                val inst = spider(clazz, extend, jar)
                val json = call(inst, "detailContent", listOf(id))
                dump("detail_${clazz}_$id", json)
                parseVodList(json).firstOrNull()
            }
        }

    /**
     * 详情；目录项先展开，普通项直接取详情。
     *
     * 有的站点（四盘聚合这类）列表里每一项都是 `vod_tag=folder`，id 是
     * `/movies/123/@folder` 这种路径，拿去调 detailContent 只会抛 JSONException，
     * 看着就像「这个站拿不到源」。真正的线路在目录里面。
     */
    suspend fun detailFor(
        clazz: String, ext: String?, v: Vod, timeoutMs: Long = 12_000, jar: String? = null,
    ): Vod? {
        if (v.isFolder) return folderPlayable(clazz, ext, v, jar = jar)
        return detail(clazz, v.id, ext, timeoutMs, jar)
    }

    /**
     * 把一个目录展开成可播的片子：目录里可能还是一层目录（每个网盘一个），
     * 也可能直接是片源。所有拿得到的线路合成一条返回。
     *
     * 一条都拿不到返回 null —— 调用方据此不把它列进来源列表，
     * 而不是先列出来、点进去再说一句「也拿不到播放源」。
     */
    suspend fun folderPlayable(
        clazz: String, ext: String?, folder: Vod, maxCalls: Int = 6, jar: String? = null,
    ): Vod? {
        val budget = intArrayOf(maxCalls)
        ensureLoaded()
        ensureSiteJar(jar)
        // 一个目录里可能挂几十个网盘条目，逐个问太慢；给个总时限，
        // 超时当拿不到，别把整个搜源拖死（其他站的结果也跟着一起等）
        val lines = try {
            withTimeoutOrNull(20_000) { linesUnder(clazz, ext, folder, 0, budget, jar) }
        } catch (e: Throwable) {
            null
        } ?: emptyList()
        val uniq = lines.distinctBy { it.flag to it.urls.firstOrNull() }
        Trace.i("folder", "目录「${folder.name}」展开：${lines.size} 条线路，去重后 ${uniq.size}")
        if (uniq.isEmpty()) return null
        return folder.copy(tag = "", lines = uniq)
    }

    private suspend fun linesUnder(
        clazz: String, ext: String?, v: Vod, depth: Int, budget: IntArray, jar: String? = null,
    ): List<PlayLine> {
        if (!v.isFolder) {
            if (budget[0] <= 0) return emptyList()
            budget[0]--
            val d = try { detail(clazz, v.id, ext, 12_000, jar) } catch (e: Throwable) { null } ?: return emptyList()
            // 同一部片在几个网盘里各有一份，用目录名当线路前缀，界面上才分得清
            val prefix = v.name.trim()
            return d.lines.filter { it.urls.isNotEmpty() }.map { l ->
                if (prefix.isEmpty() || l.flag.startsWith(prefix)) l else l.copy(flag = "$prefix · ${l.flag}")
            }
        }
        if (depth >= 3) return emptyList()
        // 有的站把下一层直接塞进目录 id 里（一个 JSON，键是分组名、值是子项数组），
        // 这种不用再发请求；拿 id 去问 categoryContent 反而会被当路径解析失败。
        val inline = parseInlineFolder(v.id)
        val kids = if (inline.isNotEmpty()) inline else {
            try { categoryPage(clazz, v.id, "1", ext, jar = jar).videos } catch (e: Throwable) { emptyList() }
        }
        if (kids.isEmpty()) return emptyList()
        return kids.take(8).flatMap { linesUnder(clazz, ext, it, depth + 1, budget, jar) }
    }

    /** 目录 id 是 JSON 时取出里面的子项；不是 JSON 返回空 */
    private fun parseInlineFolder(id: String): List<Vod> {
        val s = id.trim()
        if (!s.startsWith("{")) return emptyList()
        return try {
            val o = JSONObject(s)
            val out = mutableListOf<Vod>()
            for (k in o.keys()) {
                out += parseVodArray(o.optJSONArray(k))
            }
            out
        } catch (e: Throwable) {
            emptyList()
        }
    }

    suspend fun search(
        clazz: String, key: String, extend: String?,
        pg: String = "1", timeoutMs: Long = 25_000, jar: String? = null,
    ): List<Vod> = withContext(Dispatchers.IO) {
        ensureLoaded()
        ensureSiteJar(jar)
        withTimeout(timeoutMs) {
            val inst = spider(clazz, extend, jar)
            // 先按标准三参签名调；抛异常（老 jar 只有两参）或返回空列表时，
            // 再试两参——部分 Guard 站真身只认两参，三参会被当成不同入口返回空。
            var json = try {
                call(inst, "searchContent", key, false, pg)
            } catch (e: Exception) {
                ""
            }
            var list = parseVodList(json)
            if (list.isEmpty()) {
                json = try {
                    call(inst, "searchContent", key, false)
                } catch (e: Exception) {
                    ""
                }
                list = parseVodList(json)
            }
            dump("search_${clazz}_${key}", json)
            list
        }
    }

    /** 返回 {flag, url, parse} —— parse 非空时需要走解析站，调用方处理 */
    suspend fun play(
        clazz: String, flag: String, id: String, extend: String?, jar: String? = null,
    ): PlayResult =
        withContext(Dispatchers.IO) {
            ensureLoaded()
            ensureSiteJar(jar)
            withTimeout(15000) {
                val inst = spider(clazz, extend, jar)
                val json = call(inst, "playerContent", flag, id, emptyList<String>())
                dump("play_${clazz}_${flag}", json)
                parsePlay(json)
            }
        }

    // ---------- 全站搜源 ----------

    /** detail 非空表示搜的时候就顺手取到了线路，点进去不用再等 */
    data class SourceHit(val site: Site, val vod: Vod, val detail: Vod? = null)

    /** 优先尝试的站点：实测能直接出流的排前面 */
    private val PREFERRED = listOf("KanJu", "bandeng", "Rebo")

    /**
     * 当前站点给不出播放地址时（片单/豆瓣墙这类站），拿片名去其它站点搜同名资源。
     * 并发 6 路、单站 25 秒超时——Guard 站解密后经代理请求偏慢，并发抢网时
     * 原来的 12 秒会把立播/比特这类站cancel掉，明明有结果却搜不到。
     *
     * 搜一次很慢（全站跑完约 30 秒），结果按「片名 + 站点配置」缓存；同一部片
     * 返回再进详情直接用缓存，不再重搜。onHit 每命中一个就回调，详情页据此边搜边显示。
     */
    private val searchCache = java.util.concurrent.ConcurrentHashMap<String, List<SourceHit>>()

    suspend fun searchAll(
        cfg: TvConfig,
        name: String,
        excludeKey: String?,
        limit: Int = 12,
        onHit: ((SourceHit) -> Unit)? = null,
    ): List<SourceHit> = withContext(Dispatchers.IO) {
        val q = name.trim()
        if (q.length < 2) return@withContext emptyList()
        val cacheKey = "$q\u0000$excludeKey\u0000${cfg.sites.hashCode()}"
        searchCache[cacheKey]?.let { cached ->
            Trace.i("searchAll", "缓存命中 $q ${cached.size} 个来源")
            cached.forEach { onHit?.invoke(it) }
            return@withContext cached
        }
        val candidates = cfg.sites
            .filter { it.isSpider && it.spiderClass != null && it.searchable && it.key != excludeKey }
            .filterNot {
                it.api.contains("FishConfig") || it.api.contains("Local") ||
                    it.api.contains("PianDan") || it.api.contains("FishPs")
            }
            .sortedBy { PREFERRED.indexOf(it.key).let { i -> if (i < 0) 99 else i } }
            .take(limit)
        val sem = Semaphore(6)
        val hits = java.util.Collections.synchronizedList(mutableListOf<SourceHit>())
        coroutineScope {
            candidates.map { site ->
                async {
                    sem.withPermit {
                        try {
                            // search() 自带 25 秒超时，这里不再嵌套短超时把它提前 cancel
                            val list = search(site.spiderClass!!, q, site.ext, jar = site.jar)
                            val best = list.firstOrNull { sameTitle(it.name, q) }
                            Log.i(TAG, "searchAll ${site.key}: ${list.size} 条，同名=${best?.name ?: "-"}")
                            Trace.i("searchAll", "${site.key}: ${list.size} 条，同名=${best?.name ?: "-"}")
                            if (best != null) {
                                // 目录型站点当场展开：展开后一条线路都没有，就别摆进来源列表，
                                // 否则点一次弹一句「也拿不到播放源」，白白占一行
                                val playable = if (best.isFolder) {
                                    try {
                                        folderPlayable(site.spiderClass!!, site.ext, best, jar = site.jar)
                                    } catch (_: Throwable) {
                                        null
                                    }
                                } else {
                                    null
                                }
                                if (best.isFolder && playable == null) {
                                    Trace.i("searchAll", "${site.key}: 目录里没有可用线路，不进列表")
                                } else {
                                    val hit = SourceHit(site, best, playable)
                                    hits += hit
                                    onHit?.invoke(hit)
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
            }.awaitAll()
        }
        val result = candidates.mapNotNull { s -> hits.firstOrNull { it.site.key == s.key } }
        if (result.isNotEmpty()) searchCache[cacheKey] = result
        result
    }

    private fun sameTitle(a: String, b: String): Boolean {
        fun norm(x: String) = x.replace(Regex("[\\s·:：\\-—_（）()\\[\\]【】]"), "").lowercase()
        val x = norm(a); val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return false
        return x.contains(y) || y.contains(x)
    }

    // ---------- JSON 解析 ----------

    data class HomeResult(
        val categories: List<Category>,
        val videos: List<Vod>,
        /** tid -> 该分类的二级筛选项 */
        val filters: Map<String, List<FilterGroup>> = emptyMap(),
    )

    data class CategoryPage(
        val videos: List<Vod> = emptyList(),
        val page: Int = 1,
        val pageCount: Int = 1,
        val total: Int = 0,
        /**
         * 插件没给 pagecount/total，只有一页 list（网盘分享站这类签名固定的爬虫都是）。
         * 这种站点每页固定几十条，页码靠 /page/N.html 一直排到翻空为止，
         * 所以「第 1 页」不代表就这么多，别拿 pageCount=1 把翻页掐死。
         */
        val openEnded: Boolean = false,
        /** 站点自己的失败文案，如「KanJu分类加载失败」 */
        val msg: String = "",
    )

    private fun parseHome(json: String): HomeResult {
        if (json.isBlank()) return HomeResult(emptyList(), emptyList())
        return try {
            val o = JSONObject(json)
            val cats = mutableListOf<Category>()
            o.optJSONArray("class")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val c = arr.optJSONObject(i) ?: continue
                    cats += Category(
                        c.optString("type_id"),
                        c.optString("type_name").ifBlank { c.optString("name") },
                    )
                }
            }
            HomeResult(cats, parseVodArray(o.optJSONArray("list")), parseFilters(o.optJSONObject("filters")))
        } catch (e: Throwable) {
            Log.w(TAG, "parseHome 失败: ${e.rootMessage()}")
            HomeResult(emptyList(), emptyList())
        }
    }

    /** filters: {"movie":[{"key":"year","name":"年份","value":[{"n":"全部","v":""}...]}]} */
    private fun parseFilters(fo: JSONObject?): Map<String, List<FilterGroup>> {
        if (fo == null) return emptyMap()
        val out = mutableMapOf<String, List<FilterGroup>>()
        for (tid in fo.keys()) {
            val arr = fo.optJSONArray(tid) ?: continue
            val groups = mutableListOf<FilterGroup>()
            for (i in 0 until arr.length()) {
                val g = arr.optJSONObject(i) ?: continue
                val opts = mutableListOf<FilterOption>()
                g.optJSONArray("value")?.let { va ->
                    for (j in 0 until va.length()) {
                        val op = va.optJSONObject(j) ?: continue
                        opts += FilterOption(op.optString("n"), op.optString("v"))
                    }
                }
                if (opts.isEmpty()) continue
                groups += FilterGroup(
                    g.optString("key"),
                    g.optString("name").ifBlank { g.optString("key") },
                    opts,
                )
            }
            if (groups.isNotEmpty()) out[tid] = groups
        }
        return out
    }

    private fun parseCategoryPage(json: String): CategoryPage {
        if (json.isBlank()) return CategoryPage()
        return try {
            val o = JSONObject(json)
            val videos = parseVodArray(o.optJSONArray("list"))
            // jar 公共构建类 h.m() 在拿不到总数时塞 Int.MAX_VALUE 当占位符，别当真数显示
            val rawTotal = o.optInt("total", 0)
            CategoryPage(
                videos = videos,
                page = o.optInt("page", 1).coerceAtLeast(1),
                pageCount = o.optInt("pagecount", 1).coerceAtLeast(1),
                total = if (rawTotal == Int.MAX_VALUE) 0 else rawTotal,
                openEnded = videos.isNotEmpty() && !o.has("pagecount") && !o.has("total"),
                msg = o.optString("msg"),
            )
        } catch (e: Throwable) {
            Log.w(TAG, "parseCategoryPage 失败: ${e.rootMessage()}")
            CategoryPage()
        }
    }

    private fun parseVodList(json: String): List<Vod> {
        if (json.isBlank()) return emptyList()
        return try {
            parseVodArray(JSONObject(json).optJSONArray("list"))
        } catch (e: Throwable) {
            Log.w(TAG, "parseVodList 失败: ${e.rootMessage()}")
            emptyList()
        }
    }

    /** macCMS 的 list 数组也用同一套解析（Default 内置站走这条路） */
    fun parseVodArray(arr: JSONArray?): List<Vod> {
        if (arr == null) return emptyList()
        val out = mutableListOf<Vod>()
        for (i in 0 until arr.length()) {
            val v = arr.optJSONObject(i) ?: continue
            val flag = v.optString("vod_play_from")
            val urlsRaw = v.optString("vod_play_url")
            val lines = parseLines(flag, urlsRaw)
            out += Vod(
                id = v.optString("vod_id"),
                tid = v.optString("tid"),
                name = v.optString("vod_name"),
                pic = v.optString("vod_pic"),
                remark = v.optString("vod_remarks"),
                type = v.optString("vod_type"),
                year = v.optString("vod_year"),
                director = v.optString("vod_director"),
                actor = v.optString("vod_actor"),
                descr = v.optString("vod_content"),
                doubanId = cleanDoubanId(v.optString("vod_douban_id")),
                doubanScore = cleanScore(
                    v.optString("vod_douban_score").ifBlank { v.optString("vod_score") },
                ),
                lines = lines,
                tag = v.optString("vod_tag"),
            )
        }
        return out
    }

    /** 豆瓣 id 只认纯数字，0 / 空 / 脏数据一律当没有 */
    private fun cleanDoubanId(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty() || s == "0") return ""
        return if (s.all { it.isDigit() }) s else ""
    }

    /** 站点评分：只收 0~10 之间的数，统一保留一位小数 */
    private fun cleanScore(raw: String): String {
        val d = raw.trim().toDoubleOrNull() ?: return ""
        if (d <= 0 || d > 10) return ""
        return String.format(java.util.Locale.US, "%.1f", d)
    }

    /** vod_play_from=腾讯$$$优酷 ; vod_play_url=第1集$url#第2集$url2$$$... —— 逐线路解析 */
    fun parseLines(flag: String, raw: String): List<PlayLine> {
        if (raw.isBlank()) return emptyList()
        val flags = flag.split("\u0024\u0024\u0024").map { it.trim() }
        val groups = raw.split("\u0024\u0024\u0024")
        val out = mutableListOf<PlayLine>()
        for (gi in groups.indices) {
            val g = groups[gi]
            if (g.isBlank()) continue
            val urls = mutableListOf<String>()
            val names = mutableListOf<String>()
            for (seg in g.split("#")) {
                val idx = seg.lastIndexOf('\u0024')
                val u = (if (idx >= 0) seg.substring(idx + 1) else seg).trim()
                if (u.isEmpty() || u.startsWith("msearch:")) continue
                val n = if (idx > 0) seg.substring(0, idx).trim() else ""
                urls += u
                names += n.ifEmpty { "第${urls.size}集" }
            }
            if (urls.isEmpty()) continue
            val name = flags.getOrNull(gi)?.takeIf { it.isNotBlank() } ?: "线路${out.size + 1}"
            val line = PlayLine(name, urls, names)
            // 插件挂的弹幕站入口不是片源，解析出来就丢掉，别让它进到线路列表
            if (line.isFakeLine()) {
                // 名字里常夹着不可见字符，日志里转义出来才能看出它到底写的什么
                val shown = name.map {
                    if (it.code < 0x20 || it.code == 0x200b || it.code == 0xfeff) "\\u%04x".format(it.code)
                    else it.toString()
                }.joinToString("")
                Trace.i("spider", "丢弃假线路「$shown」urls=${urls.size}")
                continue
            }
            out += line
        }
        return out
    }

    data class PlayResult(
        val url: String = "",
        val parse: String = "",
        val flag: String = "",
        val headers: Map<String, String> = emptyMap(),
        val msg: String = "",
    )

    private fun parsePlay(json: String): PlayResult {
        if (json.isBlank()) return PlayResult()
        return try {
            val o = JSONObject(json)
            PlayResult(
                url = o.optString("url"),
                parse = o.optString("parse"),
                flag = o.optString("flag"),
                headers = parseHeader(o.optString("header")),
                msg = o.optString("msg"),
            )
        } catch (e: Throwable) {
            Log.w(TAG, "parsePlay 失败: ${e.rootMessage()}")
            PlayResult()
        }
    }

    /** playerContent 的 header 是 JSON 字符串：{"User-Agent":"okhttp/4.12.0"} */
    private fun parseHeader(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return try {
            val o = if (raw.trim().startsWith("{")) JSONObject(raw) else null
            if (o == null) emptyMap()
            else o.keys().asSequence().associateWith { k -> o.optString(k) }.filterValues { it.isNotBlank() }
        } catch (e: Throwable) {
            emptyMap()
        }
    }

    private fun Throwable.rootMessage(): String {
        val sb = StringBuilder(message ?: toString())
        var t = cause
        while (t != null) { sb.append(" <- ").append(t.message ?: t.toString()); t = t.cause }
        return sb.toString()
    }
}
