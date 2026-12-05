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

    private MagnetStream(Listener listener, File directory, Handler main) throws IOException {
        this.listener = listener;
        this.directory = directory.getCanonicalFile();
        this.main = main;
        if (!this.directory.mkdirs() && !this.directory.isDirectory()) {
            throw new IOException("无法创建磁力播放缓存");
        }
    }

    public static MagnetStream start(Context context, String magnet, Listener listener)
            throws IOException {
        File dir =
                new File(
                        context.getApplicationContext().getCacheDir(),
                        "magnet-streams/session-" + UUID.randomUUID());
        MagnetStream stream = new MagnetStream(listener, dir, new Handler(Looper.getMainLooper()));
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

    void begin(String magnet) {
        try {
            if (magnet == null
                    || !magnet.regionMatches(true, 0, "magnet:?", 0, 8)
                    || magnet.length() > 32768) {
                throw new IOException("磁力地址格式不正确");
            }
            status("正在连接磁力网络，获取影片文件列表…");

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
                                AlertType.DHT_BOOTSTRAP.swig()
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
                                    android.util.Log.i(
                                            TAG,
                                            "tracker 返回 peer "
                                                    + reply.numPeers()
                                                    + " 个："
                                                    + reply.trackerUrl());
                                } else if (alert instanceof TrackerErrorAlert) {
                                    TrackerErrorAlert bad = (TrackerErrorAlert) alert;
                                    android.util.Log.w(
                                            TAG,
                                            "tracker 失败（连续 "
                                                    + bad.timesInRow()
                                                    + " 次）："
                                                    + bad.trackerUrl()
                                                    + " "
                                                    + bad.errorMessage());
                                } else if (alert instanceof DhtBootstrapAlert) {
                                    android.util.Log.i(TAG, "DHT 已引导：" + alert.what());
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

            session.download(
                    withExtraTrackers(magnet),
                    directory,
                    TorrentFlags.UPLOAD_MODE.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD));
            if (!added.await(30, TimeUnit.SECONDS)) throw new IOException("磁力任务创建超时");
            checkNative();
            // 分片轮询等 metadata：拿不到时也要能从日志看出「卡在没 peer 还是 peer 不吐元数据」
            long metaDeadline = System.currentTimeMillis() + METADATA_TIMEOUT_MS;
            long lastReport = 0;
            while (metadata.getCount() > 0 && System.currentTimeMillis() < metaDeadline) {
                metadata.await(3, TimeUnit.SECONDS);
                checkNative();
                checkOpen();
                long now = System.currentTimeMillis();
                if (now - lastReport >= 15000) {
                    lastReport = now;
                    reportStatus();
                }
            }
            if (metadata.getCount() > 0) {
                reportStatus();
                throw new IOException("没有连上分享者，暂时拿不到文件列表");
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
                if (report) {
                    status("磁力缓冲 " + (done / (1024 * 1024)) + " MB…");
                }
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
                android.util.Log.i(TAG, "重新通告 tracker 与 DHT");
            }
        } catch (Throwable error) {
            android.util.Log.w(TAG, "重新通告失败：" + error);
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
                android.util.Log.i(TAG, "status: 还没有可用的磁力句柄");
                return;
            }
            TorrentStatus st = h.status();
            int trackers = h.trackers() == null ? 0 : h.trackers().size();
            boolean h0 = false;
            boolean h1 = false;
            try {
                h0 = h.havePiece(pieceAt(0));
                h1 = h.havePiece(pieceAt(0) + 1);
            } catch (Throwable ignored) {
                // 只是诊断
            }
            android.util.Log.i(
                    TAG,
                    "status: state="
                            + st.state()
                            + " peers="
                            + st.numPeers()
                            + " seeds="
                            + st.numSeeds()
                            + " trackers="
                            + trackers
                            + " done="
                            + st.totalDone()
                            + " wanted="
                            + st.totalWanted()
                            + " piece0="
                            + pieceAt(0)
                            + " have0="
                            + h0
                            + " have1="
                            + h1
                            + " prio0="
                            + h.piecePriority(pieceAt(0)));
        } catch (Throwable error) {
            android.util.Log.w(TAG, "status 读取失败：" + error);
        }
    }

    void fail(String message) {
        if (!errorSent.compareAndSet(false, true) || closed.get()) return;
        String value = message == null ? "磁力播放失败" : message;
        android.util.Log.w("MagnetStream", "fail: " + value);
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
