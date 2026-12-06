package com.cubacupa.mytvbox.magnet;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import com.frostwire.jlibtorrent.FileStorage;
import com.frostwire.jlibtorrent.Priority;
import com.frostwire.jlibtorrent.SessionManager;
import com.frostwire.jlibtorrent.SessionParams;
import com.frostwire.jlibtorrent.SettingsPack;
import com.frostwire.jlibtorrent.AlertListener;
import com.frostwire.jlibtorrent.TorrentFlags;
import com.frostwire.jlibtorrent.TorrentHandle;
import com.frostwire.jlibtorrent.TorrentInfo;
import com.frostwire.jlibtorrent.TorrentStatus;
import com.frostwire.jlibtorrent.alerts.AddTorrentAlert;
import com.frostwire.jlibtorrent.alerts.DhtBootstrapAlert;
import com.frostwire.jlibtorrent.alerts.Alert;
import com.frostwire.jlibtorrent.alerts.AlertType;
import com.frostwire.jlibtorrent.alerts.MetadataReceivedAlert;
import com.frostwire.jlibtorrent.alerts.PeerConnectAlert;
import com.frostwire.jlibtorrent.alerts.PeerDisconnectedAlert;
import com.frostwire.jlibtorrent.alerts.PeerErrorAlert;
import com.frostwire.jlibtorrent.alerts.TorrentErrorAlert;
import com.frostwire.jlibtorrent.alerts.TrackerErrorAlert;
import com.frostwire.jlibtorrent.alerts.TrackerReplyAlert;
import com.frostwire.jlibtorrent.swig.settings_pack;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一个可取消的磁力播放会话：等文件列表 → 只下选中的视频 → 本地 HTTP 边下边吐。
 *
 * <p>HTTP 侧只发送已经校验过的分片，绝不把未校验的数据交给播放器；读不到分片时
 * 在发响应头之前等一等，等不到就回 503，让播放器重试而不是拿到一个空视频。
 */
public final class MagnetStream implements Closeable {

    public interface Listener {
        void progress(String message);

        void ready(String url, String mime, String name);

        void error(String message);
    }

    private static final String TAG = "MagnetStream";

    static final long METADATA_TIMEOUT_MS = 180000L;
    // 已经连上人、但元数据迟迟不来时的上限（磁力索引站的冷种子可能要几分钟）
    static final long METADATA_MAX_MS = 300000L;
    static final long PIECE_TIMEOUT_MS = 45000L;
    // 首片要多等：冷种子前 20 秒常常连不上人，45 秒就放弃太早
    static final long INITIAL_TIMEOUT_MS = 90000L;
    // 首段总时长上限：避免「别的分片在涨、首片永远不到」时无限等下去
    static final long INITIAL_TOTAL_LIMIT_MS = 150000L;
    static final int MAX_FILES = 2000;
    static final int READ_BUFFER = 64 * 1024;
    static final long INITIAL_BUFFER = 512 * 1024;

    final Listener listener;
    final Handler main;
    final File directory;
    final AtomicBoolean closed = new AtomicBoolean();
    final AtomicBoolean errorSent = new AtomicBoolean();
    final ExecutorService control = Executors.newSingleThreadExecutor(daemon("magnet-control"));
    final ThreadPoolExecutor clients =
            new ThreadPoolExecutor(
                    0,
                    6,
                    20,
                    TimeUnit.SECONDS,
                    new SynchronousQueue<Runnable>(),
                    daemon("magnet-http"));
    final Set<Socket> sockets = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    final CountDownLatch added = new CountDownLatch(1);
    final CountDownLatch metadata = new CountDownLatch(1);
    final String token = UUID.randomUUID().toString();

    volatile SessionManager session;
    volatile TorrentHandle handle;
    volatile TorrentInfo info;
    volatile ServerSocket server;
    volatile int fileIndex = -1;
    volatile String fileName;
    volatile String fileMime;
    volatile long fileSize;
    volatile long fileOffset;
    volatile int pieceLength;
    volatile String nativeFailure;
    // 下载速度快照：界面在黑屏转圈时显示「xx MB/s」，让用户看出是在下还是在等
    volatile long rateBps;
    volatile long doneBytes;
    volatile long totalBytes;
    volatile int peerCount;
    // 连上过的最多人数：中途掉到 0 时状态行不能退回「正在找分享者」，
    // 否则用户先看到「已连上 3 个」，几秒后又变成「找不到人」，前后矛盾。
    volatile int peakPeers;
    volatile int swarmPeers;
    volatile int connectCandidates;
    final AtomicBoolean sampling = new AtomicBoolean();
    // 手机上 logcat 主缓冲区被系统日志冲得只剩几分钟，磁力排查完根本捞不到记录，
    // 这里同时写一份到 cache/dbg/magnet.log，事后可以直接读。
    final File diagFile;
    final java.util.concurrent.atomic.AtomicInteger peersOk =
            new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicInteger peersFailed =
            new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicInteger peersGone =
            new java.util.concurrent.atomic.AtomicInteger();

    private MagnetStream(Listener listener, File directory, File diagFile, Handler main)
            throws IOException {
        this.listener = listener;
        this.directory = directory.getCanonicalFile();
        this.diagFile = diagFile;
        this.main = main;
        if (!this.directory.mkdirs() && !this.directory.isDirectory()) {
            throw new IOException("无法创建磁力播放缓存");
        }
    }

    /** 同时进 logcat 和 cache/dbg/magnet.log；超过 256KB 就滚一份旧的 */
    synchronized void diag(String line) {
        android.util.Log.i(TAG, line);
        try {
            if (diagFile == null) return;
            if (diagFile.length() > 256 * 1024) {
                File old = new File(diagFile.getParentFile(), "magnet.old.log");
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                //noinspection ResultOfMethodCallIgnored
                diagFile.renameTo(old);
            }
            String stamp =
                    new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                            .format(new java.util.Date());
            try (java.io.FileWriter writer = new java.io.FileWriter(diagFile, true)) {
                writer.write(stamp + " " + line + "\n");
            }
        } catch (Throwable ignored) {
            // 诊断日志写不进去不能影响播放
        }
    }

    public static MagnetStream start(Context context, String magnet, Listener listener)
            throws IOException {
        File cache = context.getApplicationContext().getCacheDir();
        File dir = new File(cache, "magnet-streams/session-" + UUID.randomUUID());
        File diagDir = new File(cache, "dbg");
        //noinspection ResultOfMethodCallIgnored
        diagDir.mkdirs();
        MagnetStream stream =
                new MagnetStream(
                        listener, dir, new File(diagDir, "magnet.log"), new Handler(Looper.getMainLooper()));
        stream.control.execute(
                () -> {
                    if (Build.VERSION.SDK_INT < 26) {
                        stream.fail("磁力播放需要 Android 8 或更高版本");
                        return;
                    }
                    stream.begin(magnet);
                });
        return stream;
    }

    static ThreadFactory daemon(String name) {
        return task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    void dispatch(Runnable callback) {
        if (closed.get()) return;
        if (main == null) {
            if (!closed.get()) callback.run();
        } else {
            main.post(
                    () -> {
                        if (!closed.get()) callback.run();
                    });
        }
    }

    void status(String message) {
        dispatch(() -> listener.progress(message));
    }

    /**
     * 每 700ms 采一次下载速度。分片校验完才计入 totalDone，数据是一跳一跳的，
     * 所以对瞬时值做平滑；没有新数据时逐次减半，避免停了还显示旧速度。
     */
    void startSampler() {
        if (!sampling.compareAndSet(false, true)) return;
        daemon("magnet-speed")
                .newThread(
                        () -> {
                            long lastDone = -1;
                            long lastAt = System.currentTimeMillis();
                            while (!closed.get()) {
                                try {
                                    TorrentHandle h = handle;
                                    if (h != null && h.isValid()) {
                                        TorrentStatus st = h.status();
                                        long now = System.currentTimeMillis();
                                        long done = st.totalDone();
                                        long span = now - lastAt;
                                        if (lastDone >= 0 && span >= 200) {
                                            long inst =
                                                    Math.max(0, done - lastDone) * 1000 / span;
                                            rateBps =
                                                    inst == 0
                                                            ? rateBps / 2
                                                            : (rateBps <= 0
                                                                    ? inst
                                                                    : (rateBps * 2 + inst) / 3);
                                        }
                                        lastDone = done;
                                        lastAt = now;
                                        doneBytes = done;
                                        totalBytes = st.totalWanted();
                                        peerCount = st.numPeers();
                                        if (peerCount > peakPeers) peakPeers = peerCount;
                                        swarmPeers = st.listPeers();
                                        connectCandidates = st.connectCandidates();
                                    }
                                    Thread.sleep(700);
                                } catch (Throwable ignored) {
                                    // 采样失败不影响播放
                                }
                            }
                        })
                .start();
    }

    public long rateBps() {
        return closed.get() ? 0 : rateBps;
    }

    public long doneBytes() {
        return doneBytes;
    }

    public long totalBytes() {
        return totalBytes;
    }

    public int peerCount() {
        return peerCount;
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** 1.2 MB/s / 320 KB/s；还没跑起来返回空串 */
    static String rateText(long bps) {
        if (bps >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB/s", bps / 1048576.0);
        }
        if (bps >= 1024L) return String.format(Locale.US, "%d KB/s", bps / 1024);
        return "";
    }

    /** 给状态行用的「44 MB · 1.2 MB/s」 */
    String progressText() {
        StringBuilder out = new StringBuilder();
        out.append(doneBytes / (1024 * 1024)).append(" MB");
        String rate = rateText(rateBps);
        if (!rate.isEmpty()) out.append(" · ").append(rate);
        return out.toString();
    }

    /** 等元数据时的状态行：区分「没找到人」和「找到人但连不上」 */
    String swarmText() {
        if (peerCount > 0) return "已连上 " + peerCount + " 个分享者，正在获取文件列表…";
        // 连上过又掉光：实话实说在重连，不要退回「正在找分享者」
        if (peakPeers > 0) return "分享者已断开，正在重新连接…";
        if (swarmPeers > 0) return "找到 " + swarmPeers + " 个分享者，正在逐个连接…";
        return "正在磁力网络里找分享者…";
    }

    void begin(String magnet) {
        try {
            if (magnet == null
                    || !magnet.regionMatches(true, 0, "magnet:?", 0, 8)
                    || magnet.length() > 32768) {
                throw new IOException("磁力地址格式不正确");
            }
            status("正在连接磁力网络，获取影片文件列表…");
            diag(
                    "开始磁力解析："
                            + (magnet.length() > 200 ? magnet.substring(0, 200) + "…" : magnet));

            SessionParams params = new SessionParams();
            params.setPosixDiskIO();
            SettingsPack settings = params.getSettings();
            // 电视内存有限，连接数/元数据/peer 记录都收紧
            settings.connectionsLimit(200);
            settings.activeDownloads(2);
            settings.activeSeeds(2);
            settings.uploadRateLimit(128 * 1024);
            settings.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false);
            settings.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false);
            settings.setInteger(
                    settings_pack.int_types.max_metadata_size.swigValue(), 8 * 1024 * 1024);
            settings.setInteger(settings_pack.int_types.max_peerlist_size.swigValue(), 500);
            // 磁力站的种子常常一大半是死 peer：连接超时缩短、并发拉高，
            // 才能在几分钟内把 60+ 个 peer 试一遍，而不是慢慢排队。
            settings.setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 8);
            settings.setInteger(settings_pack.int_types.connection_speed.swigValue(), 60);
            settings.setInteger(settings_pack.int_types.torrent_connect_boost.swigValue(), 100);
            // 磁力播放只靠源站那一个 http tracker 时很脆：它挂了就只剩 DHT 一条路。
            // 这里把 DHT 显式打开并补几个公共引导节点，冷启动能更快找到 peer。
            settings.setBoolean(settings_pack.bool_types.enable_dht.swigValue(), true);
            settings.setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true);
            settings.setBoolean(
                    settings_pack.bool_types.announce_to_all_trackers.swigValue(), true);
            settings.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true);
            settings.setString(
                    settings_pack.string_types.dht_bootstrap_nodes.swigValue(),
                    "router.bittorrent.com:6881,dht.transmissionbt.com:6881,"
                            + "router.utorrent.com:6881,dht.aelitis.com:6881");
            params.setSettings(settings);

            session = new SessionManager(false);
            session.addListener(
                    new AlertListener() {
                        public int[] types() {
                            return new int[] {
                                AlertType.ADD_TORRENT.swig(),
                                AlertType.METADATA_RECEIVED.swig(),
                                AlertType.TORRENT_ERROR.swig(),
                                AlertType.TRACKER_REPLY.swig(),
                                AlertType.TRACKER_ERROR.swig(),
                                AlertType.DHT_BOOTSTRAP.swig(),
                                // 连 peer 的成败要看得到：磁力站一大半 peer 是死的，
                                // 分不清「没去连」还是「连了都失败」就没法定位
                                AlertType.PEER_CONNECT.swig(),
                                AlertType.PEER_ERROR.swig(),
                                // 连上又掉线最值得看：断线原因直接说明这批 peer 能不能用
                                AlertType.PEER_DISCONNECTED.swig()
                            };
                        }

                        public void alert(Alert<?> alert) {
                            try {
                                if (closed.get()) return;
                                if (alert instanceof AddTorrentAlert) {
                                    AddTorrentAlert add = (AddTorrentAlert) alert;
                                    if (add.error().value() != 0) {
                                        nativeFailure = add.error().message();
                                        added.countDown();
                                        metadata.countDown();
                                        return;
                                    }
                                    handle =
                                            session.find(
                                                    add.params().getInfoHashes().getBest());
                                    if (handle == null) {
                                        nativeFailure = "磁力句柄不可用";
                                        added.countDown();
                                        metadata.countDown();
                                        return;
                                    }
                                    // 先拿元数据，暂不下载载荷
                                    handle.unsetFlags(
                                            TorrentFlags.AUTO_MANAGED.or_(TorrentFlags.PAUSED));
                                    handle.resume();
                                    added.countDown();
                                } else if (alert instanceof MetadataReceivedAlert) {
                                    if (handle == null) {
                                        handle =
                                                session.find(
                                                        ((MetadataReceivedAlert) alert)
                                                                .handle()
                                                                .infoHash());
                                    }
                                    if (handle != null) info = handle.torrentFile();
                                    metadata.countDown();
                                } else if (alert instanceof TrackerReplyAlert) {
                                    TrackerReplyAlert reply = (TrackerReplyAlert) alert;
                                    diag(
                                            "tracker 返回 peer "
                                                    + reply.numPeers()
                                                    + " 个："
                                                    + reply.trackerUrl());
                                } else if (alert instanceof TrackerErrorAlert) {
                                    TrackerErrorAlert bad = (TrackerErrorAlert) alert;
                                    diag(
                                            "tracker 失败（连续 "
                                                    + bad.timesInRow()
                                                    + " 次）："
                                                    + bad.trackerUrl()
                                                    + " "
                                                    + bad.errorMessage());
                                } else if (alert instanceof DhtBootstrapAlert) {
                                    diag("DHT 已引导：" + alert.what());
                                } else if (alert instanceof PeerConnectAlert) {
                                    int n = peersOk.incrementAndGet();
                                    if (n <= 12) {
                                        diag("peer 连上 " + ((PeerConnectAlert) alert).endpoint());
                                    }
                                } else if (alert instanceof PeerDisconnectedAlert) {
                                    PeerDisconnectedAlert gone = (PeerDisconnectedAlert) alert;
                                    int n = peersGone.incrementAndGet();
                                    if (n <= 12) {
                                        diag(
                                                "peer 断开 "
                                                        + gone.endpoint()
                                                        + " "
                                                        + gone.error().message()
                                                        + " reason="
                                                        + gone.reason());
                                    }
                                } else if (alert instanceof PeerErrorAlert) {
                                    PeerErrorAlert bad = (PeerErrorAlert) alert;
                                    int n = peersFailed.incrementAndGet();
                                    if (n <= 12) {
                                        diag(
                                                "peer 失败 "
                                                        + bad.endpoint()
                                                        + " "
                                                        + bad.operation()
                                                        + " "
                                                        + bad.error().message());
                                    }
                                } else if (alert instanceof TorrentErrorAlert) {
                                    nativeFailure =
                                            ((TorrentErrorAlert) alert).error().message();
                                    added.countDown();
                                    metadata.countDown();
                                }
                            } catch (Throwable error) {
                                nativeFailure = error.getClass().getSimpleName();
                                added.countDown();
                                metadata.countDown();
                            }
                        }
                    });
            session.start(params);
            checkOpen();
            startSampler();

            session.download(
                    withExtraTrackers(magnet),
                    directory,
                    TorrentFlags.UPLOAD_MODE.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD));
            if (!added.await(30, TimeUnit.SECONDS)) throw new IOException("磁力任务创建超时");
            checkNative();
            // 分片轮询等 metadata：拿不到时也要能从日志看出「卡在没 peer 还是 peer 不吐元数据」
            long metaDeadline = System.currentTimeMillis() + METADATA_TIMEOUT_MS;
            long metaStart = System.currentTimeMillis();
            long lastReport = 0;
            long lastKick = 0;
            while (metadata.getCount() > 0) {
                metadata.await(3, TimeUnit.SECONDS);
                checkNative();
                checkOpen();
                long now = System.currentTimeMillis();
                // 磁力链常常一个 tracker 都没带，全靠 DHT。每 20 秒重新通告一次，
                // 比一次 announce 之后就干等有效得多。
                if (now - lastKick >= 20000) {
                    lastKick = now;
                    reannounce();
                }
                if (now - lastReport >= 5000) {
                    lastReport = now;
                    reportStatus();
                    status(swarmText());
                }
                if (now >= metaDeadline) {
                    // 已经连上人、或者已经有下载量的，说明只是慢，多给一轮时间；
                    // 一个 peer 都连不上的就别让用户干等，直接报错。
                    boolean moving = peerCount > 0 || doneBytes > 0;
                    if (moving && now - metaStart < METADATA_MAX_MS) {
                        metaDeadline = now + 30000;
                    } else {
                        break;
                    }
                }
            }
            if (metadata.getCount() > 0) {
                reportStatus();
                throw new IOException(
                        peakPeers > 0
                                ? "分享者没有提供文件列表，换一条线路试试"
                                : "找不到可用的分享者，换一条线路试试");
            }
            checkNative();
            checkOpen();
            if (info == null && handle != null) info = handle.torrentFile();
            if (info == null || !info.isValid()) throw new IOException("磁力来源没有返回有效文件列表");

            FileStorage storage = info.files();
            int count = storage.numFiles();
            if (count <= 0 || count > MAX_FILES) throw new IOException("磁力文件数量超出播放器限制");
            long largest = 0;
            for (int i = 0; i < count; i++) {
                String path = storage.filePath(i);
                checkRelativePath(path);
                if (storage.fileAbsolutePath(i)) throw new IOException("磁力文件包含不支持的路径");
                if (storage.fileFlags(i).and_(FileStorage.FLAG_SYMLINK).to_int() != 0) {
                    throw new IOException("磁力文件包含不支持的路径");
                }
                if (storage.padFileAt(i)) continue;
                long size = storage.fileSize(i);
                if (size <= 0 || !videoName(path)) continue;
                if (size > largest) {
                    largest = size;
                    fileIndex = i;
                    fileName = path;
                    fileSize = size;
                }
            }
            if (fileIndex < 0) throw new IOException("这个磁力任务里没有可播放的视频文件");

            if (fileSize > Math.max(0, directory.getUsableSpace() - 256L * 1024 * 1024)) {
                throw new IOException("缓存空间不够放这个视频");
            }
            selectPayload();
            android.util.Log.i(
                    "MagnetStream",
                    "file="
                            + fileName
                            + " size="
                            + fileSize
                            + " piece="
                            + pieceLength
                            + " offset="
                            + fileOffset);
            startServer();
            status("正在缓冲磁力视频…");
            long position = 0;
            long initial = Math.min(fileSize, INITIAL_BUFFER);
            long bufferDeadline = System.currentTimeMillis() + INITIAL_TOTAL_LIMIT_MS;
            while (position < initial) {
                if (System.currentTimeMillis() > bufferDeadline) {
                    throw new IOException("首段数据一直没到，换个线路或稍后再试");
                }
                int piece = pieceAt(position);
                // 首片要连 peer，给足时间；期间只要有下载进展 awaitPiece 不会判超时
                awaitPiece(piece, INITIAL_TIMEOUT_MS, true);
                position = Math.min(initial, (long) (piece + 1) * pieceLength - fileOffset);
            }
            checkOpen();
            String url =
                    "http://127.0.0.1:"
                            + server.getLocalPort()
                            + "/stream/"
                            + token
                            + "/"
                            + URLEncoder.encode(fileName, "UTF-8").replace("+", "%20");
            dispatch(() -> listener.ready(url, fileMime, fileName));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!closed.get()) fail("磁力播放已取消");
        } catch (Throwable error) {
            if (!closed.get()) {
                fail(
                        error instanceof IOException
                                ? error.getMessage()
                                : "磁力引擎无法启动：" + error.getClass().getSimpleName());
            }
        }
    }

    void selectPayload() throws IOException {
        FileStorage files = info.files();
        pieceLength = info.pieceLength();
        if (pieceLength <= 0 || pieceLength > 64 * 1024 * 1024) throw new IOException("磁力分片大小不受支持");
        fileOffset = files.fileOffset(fileIndex);
        fileMime = mime(fileName);
        Priority[] priorities = Priority.array(Priority.IGNORE, files.numFiles());
        priorities[fileIndex] = Priority.NORMAL;
        handle.prioritizeFiles(priorities);
        handle.unsetFlags(
                TorrentFlags.UPLOAD_MODE.or_(TorrentFlags.AUTO_MANAGED).or_(TorrentFlags.PAUSED));
        handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
        handle.resume();
        prioritize(pieceAt(0));
        // 文件尾部的 moov atom 往往决定能不能立刻开播，单独提前拉
        int last = pieceAt(fileSize - 1);
        handle.piecePriority(last, Priority.SEVEN);
        handle.setPieceDeadline(last, 1500);
    }

    int pieceAt(long filePosition) {
        return (int) ((fileOffset + filePosition) / pieceLength);
    }

    void prioritize(int first) {
        if (handle == null || info == null) return;
        int last = pieceAt(fileSize - 1);
        for (int piece = first; piece <= Math.min(last, first + 12); piece++) {
            if (!handle.havePiece(piece)) {
                handle.piecePriority(piece, Priority.SEVEN);
                handle.setPieceDeadline(piece, 1000 + (piece - first) * 150);
            }
        }
    }

    void awaitPiece(int piece, long timeout) throws IOException, InterruptedException {
        awaitPiece(piece, timeout, false);
    }

    void awaitPiece(int piece, long timeout, boolean report)
            throws IOException, InterruptedException {
        // 只看「这一片到没到」会误杀：分片可能有 8MB，首片还没校验完但下载一直在走。
        // 所以用总下载量判断，只要还在增长就不算超时。
        long idleSince = System.currentTimeMillis();
        long lastDone = -1;
        long lastLog = 0;
        long lastKick = 0;
        long lastStatus = 0;
        boolean kicked = false;
        prioritize(piece);
        while (!closed.get()) {
            checkNative();
            if (handle != null && handle.isValid() && handle.havePiece(piece)) return;
            long done = lastDone;
            try {
                done = handle.status().totalDone();
            } catch (Throwable ignored) {
                // 状态读不到就按时间判
            }
            long now = System.currentTimeMillis();
            if (done != lastDone) {
                lastDone = done;
                idleSince = now;
            }
            // 首段缓冲每 2 秒刷一次带速度的状态行，用户能看出是在下还是卡住了
            if (report && now - lastStatus >= 2000) {
                lastStatus = now;
                status("磁力缓冲 " + progressText());
            }
            if (now - lastLog >= 15000) {
                lastLog = now;
                reportStatus();
            }
            if (now - lastKick >= 5000) {
                lastKick = now;
                prioritize(piece);
            }
            // 一分钟一个字节都没有：换一批 peer 试试，海量同 hash 的 peer 未必都活着
            if (!kicked && now - idleSince >= 20000) {
                kicked = true;
                reannounce();
            }
            if (now - idleSince >= timeout) {
                throw new IOException("视频分片缓冲超时，暂时没有可用的分享者");
            }
            Thread.sleep(120);
        }
        throw new IOException("磁力播放已关闭");
    }

    void reannounce() {
        try {
            if (handle != null && handle.isValid()) {
                handle.forceReannounce();
                handle.forceDHTAnnounce();
                diag("重新通告 tracker 与 DHT（peers=" + peerCount + " swarm=" + swarmPeers + "）");
            }
        } catch (Throwable error) {
            diag("重新通告失败：" + error);
        }
    }

    void checkOpen() throws IOException {
        if (closed.get()) throw new IOException("磁力播放已关闭");
    }

    void checkNative() throws IOException {
        if (nativeFailure != null) throw new IOException("磁力任务错误：" + nativeFailure);
    }

    void startServer() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        Thread accept =
                daemon("magnet-http-accept")
                        .newThread(
                                () -> {
                                    while (!closed.get()) {
                                        try {
                                            Socket socket = server.accept();
                                            sockets.add(socket);
                                            try {
                                                clients.execute(() -> serve(socket));
                                            } catch (RejectedExecutionException full) {
                                                sockets.remove(socket);
                                                socket.close();
                                            }
                                        } catch (IOException error) {
                                            if (!closed.get()) fail("磁力本地播放服务已中断");
                                            return;
                                        }
                                    }
                                });
        accept.start();
    }

    void serve(Socket socket) {
        boolean headersSent = false;
        try {
            Socket connection = socket;
            connection.setSoTimeout(15000);
            InputStream input = connection.getInputStream();
            OutputStream output = connection.getOutputStream();
            String request = readLine(input, 4096);
            String[] fields = request.split(" ");
            if (fields.length != 3
                    || (!fields[0].equals("GET") && !fields[0].equals("HEAD"))) {
                reply(output, 405, "Method Not Allowed", "");
                return;
            }
            if (!fields[1].startsWith("/stream/" + token + "/")) {
                reply(output, 404, "Not Found", "");
                return;
            }
            Map<String, String> headers = new HashMap<>();
            int bytes = 0;
            for (; ; ) {
                String line = readLine(input, 8192);
                bytes += line.length();
                if (bytes > 32768) throw new IOException("HTTP 头过大");
                if (line.isEmpty()) break;
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(
                            line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
            }
            if (fileName == null || fileSize <= 0) {
                reply(output, 503, "Service Unavailable", "");
                return;
            }
            long[] range = parseRange(headers.get("range"), fileSize);
            if (range == null) {
                reply(
                        output,
                        416,
                        "Range Not Satisfiable",
                        "Content-Range: bytes */" + fileSize + "\r\n");
                return;
            }
            long start = range[0];
            long end = range[1];
            boolean partial = headers.containsKey("range");
            android.util.Log.i(
                    "MagnetStream",
                    fields[0] + " range=" + headers.get("range") + " -> " + start + "-" + end);
            // 先等到首片再发头：拿不到就回 503，让播放器重试，而不是给一个空视频
            if (fields[0].equals("GET")) awaitPiece(pieceAt(start), 25000);
            String head =
                    "HTTP/1.1 "
                            + (partial ? "206 Partial Content" : "200 OK")
                            + "\r\nConnection: close\r\nAccept-Ranges: bytes\r\nContent-Type: "
                            + fileMime
                            + "\r\nContent-Length: "
                            + (end - start + 1)
                            + "\r\nCache-Control: no-store\r\n"
                            + (partial
                                    ? "Content-Range: bytes "
                                            + start
                                            + "-"
                                            + end
                                            + "/"
                                            + fileSize
                                            + "\r\n"
                                    : "")
                            + "\r\n";
            output.write(head.getBytes("US-ASCII"));
            headersSent = true;
            android.util.Log.i("MagnetStream", "headers sent, start pumping at " + start);
            if (fields[0].equals("HEAD")) {
                output.flush();
                return;
            }
            File file = new File(directory, fileName);
            byte[] buffer = new byte[READ_BUFFER];
            try (RandomAccessFile media = new RandomAccessFile(file, "r")) {
                long position = start;
                while (position <= end && !closed.get()) {
                    int piece = pieceAt(position);
                    awaitPiece(piece, 25000);
                    long verifiedEnd =
                            Math.min(end, (long) (piece + 1) * pieceLength - fileOffset - 1);
                    while (position <= verifiedEnd) {
                        int count = (int) Math.min(buffer.length, verifiedEnd - position + 1);
                        media.seek(position);
                        media.readFully(buffer, 0, count);
                        output.write(buffer, 0, count);
                        position += count;
                    }
                }
            }
            output.flush();
            android.util.Log.i("MagnetStream", "served " + start + "-" + end);
        } catch (Exception error) {
            android.util.Log.w("MagnetStream", "http error: " + error);
            if (!headersSent) {
                try {
                    reply(socket.getOutputStream(), 503, "Service Unavailable", "Retry-After: 2\r\n");
                } catch (Exception ignored) {
                    // 连接已经断了
                }
            }
        } finally {
            sockets.remove(socket);
            try {
                socket.close();
            } catch (IOException ignored) {
                // 忽略
            }
        }
    }

    static String readLine(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int value;
        while ((value = input.read()) != -1) {
            if (value == '\n') break;
            if (value != '\r') bytes.write(value);
            if (bytes.size() > limit) throw new IOException("HTTP 行过长");
        }
        return bytes.toString("ISO-8859-1");
    }

    static void reply(OutputStream output, int code, String reason, String extra)
            throws IOException {
        output.write(
                ("HTTP/1.1 "
                                + code
                                + " "
                                + reason
                                + "\r\nConnection: close\r\nContent-Length: 0\r\n"
                                + extra
                                + "\r\n")
                        .getBytes("US-ASCII"));
        output.flush();
    }

    static long[] parseRange(String header, long size) {
        if (size <= 0) return null;
        if (header == null) return new long[] {0, size - 1};
        if (!header.startsWith("bytes=") || header.indexOf(',') >= 0) return null;
        String[] parts = header.substring(6).split("-", -1);
        if (parts.length != 2) return null;
        try {
            long start;
            long end;
            if (parts[0].isEmpty()) {
                long suffix = Long.parseLong(parts[1]);
                if (suffix <= 0) return null;
                start = Math.max(0, size - suffix);
                end = size - 1;
            } else {
                start = Long.parseLong(parts[0]);
                end = parts[1].isEmpty() ? size - 1 : Long.parseLong(parts[1]);
                if (start < 0 || start >= size || end < start) return null;
                end = Math.min(end, size - 1);
            }
            return new long[] {start, end};
        } catch (NumberFormatException error) {
            return null;
        }
    }

    static void checkRelativePath(String path) throws IOException {
        if (path == null
                || path.isEmpty()
                || path.indexOf('\0') >= 0
                || path.startsWith("/")
                || path.startsWith("\\")
                || path.matches("^[A-Za-z]:.*")) {
            throw new IOException("磁力文件路径不受支持");
        }
        for (String part : path.replace('\\', '/').split("/")) {
            if (part.equals("..")) throw new IOException("磁力文件路径越界");
        }
    }

    static boolean videoName(String name) {
        return name.toLowerCase(Locale.ROOT)
                .matches(".*\\.(mp4|mkv|webm|avi|mov|m4v|ts|m2ts|mpg|mpeg|flv)$");
    }

    static String mime(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".ts") || lower.endsWith(".m2ts")) return "video/mp2t";
        if (lower.endsWith(".avi")) return "video/x-msvideo";
        if (lower.endsWith(".flv")) return "video/x-flv";
        return "video/mp4";
    }

    static final String[] EXTRA_TRACKERS = {
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "http://tracker.openbittorrent.com:80/announce"
    };

    /**
     * 给磁力补几个公共 tracker。国产索引站通常只带一个自家 http tracker，
     * 那台机器一挂或返回的 peer 全是死地址时，就再也找不到人。
     */
    static String withExtraTrackers(String magnet) {
        StringBuilder out = new StringBuilder(magnet);
        for (String tracker : EXTRA_TRACKERS) {
            try {
                String encoded = URLEncoder.encode(tracker, "UTF-8");
                if (!magnet.contains(encoded)) out.append("&tr=").append(encoded);
            } catch (Exception ignored) {
                // 编码失败就跳过这条
            }
        }
        return out.toString();
    }

    /** 记录当前会话的 peer / tracker / 状态，只在日志里用，界面不显示。 */
    void reportStatus() {
        try {
            TorrentHandle h = handle;
            if (h == null || !h.isValid()) {
                diag("status: 还没有可用的磁力句柄");
                return;
            }
            TorrentStatus st = h.status();
            int trackers = h.trackers() == null ? 0 : h.trackers().size();
            // 还没拿到元数据时 pieceLength 是 0，pieceAt() 会除零，这段诊断就整段跳过
            boolean haveMeta = pieceLength > 0;
            String pieceInfo = "piece0=-";
            if (haveMeta) {
                boolean h0 = false;
                boolean h1 = false;
                try {
                    h0 = h.havePiece(pieceAt(0));
                    h1 = h.havePiece(pieceAt(0) + 1);
                } catch (Throwable ignored) {
                    // 只是诊断
                }
                pieceInfo =
                        "piece0="
                                + pieceAt(0)
                                + " have0="
                                + h0
                                + " have1="
                                + h1
                                + " prio0="
                                + h.piecePriority(pieceAt(0));
            }
            diag(
                    "status: state="
                            + st.state()
                            + " peers="
                            + st.numPeers()
                            + " peak="
                            + peakPeers
                            + " seeds="
                            + st.numSeeds()
                            + " swarm="
                            + st.listPeers()
                            + " candidates="
                            + st.connectCandidates()
                            + " connected="
                            + peersOk.get()
                            + " failed="
                            + peersFailed.get()
                            + " dropped="
                            + peersGone.get()
                            + " trackers="
                            + trackers
                            + " done="
                            + st.totalDone()
                            + " wanted="
                            + st.totalWanted()
                            + " "
                            + pieceInfo);
        } catch (Throwable error) {
            diag("status 读取失败：" + error);
        }
    }

    void fail(String message) {
        if (!errorSent.compareAndSet(false, true) || closed.get()) return;
        String value = message == null ? "磁力播放失败" : message;
        diag("fail: " + value + " peers=" + peerCount + " peak=" + peakPeers + " done=" + doneBytes);
        // 直接投递，不走 dispatch：close() 会把 closed 置位，后续回调全被拦掉，
        // 用户就只看到界面一直挂着「正在缓冲」，永远等不到错误提示。
        Runnable notify = () -> listener.error(value);
        if (main == null) {
            notify.run();
        } else {
            main.post(notify);
        }
        close();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        added.countDown();
        metadata.countDown();
        ServerSocket local = server;
        if (local != null) {
            try {
                local.close();
            } catch (IOException ignored) {
                // 忽略
            }
        }
        for (Socket socket : sockets) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 忽略
            }
        }
        clients.shutdownNow();
        control.shutdownNow();
        Thread cleanup =
                daemon("magnet-cleanup")
                        .newThread(
                                () -> {
                                    SessionManager running = session;
                                    if (running != null) {
                                        try {
                                            running.stop();
                                        } catch (Throwable ignored) {
                                            // 引擎已经停了
                                        }
                                    }
                                    try {
                                        deleteOwned(
                                                directory,
                                                directory.getCanonicalPath() + File.separator);
                                    } catch (IOException ignored) {
                                        // 目录已不存在
                                    }
                                });
        cleanup.start();
    }

    /** App 启动时清掉上次被强杀留下的会话目录 */
    public static void cleanStaleSessions(Context context) {
        if (context == null) return;
        try {
            File root = new File(context.getApplicationContext().getCacheDir(), "magnet-streams");
            if (!root.isDirectory()) return;
            String rootPrefix = root.getCanonicalPath() + File.separator;
            File[] children = root.listFiles();
            if (children == null) return;
            for (File child : children) {
                if (child == null || !child.getName().startsWith("session-")) continue;
                try {
                    deleteOwned(child, rootPrefix);
                } catch (IOException ignored) {
                    // 下一个
                }
            }
        } catch (Throwable ignored) {
            // 清理失败不影响播放
        }
    }

    static void deleteOwned(File file, String prefix) throws IOException {
        // 只比 canonical 路径：Android 上 getAbsolutePath 常是 /data/user/0/…，
        // 而 getCanonicalPath 是 /data/data/…，两边混用会把该删的目录当成越界拦掉。
        String base =
                prefix.endsWith(File.separator)
                        ? prefix.substring(0, prefix.length() - 1)
                        : prefix;
        String resolved = file.getCanonicalPath();
        if (!resolved.equals(base) && !resolved.startsWith(base + File.separator)) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteOwned(child, prefix);
            }
        }
        file.delete();
    }
}
