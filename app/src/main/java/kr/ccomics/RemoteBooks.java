package kr.ccomics;

import android.content.Context;
import java.io.*;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import okhttp3.*;

/**
 * PC 원격 책 보관함. 권을 처음 열 때 ZIP 전체를 여러 연결로 나눠 받아 휴대폰에 저장하고, 이후에는 PC·네트워크
 * 없이 저장본으로 연다. 사용자가 지우기 전까지 계속 남는다(서재 설정 → PC 원격 보관함 관리).
 *
 * <p>휴대폰 망은 잠깐씩 끊기므로 다운로드 관리 앱처럼 2MB 조각 단위로 받고, 받은 조각은 기록해 두었다가
 * 끊기거나 취소돼도 다음에 이어서 받는다.
 */
final class RemoteBooks {
  /** Funnel 실측: 연결 1개 0.47MB/s, 4개 1.74MB/s, 8개 2.31MB/s, 16개 2.38MB/s. */
  static final int PARALLEL = 8, PIECE = 2 << 20, ATTEMPTS = 8;
  /** PikPak은 probe에서 1회 302로 얻은 CDN 직링크를 8개 연결·2MB 조각으로 직접 받아 게이트웨이 429를 피하고 끝구간 지연을 줄인다. */
  static final int PIKPAK_PARALLEL = 8, PIKPAK_PIECE = 2 << 20;

  static int parallelFor(String url) {
    return WebDav.isPikPak(url) ? PIKPAK_PARALLEL : PARALLEL;
  }

  static int pieceFor(String url) {
    return WebDav.isPikPak(url) ? PIKPAK_PIECE : PIECE;
  }

  private static final long PIECE_MAGIC_V2 = 0x43435032L;
  private static final long PIECE_MAGIC_V3 = 0x43435033L;
  private static final char[] HEX = "0123456789abcdef".toCharArray();
  private static final ConcurrentHashMap<String, String> NAME_CACHE = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, Object> LOCKS = new ConcurrentHashMap<>();
  private static final ThreadPoolExecutor DOWNLOAD_POOL;

  static final OkHttpClient CLIENT;

  static {
    Dispatcher d = new Dispatcher();
    d.setMaxRequests(64);
    d.setMaxRequestsPerHost(32);
    // HTTP/2는 연결 하나에 몰아 보내 속도가 1개 연결 수준에 머문다. 연결을 여러 개 쓰도록 HTTP/1.1로 고정한다.
    // PikPak 다권 병렬 다운로드(최대 3권 × 8연결 = 24연결)가 서로 스레드·연결을 나눠 쓰지 않도록 여유 있게 잡는다.
    CLIENT =
        WebDav.CLIENT
            .newBuilder()
            .protocols(Collections.singletonList(Protocol.HTTP_1_1))
            .dispatcher(d)
            .connectionPool(new ConnectionPool(32, 45, TimeUnit.SECONDS))
            .readTimeout(18, TimeUnit.SECONDS)
            .build();
    DOWNLOAD_POOL =
        new ThreadPoolExecutor(
            32,
            32,
            30L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            r -> {
              Thread t = new Thread(r, "ccomics-dl");
              t.setDaemon(true);
              return t;
            });
    DOWNLOAD_POOL.allowCoreThreadTimeOut(true);
  }

  interface Progress {
    void update(long done, long total);

    boolean cancelled();
  }

  /** 진행 중인 원격 다운로드를 즉시 끊기 위한 취소 핸들. */
  static final class Cancel {
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final Set<Call> calls = ConcurrentHashMap.newKeySet();
    private volatile ExecutorService pool;

    boolean isCancelled() {
      return cancelled.get();
    }

    /** UI 스레드에서 즉시 취소 플래그만 세운다(소켓 종료는 백그라운드에서 cancel() 호출). */
    void markCancelled() {
      cancelled.set(true);
    }

    void track(Call c) {
      calls.add(c);
      if (cancelled.get()) c.cancel();
    }

    void untrack(Call c) {
      calls.remove(c);
    }

    void bind(ExecutorService p) {
      pool = p;
      if (cancelled.get() && p != null) p.shutdownNow();
    }

    void cancel() {
      cancelled.set(true);
      for (Call c : calls) c.cancel();
      ExecutorService p = pool;
      if (p != null) p.shutdownNow();
    }
  }

  /** SocketTimeoutException(InterruptedIOException의 하위 타입)과 실제 사용자 취소를 구분한다. */
  private static final class CancelledException extends InterruptedIOException {
    CancelledException() {
      super("취소");
    }
  }

  /** 다운로드 도중 서버 원본이 같은 이름으로 교체(크기·ETag 변경)되었음을 알린다. */
  private static final class FileChangedException extends IOException {
    FileChangedException() {
      super("원격 파일이 교체되어 처음부터 다시 받습니다.");
    }
  }

  /** 받기가 끝나지 못했을 때. 받은 만큼은 남아 있어 다시 열면 이어 받는다. */
  static final class Incomplete extends IOException {
    final long done, total;

    Incomplete(String reason, long done, long total) {
      super(reason);
      this.done = done;
      this.total = total;
    }
  }

  static File dir(Context ctx) {
    File d = new File(ctx.getFilesDir(), "remote-books");
    d.mkdirs();
    return d;
  }

  /** 묶음 ZIP 안의 권이면 바깥 ZIP 주소. */
  static String outer(String url) {
    int split = url.indexOf(Archive.NESTED);
    return split < 0 ? url : url.substring(0, split);
  }

  static String cacheExtension(String url) {
    String clean = outer(url);
    int q = clean.indexOf('?');
    if (q >= 0) clean = clean.substring(0, q);
    String lower = clean.toLowerCase(Locale.ROOT);
    if (lower.endsWith(".pdf")) return ".pdf";
    if (lower.endsWith(".cb7")) return ".cb7";
    if (lower.endsWith(".7z")) return ".7z";
    return ".zip";
  }

  static boolean isCompleteCacheName(String name) {
    if (name == null) return false;
    return name.endsWith(".zip")
        || name.endsWith(".pdf")
        || name.endsWith(".7z")
        || name.endsWith(".cb7");
  }

  static String fileName(String url) {
    String key = outer(url);
    String cached = NAME_CACHE.get(key);
    if (cached != null) return cached;
    try {
      byte[] h = MessageDigest.getInstance("SHA-1").digest(key.getBytes("UTF-8"));
      String ext = cacheExtension(key);
      char[] chars = new char[24 + ext.length()];
      for (int i = 0; i < 12; i++) {
        int v = h[i] & 0xff;
        chars[i * 2] = HEX[v >>> 4];
        chars[i * 2 + 1] = HEX[v & 0x0f];
      }
      for (int i = 0; i < ext.length(); i++) chars[24 + i] = ext.charAt(i);
      String result = new String(chars);
      if (NAME_CACHE.size() > 8192) NAME_CACHE.clear();
      NAME_CACHE.put(key, result);
      return result;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static File file(Context ctx, String url) {
    return new File(dir(ctx), fileName(url));
  }

  static boolean has(Context ctx, String url) {
    return file(ctx, url).isFile();
  }

  /** 보관함에 완료 저장된 .zip 파일명 집합을 한 번의 디렉터리 조회로 가져온다. */
  static Set<String> downloadedNames(Context ctx) {
    if (ctx == null || ctx.getFilesDir() == null) return Collections.emptySet();
    File d = new File(ctx.getFilesDir(), "remote-books");
    if (!d.isDirectory()) return Collections.emptySet();
    String[] list = d.list();
    if (list == null || list.length == 0) return Collections.emptySet();
    Set<String> names = new HashSet<>(list.length * 2);
    for (String n : list) if (isCompleteCacheName(n)) names.add(n);
    return names;
  }

  static boolean has(Set<String> downloaded, String url) {
    return downloaded != null && !downloaded.isEmpty() && downloaded.contains(fileName(url));
  }

  /** 저장본을 여는 주소(묶음 안 권이면 안쪽 경로를 붙인다). */
  static String localAddress(Context ctx, String url) {
    String local = android.net.Uri.fromFile(file(ctx, url)).toString();
    int split = url.indexOf(Archive.NESTED);
    return split < 0 ? local : local + url.substring(split);
  }

  static final class Item {
    final String fileName;
    final long bytes;
    final long modified;
    final boolean complete;
    final int percent;

    Item(String fileName, long bytes, long modified, boolean complete, int percent) {
      this.fileName = fileName;
      this.bytes = bytes;
      this.modified = modified;
      this.complete = complete;
      this.percent = percent;
    }
  }

  static String baseName(String rawName) {
    if (rawName == null) return "";
    if (rawName.endsWith(".pieces.tmp"))
      return rawName.substring(0, rawName.length() - ".pieces.tmp".length());
    if (rawName.endsWith(".pieces"))
      return rawName.substring(0, rawName.length() - ".pieces".length());
    if (rawName.endsWith(".part"))
      return rawName.substring(0, rawName.length() - ".part".length());
    return rawName;
  }

  static String formatSize(long bytes) {
    if (bytes <= 0) return "0MB";
    if (bytes >= (1L << 30))
      return String.format(Locale.KOREA, "%.1fGB", bytes / (double) (1L << 30));
    if (bytes >= (10L << 20)) return Math.round(bytes / (double) (1L << 20)) + "MB";
    if (bytes >= (1L << 20))
      return String.format(Locale.KOREA, "%.1fMB", bytes / (double) (1L << 20));
    if (bytes >= 1024) return Math.max(1, bytes >> 10) + "KB";
    return bytes + "B";
  }

  static long[] usage(Context ctx) {
    long bytes = 0, count = 0;
    File[] files = dir(ctx).listFiles();
    if (files != null)
      for (File f : files) {
        bytes += f.length();
        if (isCompleteCacheName(f.getName())) count++;
      }
    return new long[] {count, bytes};
  }

  /** 보관함에 저장된 완료/미완료 파일 목록을 파일 단위로 묶어 돌려준다(기본: 용량 큰 순). */
  static List<Item> list(Context ctx) {
    File d = dir(ctx);
    File[] files = d.listFiles();
    if (files == null || files.length == 0) return Collections.emptyList();
    Map<String, List<File>> grouped = new LinkedHashMap<>();
    for (File f : files) {
      if (!f.isFile()) continue;
      grouped.computeIfAbsent(baseName(f.getName()), k -> new ArrayList<>(2)).add(f);
    }
    List<Item> out = new ArrayList<>(grouped.size());
    for (Map.Entry<String, List<File>> e : grouped.entrySet()) {
      String base = e.getKey();
      long bytes = 0, modified = 0;
      File zipFile = null, partFile = null, piecesFile = null;
      for (File f : e.getValue()) {
        bytes += f.length();
        modified = Math.max(modified, f.lastModified());
        String n = f.getName();
        if (n.equals(base) && isCompleteCacheName(n)) zipFile = f;
        else if (n.equals(base + ".part")) partFile = f;
        else if (n.equals(base + ".pieces")) piecesFile = f;
      }
      boolean complete = zipFile != null;
      int percent = complete ? 100 : 0;
      if (!complete && partFile != null && piecesFile != null) {
        long total = partFile.length();
        if (total > 0) {
          PieceInfo info = loadPiecesInfo(piecesFile, total);
          if (info.pieceSize > 0) {
            int count = (int) ((total + info.pieceSize - 1) / info.pieceSize);
            long got = 0;
            for (int i = info.done.nextSetBit(0);
                i >= 0 && i < count;
                i = info.done.nextSetBit(i + 1))
              got += Math.min(total, (long) (i + 1) * info.pieceSize) - (long) i * info.pieceSize;
            percent = (int) Math.min(99, got * 100 / total);
          }
        }
      }
      out.add(new Item(base, bytes, modified, complete, percent));
    }
    out.sort(
        (a, b) -> {
          int c = Long.compare(b.bytes, a.bytes);
          return c != 0 ? c : Long.compare(b.modified, a.modified);
        });
    return out;
  }

  static long itemBytes(Context ctx, String url) {
    File d = dir(ctx);
    String base = fileName(url);
    long total = 0;
    for (String suffix : new String[] {"", ".part", ".pieces", ".pieces.tmp"}) {
      File f = new File(d, base + suffix);
      if (f.isFile()) total += f.length();
    }
    return total;
  }

  static boolean hasAny(Context ctx, String url) {
    File d = dir(ctx);
    String base = fileName(url);
    return new File(d, base).isFile()
        || new File(d, base + ".part").isFile()
        || new File(d, base + ".pieces").isFile();
  }

  /** 완료 저장본이면 100, 받다 만 미완료 파일이면 0~99, 아무것도 없으면 -1을 돌려준다. */
  static int partialPercent(Context ctx, String url) {
    File d = dir(ctx);
    String base = fileName(url);
    if (new File(d, base).isFile()) return 100;
    File part = new File(d, base + ".part");
    File pieces = new File(d, base + ".pieces");
    if (!part.isFile() && !pieces.isFile()) return -1;
    long total = part.isFile() ? part.length() : 0;
    if (total <= 0 || !pieces.isFile()) return 0;
    PieceInfo info = loadPiecesInfo(pieces, total);
    if (info.pieceSize <= 0) return 0;
    int count = (int) ((total + info.pieceSize - 1) / info.pieceSize);
    long got = 0;
    for (int i = info.done.nextSetBit(0); i >= 0 && i < count; i = info.done.nextSetBit(i + 1))
      got += Math.min(total, (long) (i + 1) * info.pieceSize) - (long) i * info.pieceSize;
    return (int) Math.min(99, got * 100 / total);
  }

  /** 원격 파일이 서버에서 폴더/이름만 이동(동일 지문)한 경우 기존 오프라인 보관본을 새 주소 이름으로 옮긴다. */
  static boolean moveCache(Context ctx, String oldUrl, String newUrl) {
    if (oldUrl == null || newUrl == null) return false;
    String oldName = fileName(oldUrl), newName = fileName(newUrl);
    if (oldName.equals(newName)) return false;
    Object lockA = LOCKS.computeIfAbsent(oldName.compareTo(newName) <= 0 ? oldName : newName, k -> new Object());
    Object lockB = LOCKS.computeIfAbsent(oldName.compareTo(newName) <= 0 ? newName : oldName, k -> new Object());
    synchronized (lockA) {
      synchronized (lockB) {
        File d = dir(ctx);
        File src = new File(d, oldName);
        File dst = new File(d, newName);
        if (!src.isFile() || dst.isFile()) return false;
        return src.renameTo(dst);
      }
    }
  }

  static boolean delete(Context ctx, String fileName) {
    if (fileName == null || fileName.isEmpty()) return false;
    String base = baseName(fileName);
    Object lock = LOCKS.computeIfAbsent(base, k -> new Object());
    synchronized (lock) {
      File d = dir(ctx);
      boolean deleted = false;
      for (String suffix : new String[] {"", ".part", ".pieces", ".pieces.tmp"}) {
        File f = new File(d, base + suffix);
        if (f.exists() && f.delete()) deleted = true;
      }
      if (!base.equals(fileName)) {
        File raw = new File(d, fileName);
        if (raw.exists() && raw.delete()) deleted = true;
      }
      return deleted;
    }
  }

  static int deleteAll(Context ctx, Collection<String> fileNames) {
    if (fileNames == null || fileNames.isEmpty()) return 0;
    int removed = 0;
    for (String name : fileNames) if (delete(ctx, name)) removed++;
    return removed;
  }

  /** 디렉터리 1회 스캔으로 다수 권의 보관 여부·용량·미완료 진행률을 O(1) 메모리 조회하는 스냅샷. */
  static final class DirSnapshot {
    final Set<String> completeFiles;
    final Map<String, Long> totalBytesByBase;
    final Map<String, File> partFiles;
    final Map<String, File> piecesFiles;
    final Map<String, Integer> partialPctCache = new HashMap<>();

    DirSnapshot(
        Set<String> completeFiles,
        Map<String, Long> totalBytesByBase,
        Map<String, File> partFiles,
        Map<String, File> piecesFiles) {
      this.completeFiles = completeFiles;
      this.totalBytesByBase = totalBytesByBase;
      this.partFiles = partFiles;
      this.piecesFiles = piecesFiles;
    }

    boolean has(String url) {
      return completeFiles.contains(fileName(url));
    }

    boolean hasAny(String url) {
      String base = fileName(url);
      return completeFiles.contains(base)
          || partFiles.containsKey(base)
          || piecesFiles.containsKey(base);
    }

    long itemBytes(String url) {
      Long v = totalBytesByBase.get(fileName(url));
      return v == null ? 0L : v;
    }

    int partialPercent(String url) {
      String base = fileName(url);
      if (completeFiles.contains(base)) return 100;
      Integer cached = partialPctCache.get(base);
      if (cached != null) return cached;
      File part = partFiles.get(base);
      File pieces = piecesFiles.get(base);
      if (part == null && pieces == null) {
        partialPctCache.put(base, -1);
        return -1;
      }
      long total = part != null && part.isFile() ? part.length() : 0;
      int pct = 0;
      if (total > 0 && pieces != null && pieces.isFile()) {
        PieceInfo info = loadPiecesInfo(pieces, total);
        if (info.pieceSize > 0) {
          int count = (int) ((total + info.pieceSize - 1) / info.pieceSize);
          long got = 0;
          for (int i = info.done.nextSetBit(0);
              i >= 0 && i < count;
              i = info.done.nextSetBit(i + 1))
            got += Math.min(total, (long) (i + 1) * info.pieceSize) - (long) i * info.pieceSize;
          pct = (int) Math.min(99, got * 100 / total);
        }
      }
      partialPctCache.put(base, pct);
      return pct;
    }
  }

  static DirSnapshot snapshotDir(Context ctx) {
    File d = new File(ctx.getFilesDir(), "remote-books");
    File[] files = d.isDirectory() ? d.listFiles() : null;
    if (files == null || files.length == 0) {
      return new DirSnapshot(
          Collections.emptySet(),
          Collections.emptyMap(),
          Collections.emptyMap(),
          Collections.emptyMap());
    }
    Set<String> complete = new HashSet<>(files.length * 2);
    Map<String, Long> bytes = new HashMap<>(files.length * 2);
    Map<String, File> parts = new HashMap<>();
    Map<String, File> pieces = new HashMap<>();
    for (File f : files) {
      if (!f.isFile()) continue;
      String n = f.getName();
      String base = baseName(n);
      bytes.merge(base, f.length(), Long::sum);
      if (n.equals(base) && isCompleteCacheName(n)) complete.add(base);
      else if (n.equals(base + ".part")) parts.put(base, f);
      else if (n.equals(base + ".pieces")) pieces.put(base, f);
    }
    return new DirSnapshot(complete, bytes, parts, pieces);
  }

  static void clear(Context ctx) {
    File[] files = dir(ctx).listFiles();
    if (files == null) return;
    for (File f : files) {
      String base = baseName(f.getName());
      Object lock = LOCKS.computeIfAbsent(base, k -> new Object());
      synchronized (lock) {
        f.delete();
      }
    }
  }

  static final String PREF_STORAGE_LIMIT_ENABLED = "storageLimitEnabled";
  static final String PREF_STORAGE_LIMIT_GB = "storageLimitGb";
  static final int[] STORAGE_LIMIT_CHOICES_GB = {2, 5, 10, 20};
  static final int STORAGE_LIMIT_DEFAULT_GB = 5;

  static boolean isStorageLimitEnabled(Context ctx) {
    return ctx != null
        && ctx.getSharedPreferences("options", 0).getBoolean(PREF_STORAGE_LIMIT_ENABLED, false);
  }

  static int storageLimitGb(Context ctx) {
    if (ctx == null) return STORAGE_LIMIT_DEFAULT_GB;
    int v = ctx.getSharedPreferences("options", 0).getInt(PREF_STORAGE_LIMIT_GB, STORAGE_LIMIT_DEFAULT_GB);
    for (int c : STORAGE_LIMIT_CHOICES_GB) if (c == v) return v;
    return STORAGE_LIMIT_DEFAULT_GB;
  }

  static final class EvictResult {
    final int deletedCount;
    final long freedBytes;

    EvictResult(int deletedCount, long freedBytes) {
      this.deletedCount = deletedCount;
      this.freedBytes = freedBytes;
    }
  }

  private static final class EvictCandidate {
    final String fileName;
    final long bytes;
    final int priority; // 0 = orphan/missing, 1 = done, 2 = unopened
    final long sortTime;

    EvictCandidate(String fileName, long bytes, int priority, long sortTime) {
      this.fileName = fileName;
      this.bytes = bytes;
      this.priority = priority;
      this.sortTime = sortTime;
    }
  }

  /**
   * 원격 보관함이 설정된 용량 상한을 초과하면 오래된 파일부터 자동 정리한다.
   * 읽는 중(opened>0 && !done)·즐겨찾기(fav)·현재 열려 있는 책·다운로드 대기열은 항상 보호한다.
   */
  static EvictResult enforceStorageLimit(
      Context ctx, Library db, long limitBytes, Collection<String> protectedOuterUrls) {
    if (ctx == null || limitBytes <= 0L) return new EvictResult(0, 0L);
    long[] curUsage = usage(ctx);
    long totalBytes = curUsage[1];
    if (totalBytes <= limitBytes) return new EvictResult(0, 0L);

    Set<String> protectedFiles = new HashSet<>();
    if (protectedOuterUrls != null) {
      for (String u : protectedOuterUrls) {
        if (u != null && !u.isEmpty()) protectedFiles.add(fileName(u));
      }
    }
    String readerUrl = DownloadService.activeReaderOuterUrl;
    if (readerUrl != null && !readerUrl.isEmpty()) protectedFiles.add(fileName(readerUrl));

    Map<String, List<Library.Book>> booksByFile = new HashMap<>();
    if (db != null) {
      for (Library.Book b : db.allRemoteBooks()) {
        if (b.missing) continue;
        booksByFile.computeIfAbsent(fileName(b.url), k -> new ArrayList<>(1)).add(b);
      }
    }

    List<Item> items = list(ctx);
    List<EvictCandidate> candidates = new ArrayList<>();
    for (Item item : items) {
      if (!item.complete) continue;
      if (protectedFiles.contains(item.fileName)) continue;
      if (DownloadService.isFileQueuedOrDownloading(item.fileName)) continue;
      List<Library.Book> linked = booksByFile.get(item.fileName);
      if (linked == null || linked.isEmpty()) {
        candidates.add(new EvictCandidate(item.fileName, item.bytes, 0, item.modified));
        continue;
      }
      boolean isProtected = false;
      boolean allDone = true;
      long latestOpened = 0L;
      for (Library.Book b : linked) {
        if (b.fav || (b.opened > 0 && !b.done)) {
          isProtected = true;
          break;
        }
        if (!b.done) allDone = false;
        if (b.opened > latestOpened) latestOpened = b.opened;
      }
      if (isProtected) continue;
      int priority = allDone ? 1 : 2;
      long sortTime = latestOpened > 0L ? latestOpened : item.modified;
      candidates.add(new EvictCandidate(item.fileName, item.bytes, priority, sortTime));
    }

    candidates.sort(
        (a, b) -> {
          int c = Integer.compare(a.priority, b.priority);
          return c != 0 ? c : Long.compare(a.sortTime, b.sortTime);
        });

    int deleted = 0;
    long freed = 0L;
    for (EvictCandidate cand : candidates) {
      if (totalBytes <= limitBytes) break;
      if (DownloadService.isFileQueuedOrDownloading(cand.fileName)) continue;
      if (delete(ctx, cand.fileName)) {
        deleted++;
        freed += cand.bytes;
        totalBytes = Math.max(0L, totalBytes - cand.bytes);
      }
    }
    return new EvictResult(deleted, freed);
  }

  private static Request.Builder request(String url, String auth) {
    Request.Builder r = new Request.Builder().url(url).header("Accept-Encoding", "identity");
    if (!auth.isEmpty()) r.header("Authorization", auth);
    return r;
  }

  private static IOException wrapIoError(IOException e, boolean pikpak) {
    if (e instanceof SocketTimeoutException) {
      return new IOException((pikpak ? "PikPak" : "PC") + " 응답이 지연되었습니다.");
    }
    String msg = e.getMessage();
    if ((e instanceof java.net.ProtocolException || e instanceof EOFException)
        && (msg == null || msg.toLowerCase(Locale.ROOT).contains("unexpected end of stream"))) {
      return new IOException(
          (pikpak ? "PikPak" : "PC") + " 연결이 중간에 끊겼습니다 (unexpected end of stream)");
    }
    return e;
  }

  private static boolean isCancelled(Cancel cancel, Progress progress) {
    return (cancel != null && cancel.isCancelled()) || (progress != null && progress.cancelled());
  }

  private static Response executeTracked(Call call, String url) throws IOException {
    WebDav.waitPikPakCooldownIfNeeded(url);
    try {
      Response res = call.execute();
      if (res.code() == 429) WebDav.notePikPakRateLimit(url, WebDav.retryDelayMs(res, 0));
      return res;
    } catch (UnknownHostException | ConnectException | SocketTimeoutException e) {
      if (WebDav.isPikPak(url))
        throw new IOException("PikPak 서버에 연결할 수 없습니다. 인터넷 연결과 서버 주소를 확인하세요.");
      throw new IOException("PC에 연결할 수 없습니다. PC 전원과 Ccomics PC 서버 실행을 확인하세요.");
    }
  }

  private static final class ProbeResult {
    final long total;
    final String directUrl;
    final boolean directNeedsAuth;
    final String etag;
    final String lastMod;

    ProbeResult(long total, String directUrl, boolean directNeedsAuth, String etag, String lastMod) {
      this.total = total;
      this.directUrl = directUrl;
      this.directNeedsAuth = directNeedsAuth;
      this.etag = etag == null ? "" : etag;
      this.lastMod = lastMod == null ? "" : lastMod;
    }

    String stamp() {
      return etag + "|" + lastMod;
    }
  }

  private static boolean sameHost(String a, String b) {
    return WebDav.sameHostUrl(a, b);
  }

  private static ProbeResult probe(String url, String auth, Cancel cancel, Progress progress)
      throws IOException {
    // 302 리디렉션으로 얻은 CDN 직링크 캐시가 살아 있으면 게이트웨이 왕복을 생략한다.
    WebDav.DirectTarget cached = WebDav.cachedDirect(url);
    if (cached != null && cached.size > 0 && !cached.directUrl.equals(url)) {
      return new ProbeResult(
          cached.size, cached.directUrl, cached.needsAuth, cached.etag, cached.lastMod);
    }
    String wireUrl = WebDav.resolveTransportUrl(url, auth);
    boolean usedLan = !wireUrl.equals(url);
    boolean pikpak = WebDav.isPikPak(url);
    IOException last = null;
    for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
      if (isCancelled(cancel, progress)) throw new CancelledException();
      Request.Builder rb = request(wireUrl, auth).header("Range", "bytes=0-0");
      if (attempt > 0) rb.header("Connection", "close");
      Call call = CLIENT.newCall(rb.build());
      cancel.track(call);
      try (Response res = executeTracked(call, url)) {
        if (res.code() == 429) {
          last = WebDav.fail(429, url);
          pauseMs(WebDav.retryDelayMs(res, attempt), cancel, progress);
          continue;
        }
        String resolved = res.request().url().toString();
        boolean keepAuth = sameHost(wireUrl, resolved);
        String etag = res.header("ETag", "");
        String lastMod = res.header("Last-Modified", "");
        if (res.code() == 206) {
          String cr = res.header("Content-Range", "");
          long total = WebDav.parseContentRangeTotal(cr);
          if (total <= 0)
            throw new IOException(
                (pikpak ? "PikPak 서버" : "PC 서버") + "가 파일 크기를 알려 주지 않았습니다.");
          ResponseBody body = res.body();
          if (body != null) {
            try {
              body.bytes();
            } catch (IOException ignored) {
            }
          }
          if (!usedLan) WebDav.rememberDirect(url, resolved, keepAuth, etag, lastMod, total);
          return new ProbeResult(total, resolved, keepAuth, etag, lastMod);
        }
        if (res.code() == 200) {
          long cl = res.body() != null ? res.body().contentLength() : -1;
          if (cl > 0) {
            if (!usedLan) WebDav.rememberDirect(url, resolved, keepAuth, etag, lastMod, cl);
            return new ProbeResult(cl, resolved, keepAuth, etag, lastMod);
          }
        }
        throw WebDav.fail(res.code() == 200 ? 416 : res.code(), url);
      } catch (IOException e) {
        if (isCancelled(cancel, progress)) throw new CancelledException();
        if (usedLan) {
          WebDav.invalidateLanReachability();
          usedLan = false;
          wireUrl = url;
          continue;
        }
        last = wrapIoError(e, pikpak);
        if (fatal(last)) throw last;
        pause(attempt, cancel, progress);
      } finally {
        cancel.untrack(call);
      }
    }
    throw last;
  }

  private static ProbeResult resolveDirectTarget(
      String url,
      String auth,
      long expectedTotal,
      String expectedEtag,
      AtomicReference<ProbeResult> targetRef,
      AtomicReference<IOException> sharedError,
      Object refreshLock,
      Cancel cancel,
      Progress progress)
      throws IOException {
    ProbeResult existing = targetRef.get();
    if (existing != null) return existing;
    synchronized (refreshLock) {
      existing = targetRef.get();
      if (existing != null) return existing;
      if (isCancelled(cancel, progress)) throw new CancelledException();
      IOException err = sharedError.get();
      if (err != null) throw err;
      ProbeResult fresh = probe(url, auth, cancel, progress);
      if (fresh.total != expectedTotal) throw new FileChangedException();
      if (!expectedEtag.isEmpty() && !fresh.etag.isEmpty() && !expectedEtag.equals(fresh.etag)) {
        throw new FileChangedException();
      }
      targetRef.set(fresh);
      return fresh;
    }
  }

  private static void verifyFileMagic(File file, byte[] magic, String label) throws IOException {
    if (file == null || !file.isFile() || file.length() < magic.length) {
      throw new IOException(label + " 파일이 비어 있거나 손상되었습니다.");
    }
    byte[] head = new byte[magic.length];
    try (FileInputStream fis = new FileInputStream(file)) {
      int got = fis.read(head);
      if (got < magic.length) throw new IOException(label + " 헤더를 읽지 못했습니다.");
    }
    for (int i = 0; i < magic.length; i++) {
      if (head[i] != magic[i]) {
        throw new IOException("올바른 " + label + " 파일 형식이 아닙니다.");
      }
    }
  }

  private static boolean fatal(IOException e) {
    String m = e.getMessage();
    return e instanceof FileNotFoundException || (m != null && m.contains("비밀번호"));
  }

  /** 단위 테스트에서 재시도 백오프 대기만 단축할 때 사용한다(운영은 -1). */
  static volatile long testRetryDelayMs = -1L;
  /** 단위 테스트에서 순수 난수 바이너리 전송만 검증할 때 ZIP 구조 검증을 생략하는 스위치(운영은 항상 false). */
  static volatile boolean testAllowNonZipForTest = false;

  private static void pause(int attempt, Cancel cancel, Progress progress)
      throws CancelledException {
    long custom = testRetryDelayMs;
    pauseMs(custom >= 0L ? custom : Math.min(8000L, 500L << attempt), cancel, progress);
  }

  private static void pauseMs(long delayMs, Cancel cancel, Progress progress)
      throws CancelledException {
    long until = System.currentTimeMillis() + Math.max(100L, delayMs);
    while (true) {
      if (isCancelled(cancel, progress)) throw new CancelledException();
      long left = until - System.currentTimeMillis();
      if (left <= 0) return;
      try {
        Thread.sleep(Math.min(left, 100L));
      } catch (InterruptedException e) {
        throw new CancelledException();
      }
    }
  }

  private static final class PieceInfo {
    final int pieceSize;
    final String stamp;
    final BitSet done;

    PieceInfo(int pieceSize, String stamp, BitSet done) {
      this.pieceSize = pieceSize;
      this.stamp = stamp == null ? "" : stamp;
      this.done = done;
    }
  }

  private static PieceInfo loadPiecesInfo(File map, long total) {
    try (DataInputStream in = new DataInputStream(new FileInputStream(map))) {
      long magic = in.readLong();
      if (magic != PIECE_MAGIC_V2 && magic != PIECE_MAGIC_V3)
        return new PieceInfo(0, "", new BitSet());
      int pieceSize = in.readInt();
      if (pieceSize <= 0 || in.readLong() != total) return new PieceInfo(0, "", new BitSet());
      String stamp = magic == PIECE_MAGIC_V3 ? in.readUTF() : "";
      int len = in.readInt();
      if (len < 0 || len > (1 << 20)) return new PieceInfo(0, "", new BitSet());
      byte[] bits = new byte[len];
      in.readFully(bits);
      return new PieceInfo(pieceSize, stamp, BitSet.valueOf(bits));
    } catch (IOException e) {
      return new PieceInfo(0, "", new BitSet());
    }
  }

  /** 받은 조각 기록: 매직 + 조각 크기 + 전체 크기 + 서버 ETag/수정시각 스탬프 + 조각별 완료 여부. */
  private static BitSet loadPieces(File map, long total, int pieceSize, String expectedStamp) {
    PieceInfo info = loadPiecesInfo(map, total);
    if (info.pieceSize != pieceSize) return new BitSet();
    if (expectedStamp != null
        && !expectedStamp.equals("|")
        && !info.stamp.isEmpty()
        && !expectedStamp.equals(info.stamp)) {
      return new BitSet();
    }
    return info.done;
  }

  private static void savePieces(File map, long total, int pieceSize, String stamp, BitSet done) {
    File tmp = new File(map.getPath() + ".tmp");
    try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
      out.writeLong(PIECE_MAGIC_V3);
      out.writeInt(pieceSize);
      out.writeLong(total);
      out.writeUTF(stamp == null ? "" : stamp);
      byte[] bits = done.toByteArray();
      out.writeInt(bits.length);
      out.write(bits);
    } catch (IOException e) {
      return;
    }
    if (!tmp.renameTo(map)) {
      map.delete();
      tmp.renameTo(map);
    }
  }

  static File download(Context ctx, String bookUrl, String auth, Progress progress)
      throws IOException {
    return download(ctx, bookUrl, auth, progress, null);
  }

  /** 권 전체를 받아 저장본 파일을 돌려준다. 이미 있으면 바로, 받다 만 것이 있으면 이어서 받는다. */
  static File download(
      Context ctx, String bookUrl, String auth, Progress progress, Cancel externalCancel)
      throws IOException {
    File out = file(ctx, bookUrl);
    if (out.isFile()) return out;
    Cancel cancel = externalCancel != null ? externalCancel : new Cancel();
    String url = outer(bookUrl);
    int parallel = parallelFor(url);
    int pieceSize = pieceFor(url);
    boolean pikpak = WebDav.isPikPak(url);
    String baseName = out.getName();
    Object lock = LOCKS.computeIfAbsent(baseName, k -> new Object());
    synchronized (lock) {
      if (out.isFile()) return out;
      for (int restart = 0; restart < 2; restart++) {
        if (isCancelled(cancel, progress)) throw new CancelledException();
        File part = new File(out.getPath() + ".part"), map = new File(out.getPath() + ".pieces");
        ProbeResult probed = probe(url, auth, cancel, progress);
        long total = probed.total;
        String stamp = probed.stamp();
        AtomicReference<ProbeResult> targetRef = new AtomicReference<>(probed);
        Object refreshLock = new Object();
        int pieces = (int) ((total + pieceSize - 1) / pieceSize);
        BitSet done =
            part.isFile() && part.length() == total
                ? loadPieces(map, total, pieceSize, stamp)
                : new BitSet();
        if (done.isEmpty() && (part.exists() || map.exists())) {
          part.delete();
          map.delete();
        }
        long already = 0;
        for (int i = done.nextSetBit(0); i >= 0 && i < pieces; i = done.nextSetBit(i + 1))
          already += Math.min(total, (long) (i + 1) * pieceSize) - (long) i * pieceSize;
        AtomicLong received = new AtomicLong(already);
        ConcurrentLinkedQueue<Integer> queue = new ConcurrentLinkedQueue<>();
        for (int i = 0; i < pieces; i++) if (!done.get(i)) queue.add(i);
        AtomicReference<IOException> error = new AtomicReference<>();
        int workerCount = Math.min(parallel, Math.max(1, queue.size()));
        CountDownLatch workersDone = new CountDownLatch(workerCount);
        try (RandomAccessFile raf = new RandomAccessFile(part, "rw")) {
          if (raf.length() != total) raf.setLength(total);
          FileChannel channel = raf.getChannel();
          for (int w = 0; w < workerCount; w++)
            DOWNLOAD_POOL.execute(
                () -> {
                  try {
                    byte[] buf = new byte[128 << 10];
                    Integer i;
                    while (error.get() == null
                        && !isCancelled(cancel, progress)
                        && (i = queue.poll()) != null) {
                      long start = (long) i * pieceSize,
                          end = Math.min(total, start + pieceSize) - 1;
                      long pos = start;
                      int stalledAttempts = 0;
                      for (int totalAttempts = 0; ; totalAttempts++) {
                        if (isCancelled(cancel, progress)) {
                          error.compareAndSet(null, new CancelledException());
                          cancel.cancel();
                          return;
                        }
                        if (error.get() != null) return;
                        ProbeResult curTarget = targetRef.get();
                        if (curTarget == null) {
                          try {
                            curTarget =
                                resolveDirectTarget(
                                    url,
                                    auth,
                                    total,
                                    probed.etag,
                                    targetRef,
                                    error,
                                    refreshLock,
                                    cancel,
                                    progress);
                          } catch (FileChangedException changed) {
                            error.compareAndSet(null, changed);
                            return;
                          } catch (CancelledException ce) {
                            error.compareAndSet(null, ce);
                            cancel.cancel();
                            return;
                          } catch (IOException re) {
                            if (isCancelled(cancel, progress)) {
                              error.compareAndSet(null, new CancelledException());
                              cancel.cancel();
                              return;
                            }
                            if (error.get() != null) return;
                            IOException wrapped = wrapIoError(re, pikpak);
                            stalledAttempts++;
                            if (fatal(wrapped)
                                || stalledAttempts >= ATTEMPTS
                                || totalAttempts + 1 >= ATTEMPTS * 2) {
                              error.compareAndSet(null, wrapped);
                              cancel.cancel();
                              return;
                            }
                            try {
                              pause(Math.min(stalledAttempts, 5), cancel, progress);
                            } catch (CancelledException ce) {
                              error.compareAndSet(null, ce);
                              cancel.cancel();
                              return;
                            }
                            continue;
                          }
                        }
                        String fetchUrl = curTarget != null ? curTarget.directUrl : url;
                        String fetchAuth =
                            curTarget == null || curTarget.directNeedsAuth ? auth : "";
                        Request.Builder reqBuilder =
                            request(fetchUrl, fetchAuth)
                                .header("Range", "bytes=" + pos + "-" + end);
                        if (totalAttempts > 0) reqBuilder.header("Connection", "close");
                        Call call = CLIENT.newCall(reqBuilder.build());
                        cancel.track(call);
                        long beforePos = pos;
                        try (Response res = executeTracked(call, url)) {
                          if ((res.code() == 401
                                  || res.code() == 403
                                  || res.code() == 404
                                  || res.code() == 410)
                              && curTarget != null
                              && !curTarget.directUrl.equals(url)) {
                            // CDN 서명 링크가 만료됐으면 원래 WebDAV 주소로 1회 재발급받는다.
                            targetRef.compareAndSet(curTarget, null);
                            WebDav.forgetDirect(url);
                            stalledAttempts++;
                            if (stalledAttempts >= ATTEMPTS || totalAttempts + 1 >= ATTEMPTS * 2)
                              throw WebDav.fail(res.code(), url);
                            continue;
                          }
                          if (res.code() == 429) {
                            stalledAttempts++;
                            if (stalledAttempts >= ATTEMPTS || totalAttempts + 1 >= ATTEMPTS * 2) {
                              error.compareAndSet(null, WebDav.fail(429, url));
                              cancel.cancel();
                              return;
                            }
                            pauseMs(WebDav.retryDelayMs(res, totalAttempts), cancel, progress);
                            continue;
                          }
                          if (res.code() == 206) {
                            long[] cr = WebDav.parseContentRange(res.header("Content-Range", ""));
                            if (cr != null) {
                              if (cr[2] > 0 && cr[2] != total) throw new FileChangedException();
                              if (cr[0] != pos)
                                throw new IOException(
                                    (pikpak ? "PikPak" : "PC") + " 서버가 요청한 위치와 다른 조각을 보냈습니다.");
                            }
                          } else if (!(res.code() == 200 && pos == 0 && end == total - 1)) {
                            throw WebDav.fail(res.code() == 200 ? 416 : res.code(), url);
                          }
                          String resEtag = res.header("ETag", "");
                          if (!probed.etag.isEmpty()
                              && !resEtag.isEmpty()
                              && !probed.etag.equals(resEtag)) {
                            throw new FileChangedException();
                          }
                          if (curTarget == null) {
                            String resolved = res.request().url().toString();
                            boolean keep = sameHost(url, resolved);
                            String lm = res.header("Last-Modified", "");
                            WebDav.rememberDirect(url, resolved, keep, resEtag, lm, total);
                            targetRef.compareAndSet(
                                null, new ProbeResult(total, resolved, keep, resEtag, lm));
                          }
                          ResponseBody body = res.body();
                          if (body == null)
                            throw new IOException(
                                (pikpak ? "PikPak 서버" : "PC 서버") + "가 빈 응답을 보냈습니다.");
                          InputStream in = body.byteStream();
                          int n;
                          while (pos <= end
                              && (n =
                                      in.read(
                                          buf, 0, (int) Math.min(buf.length, end - pos + 1)))
                                  > 0) {
                            if (isCancelled(cancel, progress)) throw new CancelledException();
                            ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                            long at = pos;
                            while (bb.hasRemaining()) at += channel.write(bb, at);
                            pos += n;
                            received.addAndGet(n);
                          }
                          if (pos <= end)
                            throw new EOFException((pikpak ? "PikPak" : "PC") + " 연결이 중간에 끊겼습니다.");
                          synchronized (done) {
                            done.set(i);
                            savePieces(map, total, pieceSize, stamp, done);
                          }
                          break;
                        } catch (FileChangedException changed) {
                          error.compareAndSet(null, changed);
                          return;
                        } catch (CancelledException e) {
                          error.compareAndSet(null, e);
                          cancel.cancel();
                          return;
                        } catch (IOException e) {
                          if (isCancelled(cancel, progress)) {
                            error.compareAndSet(null, new CancelledException());
                            cancel.cancel();
                            return;
                          }
                          if (error.get() != null) return;
                          IOException wrapped = wrapIoError(e, pikpak);
                          // 2회째 이상 스트림/연결 오류가 나면 CDN 엣지 장애·만료 가능성이 크므로 새 직링크를 재발급받는다.
                          if (totalAttempts >= 1
                              && curTarget != null
                              && !curTarget.directUrl.equals(url)) {
                            targetRef.compareAndSet(curTarget, null);
                            WebDav.forgetDirect(url);
                          }
                          long progressed = pos - beforePos;
                          if (progressed >= (64 << 10)) stalledAttempts = 0;
                          else stalledAttempts++;
                          // 끊긴 지점부터 다시 요청한다(받은 바이트는 그대로 둔다).
                          if (fatal(wrapped)
                              || stalledAttempts >= ATTEMPTS
                              || totalAttempts + 1 >= ATTEMPTS * 2) {
                            error.compareAndSet(null, wrapped);
                            cancel.cancel();
                            return;
                          }
                          try {
                            pause(Math.min(stalledAttempts, 5), cancel, progress);
                          } catch (CancelledException ce) {
                            error.compareAndSet(null, ce);
                            cancel.cancel();
                            return;
                          }
                        } finally {
                          cancel.untrack(call);
                        }
                      }
                    }
                  } finally {
                    workersDone.countDown();
                  }
                });
          while (!workersDone.await(150, TimeUnit.MILLISECONDS)) {
            if (isCancelled(cancel, progress)) {
              error.compareAndSet(null, new CancelledException());
              cancel.cancel();
            } else {
              progress.update(received.get(), total);
            }
          }
          if (!isCancelled(cancel, progress)) progress.update(received.get(), total);
        } catch (InterruptedException e) {
          cancel.cancel();
          error.compareAndSet(null, new CancelledException());
        }
        if (error.get() instanceof FileChangedException) {
          part.delete();
          map.delete();
          WebDav.forgetDirect(url);
          if (restart == 0) continue;
          throw new Incomplete("받는 도중 원본 파일이 바뀌었습니다. 다시 시도하세요.", 0L, total);
        }
        synchronized (done) {
          savePieces(map, total, pieceSize, stamp, done);
        }
        if (error.get() != null) {
          if (error.get() instanceof CancelledException) throw error.get();
          throw new Incomplete(Library.reason(error.get()), received.get(), total);
        }
        if (done.cardinality() < pieces)
          throw new Incomplete("일부 조각을 받지 못했습니다.", received.get(), total);
        // 내려받은 파일 포맷 무결성을 확인해 손상본·비정상 HTML 응답이 보관함에 남지 않게 차단한다.
        if (!testAllowNonZipForTest) {
          String ext = cacheExtension(url);
          try {
            if (".zip".equals(ext) && Archive.volumeFile(url)) {
              Archive.verifyZipFile(part);
            } else if (".pdf".equals(ext)) {
              verifyFileMagic(part, new byte[] {'%', 'P', 'D', 'F', '-'}, "PDF");
            } else if (".7z".equals(ext) || ".cb7".equals(ext)) {
              verifyFileMagic(
                  part, new byte[] {'7', 'z', (byte) 0xBC, (byte) 0xAF, 0x27, 0x1C}, "7z");
            }
          } catch (IOException badFile) {
            part.delete();
            map.delete();
            WebDav.forgetDirect(url);
            if (restart == 0) continue;
            throw new IOException("내려받은 파일이 손상되었습니다 (" + Library.reason(badFile) + ")");
          }
        }
        if (!part.renameTo(out)) {
          out.delete();
          if (!part.renameTo(out)) throw new IOException("저장 공간에 책을 저장하지 못했습니다.");
        }
        map.delete();
        return out;
      }
      throw new IOException("원격 파일을 저장하지 못했습니다.");
    }
  }
}
