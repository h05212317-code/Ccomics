package kr.ccomics;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.*;
import androidx.core.content.ContextCompat;
import java.io.InterruptedIOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 원격 책(PC·PikPak)을 백그라운드에서도 끊기지 않고 끝까지 받기 위한 Foreground Service(dataSync).
 *
 * <p>진행 중인 다운로드가 있을 때 다른 권을 '미리 받기'하면 기존 받기를 취소하지 않고 FIFO 대기열에 이어서 추가한다.
 * 사용자가 미보관 책을 직접 눌러 열면 해당 책을 대기열 맨 앞으로 우선 배치하고 기존 책은 조각을 유지한 채 뒤로 이어 받는다.
 */
public final class DownloadService extends Service {
  static final String CHANNEL_ID = "ccomics_download";
  static final String ACTION_START = "kr.ccomics.DOWNLOAD_START";
  static final String ACTION_CANCEL = "kr.ccomics.DOWNLOAD_CANCEL";
  static final int NOTIF_ID = 201;
  static final int DONE_NOTIF_ID = 202;
  static final int SCAN_DONE_NOTIF_ID = 203;

  /** PikPak은 권당 CDN 속도 상한이 있어 최대 3권을 각각 독립 8연결(제속도)로 동시 다운로드한다. PC 원격(Funnel)은 1권씩. */
  static final int PIKPAK_CONCURRENT_BOOKS = 3;
  /** 단위 테스트에서 localhost MockWebServer로 다권 병렬 동작을 검증할 때만 사용한다(운영은 0). */
  static volatile int testConcurrentOverride = 0;
  /** 일시적 스트림·연결 오류로 실패한 항목을 대기열 뒤에서 1회 자동 재시도하기 전 짧은 휴식 시간. */
  static volatile long autoRetryCooldownMs = 1500L;

  static final String PREF_WIFI_ONLY = "wifiOnlyMode";
  static final String PREF_AUTO_RESUME_NETWORK = "autoResumeNetwork";
  static final String PREF_AUTO_PREFETCH_NEXT = "autoPrefetchNextVolume";

  /** 현재 뷰어에서 열려 있는 원격 책 주소(보관함 용량 상한 자동 정리에서 보호). */
  static volatile String activeReaderOuterUrl = "";
  /** 단위 테스트에서 네트워크 연결·Wi-Fi 상태를 결정적으로 시뮬레이션하기 위한 훅(운영은 null). */
  static volatile Boolean testConnectedOverride = null;
  static volatile Boolean testWifiOverride = null;

  static boolean isWifiOnlyEnabled(Context ctx) {
    return ctx != null && ctx.getSharedPreferences("options", 0).getBoolean(PREF_WIFI_ONLY, false);
  }

  static boolean isAutoResumeEnabled(Context ctx) {
    return ctx != null
        && ctx.getSharedPreferences("options", 0).getBoolean(PREF_AUTO_RESUME_NETWORK, false);
  }

  static boolean isAutoPrefetchNextEnabled(Context ctx) {
    return ctx != null
        && ctx.getSharedPreferences("options", 0).getBoolean(PREF_AUTO_PREFETCH_NEXT, false);
  }

  static boolean isNetworkConnected(Context ctx) {
    Boolean ov = testConnectedOverride;
    if (ov != null) return ov;
    if (ctx == null) return true;
    try {
      ConnectivityManager cm =
          (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
      if (cm == null) return true;
      Network net = cm.getActiveNetwork();
      if (net == null) return false;
      NetworkCapabilities caps = cm.getNetworkCapabilities(net);
      return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    } catch (Exception ignored) {
      return true;
    }
  }

  static boolean isWifiOrUnmetered(Context ctx) {
    Boolean ov = testWifiOverride;
    if (ov != null) return ov;
    if (ctx == null) return true;
    try {
      ConnectivityManager cm =
          (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
      if (cm == null) return true;
      Network net = cm.getActiveNetwork();
      if (net == null) return false;
      NetworkCapabilities caps = cm.getNetworkCapabilities(net);
      if (caps == null) return false;
      return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
          || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
          || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    } catch (Exception ignored) {
      return true;
    }
  }

  static boolean isNetworkReadyForDownload(Context ctx, boolean bypassWifiOnce) {
    if (!isNetworkConnected(ctx)) return false;
    if (!bypassWifiOnce && isWifiOnlyEnabled(ctx)) return isWifiOrUnmetered(ctx);
    return true;
  }

  static int maxConcurrentFor(Target t) {
    if (testConcurrentOverride > 0) return testConcurrentOverride;
    return t != null && WebDav.isPikPak(t.url) ? PIKPAK_CONCURRENT_BOOKS : 1;
  }

  private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
  private static final ExecutorService SCAN_EXECUTOR = Executors.newSingleThreadExecutor();
  private static final AtomicInteger NEXT_ID = new AtomicInteger(1);
  private static final Object LOCK = new Object();

  static final class Target {
    final long bookId;
    final String url, title, auth;

    Target(long bookId, String url, String title, String auth) {
      this.bookId = bookId;
      this.url = url;
      this.title = title == null ? "" : title;
      this.auth = auth == null ? "" : auth;
    }

    String outerUrl() {
      return RemoteBooks.outer(url);
    }
  }

  static final class EnqueueResult {
    final int sessionId;
    final int addedCount;
    final boolean appended;

    EnqueueResult(int sessionId, int addedCount, boolean appended) {
      this.sessionId = sessionId;
      this.addedCount = addedCount;
      this.appended = appended;
    }
  }

  interface Listener {
    void onDownloadProgress(int sessionId, String bannerText);

    void onDownloadBookSaved(int sessionId, long bookId, boolean openNow);

    void onDownloadFinished(int sessionId, long openBookId, int completedCount, boolean batch);

    void onDownloadFailed(int sessionId, Exception error, boolean batch);

    void onDownloadCancelled(int sessionId);
  }

  interface ScanListener {
    void onScanChanged();

    void onScanProgress(String bannerText);

    void onScanFinished(List<Long> finishedIds, List<String> problems);
  }

  static final int STATE_QUEUED = 0;
  static final int STATE_DOWNLOADING = 1;
  static final int STATE_DONE = 2;
  static final int STATE_FAILED = 3;
  static final int STATE_CANCELLED = 4;

  static final class ItemSnapshot {
    final long bookId;
    final String url;
    final String outerUrl;
    final String title;
    final int state;
    final int percent;
    final long doneBytes;
    final long totalBytes;
    final String speedText;
    final String errorText;

    ItemSnapshot(
        long bookId,
        String url,
        String outerUrl,
        String title,
        int state,
        int percent,
        long doneBytes,
        long totalBytes,
        String speedText,
        String errorText) {
      this.bookId = bookId;
      this.url = url;
      this.outerUrl = outerUrl;
      this.title = title;
      this.state = state;
      this.percent = percent;
      this.doneBytes = doneBytes;
      this.totalBytes = totalBytes;
      this.speedText = speedText == null ? "" : speedText;
      this.errorText = errorText == null ? "" : errorText;
    }
  }

  static final class QueueSnapshot {
    final int sessionId;
    final boolean running;
    final int totalCount;
    final int doneCount;
    final int activeCount;
    final int queuedCount;
    final int failedCount;
    final String totalSpeedText;
    final List<ItemSnapshot> items;

    QueueSnapshot(
        int sessionId,
        boolean running,
        int totalCount,
        int doneCount,
        int activeCount,
        int queuedCount,
        int failedCount,
        String totalSpeedText,
        List<ItemSnapshot> items) {
      this.sessionId = sessionId;
      this.running = running;
      this.totalCount = totalCount;
      this.doneCount = doneCount;
      this.activeCount = activeCount;
      this.queuedCount = queuedCount;
      this.failedCount = failedCount;
      this.totalSpeedText = totalSpeedText == null ? "" : totalSpeedText;
      this.items = items;
    }
  }

  static final class SpeedMeter {
    private final long[] times = new long[16];
    private final long[] bytes = new long[16];
    private int head, count;
    private long startedAt, totalBytes;

    synchronized void reset() {
      head = 0;
      count = 0;
      startedAt = 0L;
      totalBytes = 0L;
    }

    synchronized String record(long deltaBytes, long now) {
      if (startedAt == 0L) {
        startedAt = now;
        times[0] = now;
        bytes[0] = 0L;
        head = 0;
        count = 1;
      }
      if (deltaBytes > 0L) totalBytes += deltaBytes;
      int lastIdx = (head + count - 1) % times.length;
      if (now - times[lastIdx] >= 250L) {
        if (count < times.length) {
          int idx = (head + count) % times.length;
          times[idx] = now;
          bytes[idx] = totalBytes;
          count++;
        } else {
          times[head] = now;
          bytes[head] = totalBytes;
          head = (head + 1) % times.length;
        }
      }
      long refTime = startedAt;
      long refBytes = 0L;
      for (int i = 0; i < count; i++) {
        int idx = (head + i) % times.length;
        long age = now - times[idx];
        if (age <= 2800L && age >= 350L) {
          refTime = times[idx];
          refBytes = bytes[idx];
          break;
        }
      }
      return formatSpeedPlain(totalBytes - refBytes, now - refTime);
    }
  }

  static String formatSpeedPlain(long bytes, long elapsedMs) {
    String raw = Main.formatSpeed(bytes, elapsedMs);
    if (raw == null || raw.isEmpty()) return "";
    return raw.replace("  ·  ", "").trim();
  }

  static final class ItemRecord {
    final Target target;
    final String outerUrl;
    final SpeedMeter speed = new SpeedMeter();
    volatile int state = STATE_QUEUED;
    volatile int percent;
    volatile long doneBytes;
    volatile long totalBytes;
    volatile String speedText = "";
    volatile String errorText = "";
    int autoRetries;
    volatile long retryNotBeforeAt;

    ItemRecord(Target target) {
      this.target = target;
      this.outerUrl = target.outerUrl();
    }

    ItemSnapshot toSnapshot() {
      return new ItemSnapshot(
          target.bookId,
          target.url,
          outerUrl,
          target.title,
          state,
          percent,
          doneBytes,
          totalBytes,
          state == STATE_DOWNLOADING ? speedText : "",
          state == STATE_FAILED ? errorText : "");
    }
  }

  static final class ActiveSlot {
    final Target target;
    final ItemRecord record;
    final RemoteBooks.Cancel cancel;
    volatile long doneBytes;
    volatile long totalBytes;
    volatile long lastReportedDone;
    volatile boolean preempted;
    volatile boolean singleCancelled;
    volatile boolean pausedForNetwork;

    ActiveSlot(Target target, ItemRecord record, RemoteBooks.Cancel cancel) {
      this.target = target;
      this.record = record;
      this.cancel = cancel;
    }
  }

  static final class Session {
    final int id;
    final ArrayDeque<Target> queue = new ArrayDeque<>();
    final List<ActiveSlot> activeSlots = new ArrayList<>();
    final List<ItemRecord> history = new ArrayList<>();
    final Map<String, ItemRecord> recordByOuter = new HashMap<>();
    final List<String> failedItems = new ArrayList<>();
    final SpeedMeter totalSpeed = new SpeedMeter();
    volatile String totalSpeedText = "";
    Exception firstItemError;
    int runningWorkers;
    volatile boolean running = true;
    volatile boolean stopAll;
    volatile boolean batchMode;
    volatile boolean bypassWifiOnly;
    volatile boolean waitingForNetwork;
    volatile long openBookId;
    volatile String openBookOuterUrl = "";
    volatile int totalPlanned;
    volatile int completedCount;
    volatile String notifTitle = "원격 책 받는 중";
    volatile String notifText = "준비 중…";
    volatile String bannerText = "책을 여는 중…";
    volatile int percent;
    volatile long lastNotifAt;

    Session(int id, boolean batchMode, long openBookId) {
      this.id = id;
      this.batchMode = batchMode;
      this.openBookId = openBookId;
    }

    ItemRecord ensureRecordLocked(Target t, boolean prependIfNew) {
      String outer = t.outerUrl();
      ItemRecord rec = recordByOuter.get(outer);
      if (rec != null) {
        if (rec.state == STATE_CANCELLED || rec.state == STATE_FAILED) {
          rec.state = STATE_QUEUED;
          rec.errorText = "";
          rec.speedText = "";
          rec.autoRetries = 0;
          rec.retryNotBeforeAt = 0L;
          rec.speed.reset();
        }
        return rec;
      }
      rec = new ItemRecord(t);
      if (prependIfNew) history.add(0, rec);
      else history.add(rec);
      recordByOuter.put(outer, rec);
      return rec;
    }

    boolean containsOuterLocked(String outer) {
      for (ActiveSlot slot : activeSlots) {
        if (outer.equals(slot.target.outerUrl())) return true;
      }
      for (Target t : queue) if (outer.equals(t.outerUrl())) return true;
      return false;
    }

    ActiveSlot findActiveOuterLocked(String outer) {
      for (ActiveSlot slot : activeSlots) {
        if (outer.equals(slot.target.outerUrl())) return slot;
      }
      return null;
    }

    boolean allActiveSupportParallelLocked() {
      for (ActiveSlot slot : activeSlots) {
        if (maxConcurrentFor(slot.target) <= 1) return false;
      }
      return true;
    }

    int remainingLocked() {
      return activeSlots.size() + queue.size();
    }

    QueueSnapshot toSnapshotLocked() {
      List<ItemSnapshot> items = new ArrayList<>(history.size());
      int done = 0, act = 0, queued = 0, failed = 0, total = 0;
      for (ItemRecord r : history) {
        if (r.state == STATE_CANCELLED) continue;
        total++;
        if (r.state == STATE_DONE) done++;
        else if (r.state == STATE_DOWNLOADING) act++;
        else if (r.state == STATE_QUEUED) queued++;
        else if (r.state == STATE_FAILED) failed++;
        items.add(r.toSnapshot());
      }
      return new QueueSnapshot(
          id,
          running && !stopAll,
          total,
          done,
          act,
          queued,
          failed,
          running && act > 0 ? totalSpeedText : "",
          items);
    }
  }

  private static volatile DownloadService instance;
  private static volatile Session active;
  private static volatile Session lastSession;
  private static volatile int lastValidSessionId;
  private static volatile Listener listener;
  private static volatile long pendingOpenBookId;
  private static volatile boolean pendingRefresh;

  private static final Set<Long> scanningIds = new HashSet<>();
  private static final java.util.concurrent.atomic.AtomicBoolean scanCancelled =
      new java.util.concurrent.atomic.AtomicBoolean();
  private static volatile ScanListener scanListener;
  private static volatile boolean scanRunning;
  private static volatile String scanBanner = "";
  private static volatile String scanNotifText = "폴더 목록을 읽고 있습니다…";
  private static volatile int scanDone, scanTotal;
  private static volatile long lastScanNotifAt;
  private static volatile boolean pendingScanRefresh;
  private static volatile String pendingScanProblems = "";

  private static ConnectivityManager.NetworkCallback networkCallback;
  private static Context networkCallbackCtx;

  private PowerManager.WakeLock wakeLock;
  private long wakeLockAcquiredAt;

  static void setListener(Listener l) {
    listener = l;
  }

  static void setScanListener(ScanListener l) {
    scanListener = l;
  }

  static boolean isScanning() {
    synchronized (LOCK) {
      return scanRunning;
    }
  }

  static Set<Long> activeScanIds() {
    synchronized (LOCK) {
      return new HashSet<>(scanningIds);
    }
  }

  static String currentScanBanner() {
    return scanRunning ? scanBanner : "";
  }

  static boolean consumePendingScanRefresh() {
    boolean v = pendingScanRefresh;
    pendingScanRefresh = false;
    return v;
  }

  static String consumePendingScanProblems() {
    String s = pendingScanProblems;
    pendingScanProblems = "";
    return s;
  }

  private static boolean isAnyWorkRunningLocked() {
    return (active != null && active.running) || scanRunning;
  }

  /** 책과 표지 색인을 포그라운드 서비스에서 실행해 다른 앱 전환·화면 꺼짐 시에도 끝까지 완료한다. */
  static List<Long> enqueueScan(Context ctx, Library db, List<Long> ids) {
    if (db == null || ids == null || ids.isEmpty()) return Collections.emptyList();
    Context appCtx = ctx.getApplicationContext();
    List<Long> batch = new ArrayList<>();
    synchronized (LOCK) {
      for (long id : ids) if (scanningIds.add(id)) batch.add(id);
      if (batch.isEmpty()) return Collections.emptyList();
      if (!scanRunning) {
        scanCancelled.set(false);
        scanRunning = true;
        scanDone = 0;
        scanTotal = 0;
        scanBanner = "표지 확인 중…";
        scanNotifText = "폴더 목록을 읽고 있습니다…";
      }
    }
    ensureForegroundStarted(appCtx);
    SCAN_EXECUTOR.execute(() -> runScanBatch(appCtx, db, batch));
    return batch;
  }

  private static void runScanBatch(Context appCtx, Library db, List<Long> batch) {
    ArrayList<String> problems = new ArrayList<>();
    for (long id : batch) {
      if (scanCancelled.get()) break;
      Library.Source src = db.source(id);
      try {
        db.scan(
            id,
            new Library.Notice() {
              public void changed() {
                pendingScanRefresh = true;
                ScanListener sl = scanListener;
                if (sl != null) sl.onScanChanged();
              }

              public void progress(int done, int total) {
                if (total <= 1 || scanCancelled.get()) return;
                scanDone = done;
                scanTotal = total;
                String banner = "표지 확인 " + done + " / " + total;
                scanBanner = banner;
                scanNotifText = done + " / " + total + "권 확인 중";
                ScanListener sl = scanListener;
                if (sl != null) sl.onScanProgress(banner);
                long now = System.currentTimeMillis();
                if (now - lastScanNotifAt >= 350) {
                  lastScanNotifAt = now;
                  DownloadService svc = instance;
                  if (svc != null) svc.refreshActiveNotification();
                }
              }
            },
            scanCancelled);
      } catch (Exception e) {
        if (scanCancelled.get()) break;
        String reason = Library.reason(e);
        if (src != null && WebDav.isUrl(src.url))
          problems.add("[" + WebDav.displayName(src.url) + "] " + reason);
        else problems.add(reason);
      }
    }
    boolean stillWorking;
    boolean finishedAllScans;
    synchronized (LOCK) {
      scanningIds.removeAll(batch);
      finishedAllScans = scanningIds.isEmpty();
      if (finishedAllScans) {
        scanRunning = false;
        scanBanner = "";
        scanDone = 0;
        scanTotal = 0;
      }
      stillWorking = isAnyWorkRunningLocked();
    }
    pendingScanRefresh = true;
    DownloadService svc = instance;
    if (svc != null) {
      if (!stillWorking) svc.stopForegroundClean();
      else svc.refreshActiveNotification();
    }
    ScanListener sl = scanListener;
    if (sl != null) {
      sl.onScanFinished(batch, problems);
    } else if (finishedAllScans) {
      if (!problems.isEmpty()) pendingScanProblems = android.text.TextUtils.join("\n\n", problems);
      postScanCompletionNotification(appCtx, problems.isEmpty());
    }
  }

  static boolean isRunning() {
    synchronized (LOCK) {
      return active != null && active.running;
    }
  }

  /** 다운로드가 진행 중이면 표지·폴더 스캔 워커가 잠시 양보해 대역폭·PikPak 429 충돌을 없앤다. */
  static void waitIfDownloadActive() {
    synchronized (LOCK) {
      while (active != null && active.running && !active.stopAll) {
        try {
          LOCK.wait(500L);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  static boolean isWaitingToOpen() {
    synchronized (LOCK) {
      return active != null && active.running && active.openBookId > 0;
    }
  }

  static long waitingOpenBookId() {
    synchronized (LOCK) {
      return active != null && active.running ? active.openBookId : 0L;
    }
  }

  static boolean isCurrentSession(int sessionId) {
    if (sessionId <= 0) return false;
    synchronized (LOCK) {
      return (active != null && active.id == sessionId) || lastValidSessionId == sessionId;
    }
  }

  static int activeSessionId() {
    synchronized (LOCK) {
      return active != null && active.running ? active.id : 0;
    }
  }

  static int queuedCount() {
    synchronized (LOCK) {
      return active != null && active.running ? active.remainingLocked() : 0;
    }
  }

  static boolean isQueuedOrDownloading(String url) {
    if (url == null || url.isEmpty()) return false;
    String outer = RemoteBooks.outer(url);
    synchronized (LOCK) {
      return active != null && active.running && active.containsOuterLocked(outer);
    }
  }

  static boolean isFileQueuedOrDownloading(String fileName) {
    if (fileName == null || fileName.isEmpty()) return false;
    String base = RemoteBooks.baseName(fileName);
    synchronized (LOCK) {
      Session cur = active;
      if (cur == null || !cur.running) return false;
      for (ActiveSlot slot : cur.activeSlots) {
        if (base.equals(RemoteBooks.fileName(slot.target.url))) return true;
      }
      for (Target t : cur.queue) {
        if (base.equals(RemoteBooks.fileName(t.url))) return true;
      }
      return false;
    }
  }

  static boolean isWaitingForNetwork() {
    synchronized (LOCK) {
      return active != null && active.running && active.waitingForNetwork;
    }
  }

  private static String networkWaitMessage(Context ctx, boolean bypassWifiOnce) {
    if (!bypassWifiOnce && isWifiOnlyEnabled(ctx) && isNetworkConnected(ctx) && !isWifiOrUnmetered(ctx)) {
      return "Wi-Fi 연결 대기 중…";
    }
    return "네트워크 복구 대기 중…";
  }

  private static void ensureNetworkMonitor(Context appCtx) {
    if (appCtx == null) return;
    if (!isAutoResumeEnabled(appCtx) && !isWifiOnlyEnabled(appCtx)) return;
    synchronized (LOCK) {
      if (networkCallback != null) return;
      try {
        ConnectivityManager cm =
            (ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        ConnectivityManager.NetworkCallback cb =
            new ConnectivityManager.NetworkCallback() {
              @Override
              public void onAvailable(Network network) {
                onNetworkStateChanged(appCtx);
              }

              @Override
              public void onLost(Network network) {
                onNetworkStateChanged(appCtx);
              }

              @Override
              public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                onNetworkStateChanged(appCtx);
              }
            };
        cm.registerDefaultNetworkCallback(cb);
        networkCallback = cb;
        networkCallbackCtx = appCtx;
      } catch (Exception ignored) {
      }
    }
  }

  private static void releaseNetworkMonitor() {
    ConnectivityManager.NetworkCallback cb;
    Context ctx;
    synchronized (LOCK) {
      cb = networkCallback;
      ctx = networkCallbackCtx;
      networkCallback = null;
      networkCallbackCtx = null;
    }
    if (cb != null && ctx != null) {
      try {
        ConnectivityManager cm =
            (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) cm.unregisterNetworkCallback(cb);
      } catch (Exception ignored) {
      }
    }
  }

  /** 네트워크 연결/Wi-Fi 전환 시 호출되어 자동 일시정지 또는 자동 재개를 수행한다. */
  static void onNetworkStateChanged(Context ctx) {
    WebDav.invalidateLanReachability();
    if (ctx == null) return;
    Context appCtx = ctx.getApplicationContext();
    List<RemoteBooks.Cancel> toPause = Collections.emptyList();
    String notifyBanner = null;
    int notifySid = 0;
    boolean resumed = false;
    boolean paused = false;
    synchronized (LOCK) {
      Session cur = active;
      if (cur == null || !cur.running || cur.stopAll) return;
      boolean ready = isNetworkReadyForDownload(appCtx, cur.bypassWifiOnly);
      if (cur.waitingForNetwork) {
        if (ready) {
          cur.waitingForNetwork = false;
          for (Target t : cur.queue) {
            WebDav.forgetDirect(t.outerUrl());
            ItemRecord rec = cur.recordByOuter.get(t.outerUrl());
            if (rec != null) {
              rec.autoRetries = 0;
              rec.retryNotBeforeAt = 0L;
              rec.errorText = "";
            }
          }
          cur.bannerText = cur.batchMode ? "다운로드 재개 중…" : "책을 여는 중…";
          cur.notifText = "네트워크가 복구되어 이어서 받습니다…";
          dispatchWorkersLocked(appCtx, cur);
          notifyBanner = cur.bannerText;
          notifySid = cur.id;
          resumed = true;
        }
      } else if (!ready) {
        boolean shouldPause =
            isAutoResumeEnabled(appCtx)
                || (!cur.bypassWifiOnly && isWifiOnlyEnabled(appCtx));
        if (shouldPause && !cur.activeSlots.isEmpty()) {
          if (isAutoResumeEnabled(appCtx)) {
            cur.waitingForNetwork = true;
            String waitMsg = networkWaitMessage(appCtx, cur.bypassWifiOnly);
            cur.bannerText = waitMsg;
            cur.notifTitle = waitMsg;
            cur.notifText = "연결되면 자동으로 이어서 받습니다";
            toPause = new ArrayList<>(cur.activeSlots.size());
            for (int i = cur.activeSlots.size() - 1; i >= 0; i--) {
              ActiveSlot slot = cur.activeSlots.get(i);
              if (!slot.pausedForNetwork) {
                slot.pausedForNetwork = true;
                slot.record.state = STATE_QUEUED;
                slot.record.speedText = "";
                toPause.add(slot.cancel);
              }
            }
            notifyBanner = waitMsg;
            notifySid = cur.id;
            paused = true;
          } else {
            // Wi-Fi 전용 모드 ON + 자동 재개 OFF 상태에서 Wi-Fi가 끊기면 모바일 데이터 소모를 막기 위해 중단한다.
            toPause = new ArrayList<>(cur.activeSlots.size());
            for (ActiveSlot slot : cur.activeSlots) toPause.add(slot.cancel);
          }
        }
      }
    }
    for (RemoteBooks.Cancel c : toPause) {
      c.markCancelled();
      EXECUTOR.execute(c::cancel);
    }
    DownloadService svc = instance;
    if (svc != null) {
      if (paused) svc.releaseWakeLock();
      else if (resumed) svc.acquireWakeLock();
      Session cur = active;
      if (cur != null) svc.updateNotification(cur);
    }
    if (notifyBanner != null) {
      Listener l = listener;
      if (l != null) l.onDownloadProgress(notifySid, notifyBanner);
    }
  }

  static String currentBanner() {
    Session s = active;
    return s != null && s.running ? s.bannerText : "";
  }

  /** 다운로드 팝업 UI용: 현재 진행 중(또는 방금 끝난) 다운로드 목록과 권별 속도·진행률 스냅샷. */
  static QueueSnapshot snapshot() {
    synchronized (LOCK) {
      Session s = active != null ? active : lastSession;
      if (s == null) return null;
      return s.toSnapshotLocked();
    }
  }

  /** 대기열 또는 진행 중인 특정 1권만 취소하고 나머지는 계속 받는다. */
  static boolean cancelItem(Context ctx, String url) {
    if (url == null || url.isEmpty()) return false;
    String outer = RemoteBooks.outer(url);
    RemoteBooks.Cancel toCancel = null;
    boolean cancelAll = false;
    synchronized (LOCK) {
      Session cur = active;
      if (cur == null || !cur.running || cur.stopAll) return false;
      ActiveSlot activeSlot = cur.findActiveOuterLocked(outer);
      if (activeSlot != null) {
        activeSlot.singleCancelled = true;
        activeSlot.record.state = STATE_CANCELLED;
        activeSlot.record.speedText = "";
        if (cur.openBookId > 0
            && (activeSlot.target.bookId == cur.openBookId
                || outer.equals(cur.openBookOuterUrl))) {
          cur.openBookId = 0L;
          cur.openBookOuterUrl = "";
        }
        cur.totalPlanned = Math.max(cur.completedCount, cur.totalPlanned - 1);
        toCancel = activeSlot.cancel;
      } else {
        boolean removed = false;
        Iterator<Target> it = cur.queue.iterator();
        while (it.hasNext()) {
          if (outer.equals(it.next().outerUrl())) {
            it.remove();
            removed = true;
            break;
          }
        }
        if (!removed) return false;
        ItemRecord rec = cur.recordByOuter.get(outer);
        if (rec != null) {
          rec.state = STATE_CANCELLED;
          rec.speedText = "";
        }
        cur.totalPlanned = Math.max(cur.completedCount, cur.totalPlanned - 1);
        if (cur.activeSlots.isEmpty() && cur.queue.isEmpty()) cancelAll = true;
      }
    }
    if (cancelAll) {
      cancelActive(ctx);
      return true;
    }
    if (toCancel != null) {
      RemoteBooks.Cancel c = toCancel;
      c.markCancelled();
      EXECUTOR.execute(c::cancel);
    }
    Session cur = active;
    Listener l = listener;
    if (l != null && cur != null && cur.running) l.onDownloadProgress(cur.id, cur.bannerText);
    return true;
  }

  /** 지정한 원격 보관 파일명들과 일치하는 진행 중·대기열 다운로드만 선별 취소한다. */
  static int cancelByFileNames(Context ctx, Collection<String> fileNames) {
    if (fileNames == null || fileNames.isEmpty()) return 0;
    Set<String> targets = new HashSet<>(fileNames.size() * 2);
    for (String f : fileNames) {
      if (f != null && !f.isEmpty()) targets.add(RemoteBooks.baseName(f));
    }
    if (targets.isEmpty()) return 0;
    List<String> matchedUrls = new ArrayList<>();
    synchronized (LOCK) {
      Session cur = active;
      if (cur == null || !cur.running || cur.stopAll) return 0;
      for (ActiveSlot slot : cur.activeSlots) {
        if (targets.contains(RemoteBooks.fileName(slot.target.url))) {
          matchedUrls.add(slot.target.url);
        }
      }
      for (Target t : cur.queue) {
        if (targets.contains(RemoteBooks.fileName(t.url))) {
          matchedUrls.add(t.url);
        }
      }
    }
    int cancelled = 0;
    for (String u : matchedUrls) {
      if (cancelItem(ctx, u)) cancelled++;
    }
    return cancelled;
  }

  /** 실패한 항목 1건을 대기열에 다시 넣어 이어받기 재시도한다(진행 중 세션이면 합류, 끝난 세션이면 새로 시작). */
  static boolean retryItem(Context ctx, String url) {
    if (ctx == null || url == null || url.isEmpty()) return false;
    Context appCtx = ctx.getApplicationContext();
    String outer = RemoteBooks.outer(url);
    Target toRestart = null;
    synchronized (LOCK) {
      Session cur = active;
      if (cur != null && cur.running && !cur.stopAll) {
        ItemRecord rec = cur.recordByOuter.get(outer);
        if (rec == null || rec.state != STATE_FAILED) return false;
        if (cur.containsOuterLocked(outer)) return false;
        rec.state = STATE_QUEUED;
        rec.errorText = "";
        rec.speedText = "";
        rec.autoRetries = 0;
        rec.retryNotBeforeAt = 0L;
        rec.speed.reset();
        String label = rec.target.title.isEmpty() ? "항목" : rec.target.title;
        cur.failedItems.removeIf(s -> s.startsWith(label + ": "));
        WebDav.forgetDirect(outer);
        cur.queue.addLast(rec.target);
        dispatchWorkersLocked(appCtx, cur);
        DownloadService svc = instance;
        if (svc != null) svc.updateNotification(cur);
        Listener l = listener;
        if (l != null) l.onDownloadProgress(cur.id, cur.bannerText);
        return true;
      }
      Session prev = lastSession;
      if (prev != null) {
        ItemRecord rec = prev.recordByOuter.get(outer);
        if (rec != null && rec.state == STATE_FAILED) {
          toRestart = rec.target;
        }
      }
    }
    if (toRestart == null) return false;
    WebDav.forgetDirect(outer);
    return enqueueBatch(appCtx, Collections.singletonList(toRestart)).addedCount > 0;
  }

  static boolean isTransientDownloadError(Exception e) {
    if (e == null || e instanceof InterruptedIOException || e instanceof java.io.FileNotFoundException) {
      return false;
    }
    String msg = Library.reason(e);
    if (msg == null) return e instanceof RemoteBooks.Incomplete;
    String lower = msg.toLowerCase(Locale.ROOT);
    if (msg.contains("비밀번호")
        || msg.contains("인증에 실패")
        || msg.contains("찾을 수 없습니다")
        || msg.contains("손상되었습니다")
        || msg.contains("저장 공간")
        || msg.contains("파일 크기를 알려 주지")
        || msg.contains("연결 정보가 없습니다")) {
      return false;
    }
    return e instanceof RemoteBooks.Incomplete
        || lower.contains("unexpected end of stream")
        || msg.contains("끊겼습니다")
        || msg.contains("지연되었습니다")
        || msg.contains("연결할 수 없습니다")
        || msg.contains("(429)")
        || msg.contains("(500)")
        || msg.contains("(502)")
        || msg.contains("(503)")
        || msg.contains("(504)")
        || msg.contains("응답하지 않습니다")
        || msg.contains("일부 조각")
        || lower.contains("connection reset")
        || lower.contains("broken pipe");
  }

  static long consumePendingOpenBookId() {
    long id = pendingOpenBookId;
    pendingOpenBookId = 0L;
    return id;
  }

  static boolean consumePendingRefresh() {
    boolean v = pendingRefresh;
    pendingRefresh = false;
    return v;
  }

  /** 사용자가 직접 누른 책 1권을 최우선으로 받는다. 기존 미리 받기 대기열이 있으면 버리지 않고 이어서 받는다. */
  static int startSingle(Context ctx, Target target) {
    return startSingle(ctx, target, false);
  }

  static int startSingle(Context ctx, Target target, boolean bypassWifiOnce) {
    Context appCtx = ctx.getApplicationContext();
    RemoteBooks.Cancel cancelToPreempt = null;
    Session toStart = null;
    int sid;
    synchronized (LOCK) {
      pendingOpenBookId = 0L;
      Session cur = active;
      if (cur != null && cur.running && !cur.stopAll) {
        if (bypassWifiOnce) cur.bypassWifiOnly = true;
        String outer = target.outerUrl();
        cur.openBookId = target.bookId;
        cur.openBookOuterUrl = outer;
        lastValidSessionId = cur.id;
        if (cur.findActiveOuterLocked(outer) != null) {
          // 이미 지금 받고 있는 책이면 그대로 끝까지 받고 열기만 연결한다.
          return cur.id;
        }
        // 대기열 안에 이미 있으면 맨 앞으로 옮기고, 없으면 맨 앞에 끼워 넣는다.
        boolean existed = false;
        Iterator<Target> it = cur.queue.iterator();
        while (it.hasNext()) {
          if (outer.equals(it.next().outerUrl())) {
            it.remove();
            existed = true;
            break;
          }
        }
        boolean hasFreeParallelSlot =
            cur.activeSlots.isEmpty()
                || (cur.activeSlots.size() < maxConcurrentFor(target)
                    && cur.allActiveSupportParallelLocked());
        if (hasFreeParallelSlot) {
          cur.ensureRecordLocked(target, true);
          cur.queue.addFirst(target);
          if (!existed) cur.totalPlanned++;
          if (cur.remainingLocked() > 1) cur.batchMode = true;
          if (!cur.waitingForNetwork || isNetworkReadyForDownload(appCtx, cur.bypassWifiOnly)) {
            cur.waitingForNetwork = false;
            dispatchWorkersLocked(appCtx, cur);
          }
          sid = cur.id;
        } else {
          // 동시 슬롯이 가득 차면 가장 뒤에 시작한 일반 받기 1개를 뒤로 미루고, 새로 누른 책을 즉시 먼저 받는다.
          ActiveSlot victim = null;
          for (int i = cur.activeSlots.size() - 1; i >= 0; i--) {
            ActiveSlot candidate = cur.activeSlots.get(i);
            if (!candidate.preempted) {
              victim = candidate;
              break;
            }
          }
          cur.ensureRecordLocked(target, true);
          if (victim != null) {
            victim.record.state = STATE_QUEUED;
            victim.record.speedText = "";
            cur.queue.addFirst(victim.target);
            cur.queue.addFirst(target);
            cur.batchMode = true;
            if (!existed) cur.totalPlanned++;
            victim.preempted = true;
            cancelToPreempt = victim.cancel;
          } else {
            cur.queue.addFirst(target);
            if (!existed) cur.totalPlanned++;
            if (cur.remainingLocked() > 1) cur.batchMode = true;
          }
          sid = cur.id;
        }
      } else {
        Session fresh = createSessionLocked(Collections.singletonList(target), false, target.bookId);
        fresh.bypassWifiOnly = bypassWifiOnce;
        toStart = fresh;
        sid = fresh.id;
      }
    }
    if (cancelToPreempt != null) {
      RemoteBooks.Cancel c = cancelToPreempt;
      c.markCancelled();
      EXECUTOR.execute(c::cancel);
    }
    if (toStart != null) launchSession(appCtx, toStart);
    return sid;
  }

  /** 미리 받기: 이미 받기가 진행 중이면 취소하지 않고 대기열(FIFO)에 추가하며 여유 병렬 슬롯이 있으면 즉시 시작한다. */
  static EnqueueResult enqueueBatch(Context ctx, List<Target> targets) {
    return enqueueBatch(ctx, targets, false);
  }

  static EnqueueResult enqueueBatch(Context ctx, List<Target> targets, boolean bypassWifiOnce) {
    if (targets == null || targets.isEmpty()) return new EnqueueResult(0, 0, false);
    Context appCtx = ctx.getApplicationContext();
    Session toStart = null;
    int sid = 0;
    int added = 0;
    boolean appended = false;
    synchronized (LOCK) {
      Session cur = active;
      if (cur != null && cur.running && !cur.stopAll) {
        if (bypassWifiOnce) cur.bypassWifiOnly = true;
        cur.batchMode = true;
        lastValidSessionId = cur.id;
        for (Target t : targets) {
          if (RemoteBooks.has(appCtx, t.url)) continue;
          if (!cur.containsOuterLocked(t.outerUrl())) {
            cur.ensureRecordLocked(t, false);
            cur.queue.addLast(t);
            cur.totalPlanned++;
            added++;
          }
        }
        sid = cur.id;
        appended = true;
        if (added > 0) {
          if (!cur.waitingForNetwork || isNetworkReadyForDownload(appCtx, cur.bypassWifiOnly)) {
            cur.waitingForNetwork = false;
            dispatchWorkersLocked(appCtx, cur);
          }
          DownloadService svc = instance;
          if (svc != null) svc.updateNotification(cur);
        }
      } else {
        List<Target> deduped = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Target t : targets) {
          if (RemoteBooks.has(appCtx, t.url)) continue;
          if (seen.add(t.outerUrl())) deduped.add(t);
        }
        if (!deduped.isEmpty()) {
          toStart = createSessionLocked(deduped, true, 0L);
          toStart.bypassWifiOnly = bypassWifiOnce;
          sid = toStart.id;
          added = deduped.size();
        }
      }
    }
    if (toStart != null) launchSession(appCtx, toStart);
    return new EnqueueResult(sid, added, appended);
  }

  static int startBatch(Context ctx, List<Target> targets) {
    return enqueueBatch(ctx, targets).sessionId;
  }

  private static Session createSessionLocked(List<Target> targets, boolean batch, long openBookId) {
    int sid = NEXT_ID.getAndIncrement();
    Session session = new Session(sid, batch, openBookId);
    if (openBookId > 0 && !targets.isEmpty()) session.openBookOuterUrl = targets.get(0).outerUrl();
    for (Target t : targets) session.ensureRecordLocked(t, false);
    session.queue.addAll(targets);
    session.totalPlanned = targets.size();
    Target first = targets.get(0);
    String origin = WebDav.isPikPak(first.url) ? "PikPak" : "PC";
    session.notifTitle =
        batch
            ? (targets.size() > 1 ? "[0/" + targets.size() + "] " : "") + origin + "에서 미리 받는 중"
            : origin + "에서 받는 중";
    session.notifText = first.title.isEmpty() ? "다운로드 준비 중…" : first.title;
    session.bannerText = batch ? "다운로드 준비 중…" : "책을 여는 중…";
    active = session;
    lastSession = session;
    lastValidSessionId = sid;
    return session;
  }

  private static void ensureForegroundStarted(Context appCtx) {
    try {
      Intent in = new Intent(appCtx, DownloadService.class).setAction(ACTION_START);
      ContextCompat.startForegroundService(appCtx, in);
    } catch (Exception ignored) {
      // 테스트 환경이나 OS 제약 시에도 앱 내부 백그라운드 스레드로 계속 실행한다.
    }
  }

  private static void launchSession(Context appCtx, Session session) {
    ensureForegroundStarted(appCtx);
    ensureNetworkMonitor(appCtx);
    synchronized (LOCK) {
      if (active == session && session.running && !session.stopAll) {
        if (!isNetworkReadyForDownload(appCtx, session.bypassWifiOnly)
            && isAutoResumeEnabled(appCtx)) {
          session.waitingForNetwork = true;
          String waitMsg = networkWaitMessage(appCtx, session.bypassWifiOnly);
          session.bannerText = waitMsg;
          session.notifTitle = waitMsg;
          session.notifText = "연결되면 자동으로 이어서 받습니다";
          Listener l = listener;
          if (l != null) l.onDownloadProgress(session.id, waitMsg);
        } else {
          dispatchWorkersLocked(appCtx, session);
        }
      }
    }
  }

  private static void dispatchWorkersLocked(Context appCtx, Session session) {
    while (session.running && !session.stopAll && active == session && !session.queue.isEmpty()) {
      Target next = session.queue.peekFirst();
      if (next == null) break;
      int maxConc = maxConcurrentFor(next);
      boolean canStart =
          session.activeSlots.isEmpty()
              || (session.activeSlots.size() < maxConc && session.allActiveSupportParallelLocked());
      if (!canStart) break;
      session.queue.pollFirst();
      ItemRecord rec = session.ensureRecordLocked(next, false);
      rec.state = STATE_DOWNLOADING;
      rec.speed.reset();
      rec.speedText = "";
      ActiveSlot slot = new ActiveSlot(next, rec, new RemoteBooks.Cancel());
      session.activeSlots.add(slot);
      session.runningWorkers++;
      EXECUTOR.execute(() -> runSlot(appCtx, session, slot));
    }
  }

  /** 화면 이동·뒤로가기·다른 책 열기 시 자동 열기 예약만 해제하고 진행 중인 다운로드는 백그라운드 보관으로 계속 유지한다. */
  static void detachAutoOpen() {
    synchronized (LOCK) {
      pendingOpenBookId = 0L;
      if (active != null && active.running && !active.stopAll) {
        active.openBookId = 0L;
        active.openBookOuterUrl = "";
        active.batchMode = true;
      }
    }
  }

  static void cancelActive(Context ctx) {
    Session prev;
    List<RemoteBooks.Cancel> toCancel = Collections.emptyList();
    boolean stillWorking;
    synchronized (LOCK) {
      prev = active;
      pendingOpenBookId = 0L;
      lastValidSessionId = 0;
      if (prev != null) {
        prev.stopAll = true;
        prev.running = false;
        prev.queue.clear();
        for (ItemRecord r : prev.history) {
          if (r.state == STATE_QUEUED || r.state == STATE_DOWNLOADING) {
            r.state = STATE_CANCELLED;
            r.speedText = "";
          }
        }
        if (!prev.activeSlots.isEmpty()) {
          toCancel = new ArrayList<>(prev.activeSlots.size());
          for (ActiveSlot slot : prev.activeSlots) toCancel.add(slot.cancel);
          prev.activeSlots.clear();
        }
        active = null;
      }
      LOCK.notifyAll();
      stillWorking = isAnyWorkRunningLocked();
    }
    releaseNetworkMonitor();
    for (RemoteBooks.Cancel c : toCancel) {
      c.markCancelled();
      EXECUTOR.execute(c::cancel);
    }
    DownloadService svc = instance;
    if (svc != null) {
      if (!stillWorking) svc.stopForegroundClean();
      else svc.refreshActiveNotification();
    }
    Listener l = listener;
    if (l != null && prev != null) l.onDownloadCancelled(prev.id);
  }

  private static void updateSessionProgress(Session session, ActiveSlot slot, long done, long total) {
    long prevDone = slot.lastReportedDone;
    long delta = done > prevDone ? done - prevDone : 0L;
    slot.lastReportedDone = done;
    slot.doneBytes = done;
    slot.totalBytes = total;
    long now = System.currentTimeMillis();
    String itemRate = slot.record.speed.record(delta, now);
    String totalRate = session.totalSpeed.record(delta, now);
    int itemPct = total > 0 ? (int) Math.min(100, done * 100 / total) : 0;
    slot.record.doneBytes = done;
    slot.record.totalBytes = total;
    slot.record.percent = itemPct;
    slot.record.speedText = itemRate;
    session.totalSpeedText = totalRate;

    int activeCount;
    int completed;
    int totalPlanned;
    long sumDone = 0L;
    long sumTotal = 0L;
    String firstTitle = "";
    String origin = WebDav.isPikPak(slot.target.url) ? "PikPak" : "PC";
    boolean openingActive = false;
    boolean batchMode;
    synchronized (LOCK) {
      if (active != session || session.stopAll || !session.running) return;
      activeCount = session.activeSlots.size();
      completed = session.completedCount;
      totalPlanned = Math.max(completed + activeCount, session.totalPlanned);
      batchMode = session.batchMode;
      for (int i = 0; i < activeCount; i++) {
        ActiveSlot s = session.activeSlots.get(i);
        sumDone += Math.max(0L, s.doneBytes);
        sumTotal += Math.max(0L, s.totalBytes);
        if (i == 0) {
          firstTitle = s.target.title;
          origin = WebDav.isPikPak(s.target.url) ? "PikPak" : "PC";
        }
        if (session.openBookId > 0
            && (s.target.bookId == session.openBookId
                || (!session.openBookOuterUrl.isEmpty()
                    && s.target.outerUrl().equals(session.openBookOuterUrl)))) {
          openingActive = true;
        }
      }
    }
    if (activeCount <= 0) return;
    int pct = sumTotal > 0 ? (int) Math.min(100, sumDone * 100 / sumTotal) : 0;
    String actionLabel =
        openingActive && activeCount == 1 ? "받는 중" : (batchMode ? "미리 받는 중" : "받는 중");
    String banner;
    if (activeCount > 1) {
      banner =
          activeCount
              + "권 동시 · 완료 "
              + completed
              + "/"
              + totalPlanned
              + (totalRate.isEmpty() ? "" : " · 총 " + totalRate);
    } else if (totalPlanned > 1) {
      banner =
          "완료 "
              + completed
              + "/"
              + totalPlanned
              + " · "
              + pct
              + "%"
              + (totalRate.isEmpty() ? "" : " · " + totalRate);
    } else {
      banner = "받는 중 " + pct + "%" + (totalRate.isEmpty() ? "" : " · " + totalRate);
    }
    String prefix =
        activeCount > 1
            ? "[완료 " + completed + "/" + totalPlanned + " · " + activeCount + "권 동시] "
            : (totalPlanned > 1 ? "[완료 " + completed + "/" + totalPlanned + "] " : "");
    String titlePart =
        activeCount > 1
            ? (firstTitle.isEmpty()
                    ? activeCount + "권 동시"
                    : firstTitle + " 외 " + (activeCount - 1) + "권")
                + " · "
            : (firstTitle.isEmpty() ? "" : firstTitle + " · ");
    String ratePart =
        totalRate.isEmpty() ? "" : (" · " + (activeCount > 1 ? "총 " : "") + totalRate);
    String nText =
        titlePart + pct + "% (" + (sumDone >> 20) + "/" + (sumTotal >> 20) + "MB)" + ratePart;
    session.notifTitle = prefix + origin + "에서 " + actionLabel;
    session.percent = pct;
    session.bannerText = banner;
    session.notifText = nText;
    Listener l = listener;
    if (l != null && active == session) l.onDownloadProgress(session.id, banner);
    if (now - session.lastNotifAt >= 350) {
      session.lastNotifAt = now;
      DownloadService svc = instance;
      if (svc != null && active == session) svc.updateNotification(session);
    }
  }

  private static void runSlot(Context appCtx, Session session, ActiveSlot slot) {
    Target t = slot.target;
    boolean saved = false;
    boolean openNow = false;
    long savedOpenBookId = t.bookId;
    Exception itemFailure = null;
    try {
      long waitUntil = slot.record.retryNotBeforeAt;
      while (waitUntil > System.currentTimeMillis()) {
        if (session.stopAll
            || !session.running
            || slot.cancel.isCancelled()
            || active != session) {
          throw new InterruptedIOException("취소");
        }
        try {
          Thread.sleep(Math.min(100L, waitUntil - System.currentTimeMillis()));
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          throw new InterruptedIOException("취소");
        }
      }
      if (RemoteBooks.has(appCtx, t.url)) {
        saved = true;
      } else {
        RemoteBooks.download(
            appCtx,
            t.url,
            t.auth,
            new RemoteBooks.Progress() {
              public void update(long done, long total) {
                updateSessionProgress(session, slot, done, total);
              }

              public boolean cancelled() {
                return session.stopAll
                    || !session.running
                    || slot.cancel.isCancelled()
                    || active != session;
              }
            },
            slot.cancel);
        saved = true;
      }
    } catch (InterruptedIOException interrupted) {
      // 선점(preempted) · 개별 취소(singleCancelled) · 네트워크 대기(pausedForNetwork) · 전체 취소 시에는 오류로 기록하지 않는다.
      if (!slot.preempted
          && !slot.singleCancelled
          && !slot.pausedForNetwork
          && !session.stopAll
          && active == session) {
        if (!session.bypassWifiOnly
            && isWifiOnlyEnabled(appCtx)
            && !isAutoResumeEnabled(appCtx)
            && !isWifiOrUnmetered(appCtx)) {
          itemFailure = new java.io.IOException("Wi-Fi 연결이 끊겨 다운로드를 중단했습니다.");
        } else {
          itemFailure = interrupted;
        }
      }
    } catch (Exception err) {
      if (!slot.pausedForNetwork) itemFailure = err;
    }

    boolean notifySaved = false;
    boolean finishNow = false;
    boolean enteredWait = false;
    String waitBanner = null;
    int completed = 0;
    long openId = 0L;
    boolean batch = false;
    boolean stillWorking = false;
    List<String> failedCopy = Collections.emptyList();
    Exception firstErrCopy = null;

    synchronized (LOCK) {
      session.activeSlots.remove(slot);
      session.runningWorkers = Math.max(0, session.runningWorkers - 1);
      boolean sessionAlive = (active == session && !session.stopAll && session.running);
      if (saved && sessionAlive && !slot.singleCancelled) {
        long sz = slot.totalBytes > 0 ? slot.totalBytes : RemoteBooks.file(appCtx, t.url).length();
        slot.record.doneBytes = sz;
        slot.record.totalBytes = sz;
        slot.record.percent = 100;
        slot.record.speedText = "";
        slot.record.state = STATE_DONE;
        session.completedCount++;
        boolean matchesOpen =
            session.openBookId > 0
                && (t.bookId == session.openBookId
                    || (!session.openBookOuterUrl.isEmpty()
                        && t.outerUrl().equals(session.openBookOuterUrl)));
        if (matchesOpen) {
          openNow = true;
          savedOpenBookId = session.openBookId;
          session.openBookId = 0L;
          session.openBookOuterUrl = "";
        }
        notifySaved = true;
      } else if (slot.pausedForNetwork && sessionAlive && !slot.singleCancelled) {
        slot.record.state = STATE_QUEUED;
        slot.record.speedText = "";
        slot.record.errorText = "";
        slot.record.autoRetries = 0;
        slot.record.retryNotBeforeAt = 0L;
        slot.record.speed.reset();
        WebDav.forgetDirect(t.outerUrl());
        if (!session.containsOuterLocked(t.outerUrl())) {
          session.queue.addFirst(t);
        }
      } else if (itemFailure != null && sessionAlive && !slot.singleCancelled) {
        if (isAutoResumeEnabled(appCtx)
            && isTransientDownloadError(itemFailure)
            && !isNetworkReadyForDownload(appCtx, session.bypassWifiOnly)) {
          // 네트워크 단절·Wi-Fi 이탈 시 실패 대신 대기 상태로 보류하고 복구 시 자동 재개한다.
          slot.record.state = STATE_QUEUED;
          slot.record.speedText = "";
          slot.record.errorText = "";
          slot.record.autoRetries = 0;
          slot.record.retryNotBeforeAt = 0L;
          slot.record.speed.reset();
          WebDav.forgetDirect(t.outerUrl());
          session.queue.addFirst(t);
          session.waitingForNetwork = true;
          String waitMsg = networkWaitMessage(appCtx, session.bypassWifiOnly);
          session.bannerText = waitMsg;
          session.notifTitle = waitMsg;
          session.notifText = "연결되면 자동으로 이어서 받습니다";
          enteredWait = true;
          waitBanner = waitMsg;
        } else if (slot.record.autoRetries < 1 && isTransientDownloadError(itemFailure)) {
          // 일시적 스트림·연결 끊김은 대기열 끝으로 보내 새 CDN 직링크로 1회 자동 이어받기한다.
          slot.record.autoRetries++;
          slot.record.state = STATE_QUEUED;
          slot.record.speedText = "";
          slot.record.errorText = "";
          slot.record.speed.reset();
          slot.record.retryNotBeforeAt =
              System.currentTimeMillis() + Math.max(0L, autoRetryCooldownMs);
          WebDav.forgetDirect(t.outerUrl());
          session.queue.addLast(t);
        } else {
          slot.record.state = STATE_FAILED;
          slot.record.speedText = "";
          slot.record.errorText = Library.reason(itemFailure);
          if (session.openBookId > 0
              && (t.bookId == session.openBookId
                  || (!session.openBookOuterUrl.isEmpty()
                      && t.outerUrl().equals(session.openBookOuterUrl)))) {
            session.openBookId = 0L;
            session.openBookOuterUrl = "";
          }
          if (session.firstItemError == null) session.firstItemError = itemFailure;
          String label = t.title.isEmpty() ? "항목" : t.title;
          session.failedItems.add(label + ": " + Library.reason(itemFailure));
        }
      }
      if (sessionAlive) {
        if (!session.waitingForNetwork) {
          dispatchWorkersLocked(appCtx, session);
        }
        if (session.runningWorkers == 0 && session.queue.isEmpty() && !session.waitingForNetwork) {
          finishNow = true;
          session.running = false;
          active = null;
          LOCK.notifyAll();
          completed = session.completedCount;
          openId = session.openBookId;
          batch = session.batchMode;
          failedCopy = new ArrayList<>(session.failedItems);
          firstErrCopy = session.firstItemError;
          stillWorking = isAnyWorkRunningLocked();
        }
      }
    }

    if (enteredWait) {
      ensureNetworkMonitor(appCtx);
      DownloadService svc = instance;
      if (svc != null) {
        svc.releaseWakeLock();
        svc.updateNotification(session);
      }
      Listener l = listener;
      if (l != null && waitBanner != null) l.onDownloadProgress(session.id, waitBanner);
    }

    if (notifySaved) {
      if (RemoteBooks.isStorageLimitEnabled(appCtx)) {
        final String keepOuter = t.outerUrl();
        EXECUTOR.execute(
            () -> {
              long limitBytes = RemoteBooks.storageLimitGb(appCtx) * (1L << 30);
              try (Library lib = new Library(appCtx)) {
                RemoteBooks.EvictResult ev =
                    RemoteBooks.enforceStorageLimit(
                        appCtx, lib, limitBytes, Collections.singleton(keepOuter));
                if (ev.deletedCount > 0) pendingRefresh = true;
              } catch (Exception ignored) {
              }
            });
      }
      notifyBookSaved(session, savedOpenBookId, openNow);
    }
    if (!finishNow) return;

    releaseNetworkMonitor();

    pendingRefresh = true;
    DownloadService svc = instance;
    if (svc != null) {
      if (!stillWorking) svc.stopForegroundClean();
      else svc.refreshActiveNotification();
    }

    Listener l = listener;
    if (!failedCopy.isEmpty() && completed == 0 && firstErrCopy != null) {
      if (firstErrCopy instanceof InterruptedIOException) {
        if (l != null) l.onDownloadCancelled(session.id);
      } else if (l != null) {
        l.onDownloadFailed(session.id, firstErrCopy, batch);
      } else {
        postFailureNotification(appCtx, session, Library.reason(firstErrCopy));
      }
      return;
    }
    if (l != null) {
      l.onDownloadFinished(session.id, openId, completed, batch);
      if (!failedCopy.isEmpty()) {
        String summary =
            completed
                + "권 저장 완료, "
                + failedCopy.size()
                + "권 실패:\n"
                + android.text.TextUtils.join("\n", failedCopy);
        l.onDownloadFailed(session.id, new java.io.IOException(summary), true);
      }
    } else {
      if (!batch && openId > 0) pendingOpenBookId = openId;
      postCompletionNotification(appCtx, session, completed);
    }
  }

  private static void notifyBookSaved(Session session, long bookId, boolean openNow) {
    pendingRefresh = true;
    Listener l = listener;
    if (l != null && isCurrentSession(session.id)) {
      l.onDownloadBookSaved(session.id, bookId, openNow);
    } else if (openNow) {
      pendingOpenBookId = bookId;
    }
  }

  private static void ensureChannel(Context ctx) {
    NotificationManager nm = (NotificationManager) ctx.getSystemService(NOTIFICATION_SERVICE);
    if (nm == null) return;
    if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
    NotificationChannel ch =
        new NotificationChannel(CHANNEL_ID, "원격 책 다운로드", NotificationManager.IMPORTANCE_LOW);
    ch.setDescription("PC·PikPak 원격 폴더에서 책을 백그라운드로 내려받을 때 진행 상태를 표시합니다.");
    ch.setShowBadge(false);
    nm.createNotificationChannel(ch);
  }

  private static PendingIntent openAppIntent(Context ctx) {
    Intent open =
        new Intent(ctx, Main.class)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    return PendingIntent.getActivity(
        ctx, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
  }

  private static PendingIntent cancelServiceIntent(Context ctx) {
    Intent cancel = new Intent(ctx, DownloadService.class).setAction(ACTION_CANCEL);
    return PendingIntent.getService(
        ctx, 1, cancel, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
  }

  private static Notification buildProgressNotification(Context ctx, Session s) {
    ensureChannel(ctx);
    String title = s != null ? s.notifTitle : "원격 책 받는 중";
    String text = s != null ? s.notifText : "다운로드 준비 중…";
    int pct = s != null ? s.percent : 0;
    Notification.Builder b =
        new Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.icon_remote)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(ctx))
            .setProgress(100, pct, pct <= 0)
            .addAction(
                new Notification.Action.Builder(null, "취소", cancelServiceIntent(ctx)).build());
    if (Build.VERSION.SDK_INT >= 31) {
      b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
    }
    return b.build();
  }

  private static void postCompletionNotification(Context ctx, Session s, int completed) {
    try {
      ensureChannel(ctx);
      NotificationManager nm = (NotificationManager) ctx.getSystemService(NOTIFICATION_SERVICE);
      if (nm == null) return;
      String title = s.batchMode ? "미리 받기 완료" : "다운로드 완료";
      String body =
          completed > 1
              ? completed + "개 파일을 휴대폰 보관함에 저장했습니다."
              : "휴대폰 보관함에 저장했습니다. 눌러서 바로 읽으세요.";
      Notification n =
          new Notification.Builder(ctx, CHANNEL_ID)
              .setSmallIcon(R.drawable.icon_remote)
              .setContentTitle(title)
              .setContentText(body)
              .setAutoCancel(true)
              .setContentIntent(openAppIntent(ctx))
              .build();
      nm.notify(DONE_NOTIF_ID, n);
    } catch (Exception ignored) {
    }
  }

  private static void postFailureNotification(Context ctx, Session s, String reason) {
    try {
      ensureChannel(ctx);
      NotificationManager nm = (NotificationManager) ctx.getSystemService(NOTIFICATION_SERVICE);
      if (nm == null) return;
      Notification n =
          new Notification.Builder(ctx, CHANNEL_ID)
              .setSmallIcon(R.drawable.icon_remote)
              .setContentTitle("다운로드 중단됨")
              .setContentText(reason + " (다시 누르면 이어서 받습니다)")
              .setAutoCancel(true)
              .setContentIntent(openAppIntent(ctx))
              .build();
      nm.notify(DONE_NOTIF_ID, n);
    } catch (Exception ignored) {
    }
  }

  private static Notification buildActiveNotification(Context ctx) {
    Session s = active;
    if (s != null && s.running) return buildProgressNotification(ctx, s);
    if (scanRunning) return buildScanNotification(ctx);
    return buildProgressNotification(ctx, null);
  }

  private static Notification buildScanNotification(Context ctx) {
    ensureChannel(ctx);
    int total = scanTotal, done = scanDone;
    Notification.Builder b =
        new Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.icon_remote)
            .setContentTitle("책과 표지 확인 중")
            .setContentText(scanNotifText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(ctx))
            .setProgress(Math.max(1, total), Math.max(0, done), total <= 0);
    if (Build.VERSION.SDK_INT >= 31) {
      b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
    }
    return b.build();
  }

  private static void postScanCompletionNotification(Context ctx, boolean ok) {
    try {
      ensureChannel(ctx);
      NotificationManager nm = (NotificationManager) ctx.getSystemService(NOTIFICATION_SERVICE);
      if (nm == null) return;
      Notification n =
          new Notification.Builder(ctx, CHANNEL_ID)
              .setSmallIcon(R.drawable.icon_remote)
              .setContentTitle(ok ? "책과 표지 확인 완료" : "폴더 확인 중 오류 발생")
              .setContentText(ok ? "서재 목록이 최신 상태로 업데이트되었습니다." : "앱을 열어 자세한 내용을 확인하세요.")
              .setAutoCancel(true)
              .setContentIntent(openAppIntent(ctx))
              .build();
      nm.notify(SCAN_DONE_NOTIF_ID, n);
    } catch (Exception ignored) {
    }
  }

  private void refreshActiveNotification() {
    try {
      NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
      if (nm != null) nm.notify(NOTIF_ID, buildActiveNotification(this));
    } catch (Exception ignored) {
    }
  }

  private void updateNotification(Session s) {
    if (s != null && !s.waitingForNetwork) renewWakeLockIfNeeded();
    try {
      NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
      if (nm != null) nm.notify(NOTIF_ID, buildProgressNotification(this, s));
    } catch (Exception ignored) {
    }
  }

  private void acquireWakeLock() {
    try {
      if (wakeLock == null) {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
          wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ccomics:download");
          wakeLock.setReferenceCounted(false);
        }
      }
      if (wakeLock != null) {
        wakeLock.acquire(30L * 60L * 1000L);
        wakeLockAcquiredAt = System.currentTimeMillis();
      }
    } catch (Exception ignored) {
    }
  }

  private void renewWakeLockIfNeeded() {
    if (wakeLock == null || !wakeLock.isHeld()
        || System.currentTimeMillis() - wakeLockAcquiredAt >= 20L * 60L * 1000L) {
      acquireWakeLock();
    }
  }

  private void releaseWakeLock() {
    try {
      if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
      wakeLockAcquiredAt = 0L;
    } catch (Exception ignored) {
    }
  }

  private void stopForegroundClean() {
    releaseNetworkMonitor();
    releaseWakeLock();
    try {
      stopForeground(STOP_FOREGROUND_REMOVE);
    } catch (Exception ignored) {
    }
    stopSelf();
  }

  @Override
  public void onCreate() {
    super.onCreate();
    instance = this;
    ensureChannel(this);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    String action = intent != null ? intent.getAction() : null;
    if (ACTION_CANCEL.equals(action)) {
      cancelActive(this);
      return START_NOT_STICKY;
    }
    boolean hasWork;
    synchronized (LOCK) {
      hasWork = isAnyWorkRunningLocked();
    }
    Notification n = buildActiveNotification(this);
    if (Build.VERSION.SDK_INT >= 29) {
      startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    } else {
      startForeground(NOTIF_ID, n);
    }
    if (!hasWork) {
      stopForegroundClean();
      return START_NOT_STICKY;
    }
    acquireWakeLock();
    return START_NOT_STICKY;
  }

  @Override
  public void onTimeout(int startId, int fgsType) {
    // Android 15(API 35) dataSync 6시간 한도 도달 시 스캔·다운로드 모두 중단하고 즉시 서비스를 종료한다.
    scanCancelled.set(true);
    synchronized (LOCK) {
      scanningIds.clear();
      scanRunning = false;
      scanBanner = "";
      scanDone = 0;
      scanTotal = 0;
      LOCK.notifyAll();
    }
    cancelActive(this);
    stopForegroundClean();
  }

  @Override
  public void onDestroy() {
    releaseNetworkMonitor();
    releaseWakeLock();
    if (instance == this) instance = null;
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }
}
