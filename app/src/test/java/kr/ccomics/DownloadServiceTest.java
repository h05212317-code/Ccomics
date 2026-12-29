package kr.ccomics;

import static org.junit.Assert.*;

import android.app.Notification;
import android.content.Context;
import android.content.Intent;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowService;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class DownloadServiceTest {
  @Test
  public void continuesDownloadInBackgroundAndPromotesForegroundService() throws Exception {
    byte[] bytes = new byte[3_000_000];
    new Random(21).nextBytes(bytes);
    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            return RemoteBooksTest.range(bytes, r, 512_000);
          }
        });
    s.start();
    Context ctx = RuntimeEnvironment.getApplication();
    RemoteBooks.clear(ctx);
    RemoteBooks.testAllowNonZipForTest = true;
    DownloadService.setListener(null);
    String url = s.url("/pikpak/bg-vol.zip").toString();
    try {
      // 앱이 백그라운드(listener == null) 상태여도 다운로드가 끝까지 완료되고 pendingOpenBookId가 기록된다.
      int sid = DownloadService.startSingle(ctx, new DownloadService.Target(42L, url, "테스트 1권", ""));
      assertTrue(sid > 0);

      ServiceController<DownloadService> ctrl =
          Robolectric.buildService(
              DownloadService.class,
              new Intent(ctx, DownloadService.class).setAction(DownloadService.ACTION_START));
      ctrl.create().startCommand(0, 1);
      ShadowService shadowSvc = Shadows.shadowOf(ctrl.get());
      Notification notif = shadowSvc.getLastForegroundNotification();
      assertNotNull("foreground notification should be started", notif);

      long deadline = System.currentTimeMillis() + 10_000;
      while (DownloadService.isRunning() && System.currentTimeMillis() < deadline) {
        Thread.sleep(30);
      }
      assertFalse(DownloadService.isRunning());
      assertTrue(RemoteBooks.has(ctx, url));
      assertEquals(42L, DownloadService.consumePendingOpenBookId());
      assertTrue(DownloadService.consumePendingRefresh());
      ctrl.destroy();
    } finally {
      RemoteBooks.testAllowNonZipForTest = false;
      DownloadService.cancelActive(ctx);
      RemoteBooks.clear(ctx);
      s.shutdown();
    }
  }

  @Test
  public void cancelActionStopsActiveBackgroundDownloadImmediately() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            try {
              release.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            return new MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-0/10485760")
                .setBody("a");
          }
        });
    s.start();
    Context ctx = RuntimeEnvironment.getApplication();
    RemoteBooks.clear(ctx);
    DownloadService.setListener(null);
    String url = s.url("/pikpak/stalled-bg.zip").toString();
    try {
      DownloadService.startSingle(ctx, new DownloadService.Target(99L, url, "느린 책", ""));
      assertTrue(DownloadService.isRunning());

      ServiceController<DownloadService> ctrl =
          Robolectric.buildService(
              DownloadService.class,
              new Intent(ctx, DownloadService.class).setAction(DownloadService.ACTION_CANCEL));
      ctrl.create().startCommand(0, 1);
      assertFalse(DownloadService.isRunning());
      assertFalse(RemoteBooks.has(ctx, url));
      ctrl.destroy();
    } finally {
      release.countDown();
      DownloadService.cancelActive(ctx);
      RemoteBooks.clear(ctx);
      s.shutdown();
    }
  }

  @Test
  public void enqueueBatchAppendsInsteadOfCancellingActiveDownload() throws Exception {
    byte[] bytes5 = new byte[2_500_000];
    byte[] bytes6 = new byte[2_500_000];
    new Random(51).nextBytes(bytes5);
    new Random(61).nextBytes(bytes6);
    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            byte[] src = r.getPath().contains("vol5") ? bytes5 : bytes6;
            return RemoteBooksTest.range(src, r, 128_000);
          }
        });
    s.start();
    Context ctx = RuntimeEnvironment.getApplication();
    RemoteBooks.clear(ctx);
    RemoteBooks.testAllowNonZipForTest = true;
    DownloadService.setListener(null);
    String u5 = s.url("/pikpak/vol5.zip").toString();
    String u6 = s.url("/pikpak/vol6.zip").toString();
    try {
      DownloadService.EnqueueResult r5 =
          DownloadService.enqueueBatch(
              ctx, Collections.singletonList(new DownloadService.Target(5L, u5, "5권", "")));
      assertEquals(1, r5.addedCount);
      assertFalse(r5.appended);

      // 5권이 내려받아지는 도중에 6권을 추가하면 5권을 취소하지 않고 대기열에 이어 붙는다.
      Thread.sleep(100);
      DownloadService.EnqueueResult r6 =
          DownloadService.enqueueBatch(
              ctx, Collections.singletonList(new DownloadService.Target(6L, u6, "6권", "")));
      assertTrue(r6.appended);
      assertEquals(1, r6.addedCount);
      assertEquals(r5.sessionId, r6.sessionId);

      long deadline = System.currentTimeMillis() + 15_000;
      while (DownloadService.isRunning() && System.currentTimeMillis() < deadline) {
        Thread.sleep(40);
      }
      assertFalse(DownloadService.isRunning());
      assertTrue("vol5 should complete without being cancelled", RemoteBooks.has(ctx, u5));
      assertTrue("vol6 should also complete from queue", RemoteBooks.has(ctx, u6));
    } finally {
      RemoteBooks.testAllowNonZipForTest = false;
      DownloadService.cancelActive(ctx);
      RemoteBooks.clear(ctx);
      s.shutdown();
    }
  }

  @Test
  public void detachAutoOpenAndSecondSingleKeepFirstDownloadRunningToCompletion() throws Exception {
    byte[] bytes1 = new byte[2_200_000];
    byte[] bytes2 = new byte[2_200_000];
    new Random(71).nextBytes(bytes1);
    new Random(72).nextBytes(bytes2);
    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            byte[] src = r.getPath().contains("first") ? bytes1 : bytes2;
            return RemoteBooksTest.range(src, r, 128_000);
          }
        });
    s.start();
    Context ctx = RuntimeEnvironment.getApplication();
    RemoteBooks.clear(ctx);
    RemoteBooks.testAllowNonZipForTest = true;
    DownloadService.setListener(null);
    String u1 = s.url("/pikpak/first.zip").toString();
    String u2 = s.url("/pikpak/second.zip").toString();
    try {
      // 1) 단일 다운로드 시작 후 detachAutoOpen 호출(뒤로가기·다른 책 열기 상황) -> 자동 열기만 해제되고 파일은 끝까지 보관됨
      int sid = DownloadService.startSingle(ctx, new DownloadService.Target(11L, u1, "1권", ""));
      assertTrue(sid > 0);
      DownloadService.detachAutoOpen();
      assertFalse(DownloadService.isWaitingToOpen());
      assertTrue(DownloadService.isRunning());

      // 2) 그 와중에 다른 원격 책을 직접 눌러도(startSingle) 1권을 버리지 않고 2권 우선 후 1권도 끝까지 완료됨
      int sid2 = DownloadService.startSingle(ctx, new DownloadService.Target(12L, u2, "2권", ""));
      assertEquals(sid, sid2);

      long deadline = System.currentTimeMillis() + 15_000;
      while (DownloadService.isRunning() && System.currentTimeMillis() < deadline) {
        Thread.sleep(40);
      }
      assertFalse(DownloadService.isRunning());
      assertTrue("first volume should still finish caching", RemoteBooks.has(ctx, u1));
      assertTrue("second volume should also finish caching", RemoteBooks.has(ctx, u2));
      assertEquals(12L, DownloadService.consumePendingOpenBookId());
    } finally {
      RemoteBooks.testAllowNonZipForTest = false;
      DownloadService.cancelActive(ctx);
      RemoteBooks.clear(ctx);
      s.shutdown();
    }
  }

  @Test
  public void backgroundScanCompletesInForegroundServiceWithoutActivityListener() throws Exception {
    android.graphics.Bitmap bmp =
        android.graphics.Bitmap.createBitmap(16, 24, android.graphics.Bitmap.Config.ARGB_8888);
    java.io.ByteArrayOutputStream png = new java.io.ByteArrayOutputStream();
    bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, png);
    bmp.recycle();
    java.io.ByteArrayOutputStream sink = new java.io.ByteArrayOutputStream();
    try (org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream zos =
        new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(sink)) {
      BundleTest.put(zos, "001.png", png.toByteArray(), true);
    }
    byte[] zipBytes = sink.toByteArray();
    String auth = WebDav.auth("u", "p");
    MockWebServer s = WebDavTest.server(zipBytes, auth);
    Context ctx = RuntimeEnvironment.getApplication();
    WebDav.Cache.clear(ctx);
    DownloadService.setScanListener(null);
    DownloadService.consumePendingScanRefresh();
    try (Library lib = new Library(ctx)) {
      String root = s.url("/ccomics/").toString();
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(1,?,'u','')", root);
      lib.httpAuths.put(1L, auth);

      List<Long> started = DownloadService.enqueueScan(ctx, lib, Collections.singletonList(1L));
      assertEquals(1, started.size());

      ServiceController<DownloadService> ctrl =
          Robolectric.buildService(
              DownloadService.class,
              new Intent(ctx, DownloadService.class).setAction(DownloadService.ACTION_START));
      ctrl.create().startCommand(0, 1);
      assertNotNull(Shadows.shadowOf(ctrl.get()).getLastForegroundNotification());

      long deadline = System.currentTimeMillis() + 10_000;
      while (DownloadService.isScanning() && System.currentTimeMillis() < deadline) {
        Thread.sleep(30);
      }
      assertFalse(DownloadService.isScanning());
      assertTrue(DownloadService.consumePendingScanRefresh());
      assertEquals(1, lib.books().size());
      assertTrue(lib.coverFile(lib.books().get(0).id).isFile());
      ctrl.destroy();
    } finally {
      s.shutdown();
    }
  }

  @Test
  public void batchQueueContinuesRemainingVolumesAfterSingleItemFailure() throws Exception {
    byte[] bytes2 = new byte[1_200_000];
    byte[] bytes3 = new byte[1_200_000];
    new Random(81).nextBytes(bytes2);
    new Random(82).nextBytes(bytes3);
    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            if (r.getPath().contains("missing1")) return new MockResponse().setResponseCode(404);
            byte[] src = r.getPath().contains("ok2") ? bytes2 : bytes3;
            return RemoteBooksTest.range(src, r, 512_000);
          }
        });
    s.start();
    Context ctx = RuntimeEnvironment.getApplication();
    RemoteBooks.clear(ctx);
    RemoteBooks.testAllowNonZipForTest = true;
    DownloadService.setListener(null);
    String u1 = s.url("/pikpak/missing1.zip").toString();
    String u2 = s.url("/pikpak/ok2.zip").toString();
    String u3 = s.url("/pikpak/ok3.zip").toString();
    try {
      DownloadService.enqueueBatch(
          ctx,
          Arrays.asList(
              new DownloadService.Target(101L, u1, "실패권", ""),
              new DownloadService.Target(102L, u2, "성공권 2", ""),
              new DownloadService.Target(103L, u3, "성공권 3", "")));
      long deadline = System.currentTimeMillis() + 15_000;
      while (DownloadService.isRunning() && System.currentTimeMillis() < deadline) {
        Thread.sleep(30);
      }
      assertFalse(DownloadService.isRunning());
      assertFalse(RemoteBooks.has(ctx, u1));
      assertTrue("second volume should still succeed after first failed", RemoteBooks.has(ctx, u2));
      assertTrue("third volume should still succeed after first failed", RemoteBooks.has(ctx, u3));
    } finally {
      RemoteBooks.testAllowNonZipForTest = false;
      DownloadService.cancelActive(ctx);
      RemoteBooks.clear(ctx);
      s.shutdown();
    }
  }

  @Test
  public void pikpakBatchDownloadsMultipleBooksConcurrentlyWithFullConnections() throws Exception {
    assertEquals(
        DownloadService.PIKPAK_CONCURRENT_BOOKS,
        DownloadService.maxConcurrentFor(
            new DownloadService.Target(1L, "https://dav.pikpak.ai/Comics/a.zip", "a", "")));
    assertEquals(
        1,
        DownloadService.maxConcurrentFor(
            new DownloadService.Target(2L, "https://pc.ts.net/ccomics/a.zip", "a", "")));

    byte[][] payloads = new byte[4][];
    for (int i = 0; i < payloads.length; i++) {
      payloads[i] = new byte[4_200_000];
      new Random(90 + i).nextBytes(payloads[i]);
    }
    java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>
        inFlightPerBook = new java.util.concurrent.ConcurrentHashMap<>();
    Set<String> seenBooks = java.util.concurrent.ConcurrentHashMap.newKeySet();
    CountDownLatch threeBooksEntered = new CountDownLatch(3);
    CountDownLatch sixReqsEntered = new CountDownLatch(6);
    java.util.concurrent.atomic.AtomicInteger peakBooks = new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicInteger activeReqs = new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicInteger peakReqs = new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicReference<String> multiBanner =
        new java.util.concurrent.atomic.AtomicReference<>("");

    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            String path = r.getPath();
            int idx = path.contains("v0") ? 0 : path.contains("v1") ? 1 : path.contains("v2") ? 2 : 3;
            String key = "v" + idx;
            boolean isProbe = "bytes=0-0".equals(r.getHeader("Range"));
            int curReqs = activeReqs.incrementAndGet();
            peakReqs.accumulateAndGet(curReqs, Math::max);
            if (!isProbe) {
              inFlightPerBook
                  .computeIfAbsent(key, k -> new java.util.concurrent.atomic.AtomicInteger())
                  .incrementAndGet();
              if (seenBooks.add(key)) threeBooksEntered.countDown();
              sixReqsEntered.countDown();
              try {
                threeBooksEntered.await(2, TimeUnit.SECONDS);
                sixReqsEntered.await(2, TimeUnit.SECONDS);
              } catch (InterruptedException ignored) {
              }
              int activeBooksNow = 0;
              for (java.util.concurrent.atomic.AtomicInteger c : inFlightPerBook.values()) {
                if (c.get() > 0) activeBooksNow++;
              }
              peakBooks.accumulateAndGet(activeBooksNow, Math::max);
              peakReqs.accumulateAndGet(activeReqs.get(), Math::max);
            }
            try {
              return RemoteBooksTest.range(payloads[idx], r, 128_000);
            } finally {
              if (!isProbe) {
                java.util.concurrent.atomic.AtomicInteger c = inFlightPerBook.get(key);
                if (c != null) c.decrementAndGet();
              }
              activeReqs.decrementAndGet();
            }
          }
        });
    s.start();
    Context ctx = RuntimeEnvironment.getApplication();
    RemoteBooks.clear(ctx);
    RemoteBooks.testAllowNonZipForTest = true;
    DownloadService.testConcurrentOverride = 3;
    DownloadService.setListener(
        new DownloadService.Listener() {
          public void onDownloadProgress(int sessionId, String bannerText) {
            if (bannerText != null && bannerText.contains("권 동시")) {
              multiBanner.compareAndSet("", bannerText);
            }
          }

          public void onDownloadBookSaved(int sessionId, long bookId, boolean openNow) {}

          public void onDownloadFinished(int sessionId, long openBookId, int completedCount, boolean batch) {}

          public void onDownloadFailed(int sessionId, Exception error, boolean batch) {}

          public void onDownloadCancelled(int sessionId) {}
        });
    List<DownloadService.Target> targets = new ArrayList<>();
    for (int i = 0; i < payloads.length; i++) {
      targets.add(
          new DownloadService.Target(
              200L + i, s.url("/pikpak/v" + i + ".zip").toString(), "병렬 " + (i + 1) + "권", ""));
    }
    try {
      DownloadService.EnqueueResult res = DownloadService.enqueueBatch(ctx, targets);
      assertEquals(4, res.addedCount);
      long deadline = System.currentTimeMillis() + 25_000;
      while (DownloadService.isRunning() && System.currentTimeMillis() < deadline) {
        Thread.sleep(40);
      }
      assertFalse(DownloadService.isRunning());
      for (int i = 0; i < payloads.length; i++) {
        String u = targets.get(i).url;
        assertTrue("volume " + i + " should be saved", RemoteBooks.has(ctx, u));
        assertArrayEquals(
            payloads[i], java.nio.file.Files.readAllBytes(RemoteBooks.file(ctx, u).toPath()));
      }
      assertTrue("expected 3 concurrent books, peak=" + peakBooks.get(), peakBooks.get() >= 3);
      assertTrue("expected full parallel connections across books, peakReqs=" + peakReqs.get(), peakReqs.get() >= 6);
      assertTrue("expected multi-book banner text, got: " + multiBanner.get(), multiBanner.get().contains("권 동시"));
    } finally {
      RemoteBooks.testAllowNonZipForTest = false;
      DownloadService.testConcurrentOverride = 0;
      DownloadService.setListener(null);
      DownloadService.cancelActive(ctx);
      RemoteBooks.clear(ctx);
      s.shutdown();
    }
  }

  @Test
  public void queueSnapshotPreservesEnqueueOrderSingleCancelAndPopupRenders() throws Exception {
    byte[][] payloads = new byte[4][];
    for (int i = 0; i < payloads.length; i++) {
      payloads[i] = new byte[2_400_000];
      new Random(110 + i).nextBytes(payloads[i]);
    }
    CountDownLatch holdSecond = new CountDownLatch(1);
    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            String path = r.getPath();
            int idx = path.contains("q0") ? 0 : path.contains("q1") ? 1 : path.contains("q2") ? 2 : 3;
            boolean isProbe = "bytes=0-0".equals(r.getHeader("Range"));
            if (!isProbe && idx <= 2) {
              try {
                holdSecond.await(4, TimeUnit.SECONDS);
              } catch (InterruptedException ignored) {
              }
            }
            return RemoteBooksTest.range(payloads[idx], r, 256_000);
          }
        });
    s.start();
    Context ctx = RuntimeEnvironment.getApplication();
    RemoteBooks.clear(ctx);
    RemoteBooks.testAllowNonZipForTest = true;
    DownloadService.testConcurrentOverride = 3;
    List<DownloadService.Target> targets = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      targets.add(
          new DownloadService.Target(
              300L + i, s.url("/pikpak/q" + i + ".zip").toString(), "원피스 " + (i + 1) + "권", ""));
    }
    try {
      DownloadService.enqueueBatch(ctx, targets);
      Thread.sleep(120);
      DownloadService.QueueSnapshot snap = DownloadService.snapshot();
      assertNotNull(snap);
      assertTrue(snap.running);
      assertEquals(4, snap.items.size());
      // 추가 순서대로 앞순서가 위에 배치되어야 한다.
      for (int i = 0; i < 4; i++) {
        assertEquals("원피스 " + (i + 1) + "권", snap.items.get(i).title);
      }
      assertEquals(DownloadService.STATE_QUEUED, snap.items.get(3).state);

      // 팝업 박스 열기 · 닫기 렌더링 검증
      Main host = Robolectric.buildActivity(Main.class).get();
      host.prefs = host.getSharedPreferences("dl-popup-test", 0);
      host.frame = new android.widget.FrameLayout(host);
      host.setContentView(host.frame);
      host.theme();
      host.showDownloadQueuePopup();
      assertTrue(host.downloadPopupOpen);
      assertNotNull(host.downloadPopupScrim);
      assertEquals(4, host.downloadPopupList.getChildCount());
      host.onBackPressed();
      assertFalse(host.downloadPopupOpen);
      assertNull(host.downloadPopupScrim);

      // 대기 중인 4번째 책만 개별 취소하고 앞 3권은 끝까지 완료된다.
      assertTrue(DownloadService.cancelItem(ctx, targets.get(3).url));
      holdSecond.countDown();
      long deadline = System.currentTimeMillis() + 20_000;
      while (DownloadService.isRunning() && System.currentTimeMillis() < deadline) {
        Thread.sleep(40);
      }
      assertFalse(DownloadService.isRunning());
      assertTrue(RemoteBooks.has(ctx, targets.get(0).url));
      assertTrue(RemoteBooks.has(ctx, targets.get(1).url));
      assertTrue(RemoteBooks.has(ctx, targets.get(2).url));
      assertFalse(RemoteBooks.has(ctx, targets.get(3).url));
      DownloadService.QueueSnapshot doneSnap = DownloadService.snapshot();
      assertNotNull(doneSnap);
      assertFalse(doneSnap.running);
      assertEquals(3, doneSnap.doneCount);
      assertEquals(3, doneSnap.items.size());
    } finally {
      holdSecond.countDown();
      RemoteBooks.testAllowNonZipForTest = false;
      DownloadService.testConcurrentOverride = 0;
      DownloadService.setListener(null);
      DownloadService.cancelActive(ctx);
      RemoteBooks.clear(ctx);
      s.shutdown();
    }
  }

  @Test
  public void autoRetriesTransientStreamFailureAndSupportsManualRetry() throws Exception {
    byte[] bytes1 = new byte[1_600_000];
    byte[] bytes2 = new byte[1_200_000];
    new Random(131).nextBytes(bytes1);
    new Random(132).nextBytes(bytes2);
    java.util.concurrent.atomic.AtomicInteger flakyProbes =
        new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicBoolean manualRecovered =
        new java.util.concurrent.atomic.AtomicBoolean();
    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            String path = r.getPath();
            if (path.contains("flaky")) {
              if ("bytes=0-0".equals(r.getHeader("Range"))) {
                flakyProbes.incrementAndGet();
                return RemoteBooksTest.range(bytes1, r, 512_000);
              }
              // 첫 시도 동안은 조각마다 스트림 조기 종료를 일으키고, 자동 재시도(2번째 probe)부터 정상 응답한다.
              if (flakyProbes.get() <= 1) {
                return RemoteBooksTest.range(bytes1, r, 512_000)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY);
              }
              return RemoteBooksTest.range(bytes1, r, 512_000);
            }
            if (path.contains("manual")) {
              if (!manualRecovered.get()) return new MockResponse().setResponseCode(404);
              return RemoteBooksTest.range(bytes2, r, 512_000);
            }
            return RemoteBooksTest.range(bytes2, r, 512_000);
          }
        });
    s.start();
    Context ctx = RuntimeEnvironment.getApplication();
    RemoteBooks.clear(ctx);
    RemoteBooks.testAllowNonZipForTest = true;
    RemoteBooks.testRetryDelayMs = 15L;
    DownloadService.autoRetryCooldownMs = 30L;
    DownloadService.setListener(null);
    String uFlaky = s.url("/pikpak/flaky-auto.zip").toString();
    String uManual = s.url("/pikpak/manual-404.zip").toString();
    try {
      DownloadService.enqueueBatch(
          ctx,
          Arrays.asList(
              new DownloadService.Target(401L, uFlaky, "일시끊김권", ""),
              new DownloadService.Target(402L, uManual, "수동재시도권", "")));
      long deadline = System.currentTimeMillis() + 15_000;
      while (DownloadService.isRunning() && System.currentTimeMillis() < deadline) {
        Thread.sleep(30);
      }
      assertFalse(DownloadService.isRunning());
      // 일시 스트림 끊김은 자동 1회 재시도로 저장 완료되고, 404 영구 오류는 실패로 남는다.
      assertTrue("transient failure should auto-recover", RemoteBooks.has(ctx, uFlaky));
      assertArrayEquals(
          bytes1, java.nio.file.Files.readAllBytes(RemoteBooks.file(ctx, uFlaky).toPath()));
      assertFalse("404 should not succeed yet", RemoteBooks.has(ctx, uManual));
      DownloadService.QueueSnapshot snap = DownloadService.snapshot();
      assertNotNull(snap);
      assertEquals(1, snap.doneCount);
      assertEquals(1, snap.failedCount);

      // 복구 후 팝업 수동 재시도(retryItem)로 실패 항목만 다시 받으면 저장 완료된다.
      manualRecovered.set(true);
      assertTrue(DownloadService.retryItem(ctx, uManual));
      long deadline2 = System.currentTimeMillis() + 15_000;
      while (DownloadService.isRunning() && System.currentTimeMillis() < deadline2) {
        Thread.sleep(30);
      }
      assertFalse(DownloadService.isRunning());
      assertTrue("manual retry should complete failed item", RemoteBooks.has(ctx, uManual));
      assertArrayEquals(
          bytes2, java.nio.file.Files.readAllBytes(RemoteBooks.file(ctx, uManual).toPath()));
    } finally {
      RemoteBooks.testAllowNonZipForTest = false;
      RemoteBooks.testRetryDelayMs = -1L;
      DownloadService.autoRetryCooldownMs = 1500L;
      DownloadService.cancelActive(ctx);
      RemoteBooks.clear(ctx);
      s.shutdown();
    }
  }

  @Test
  public void bundleSecondVolumeClickAutoOpensChosenVolumeWhenOuterFinishes() throws Exception {
    byte[] bundleBytes = new byte[2_200_000];
    new Random(151).nextBytes(bundleBytes);
    CountDownLatch hold = new CountDownLatch(1);
    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            if (!"bytes=0-0".equals(r.getHeader("Range"))) {
              try {
                hold.await(3, TimeUnit.SECONDS);
              } catch (InterruptedException ignored) {
              }
            }
            return RemoteBooksTest.range(bundleBytes, r, 512_000);
          }
        });
    s.start();
    Context ctx = RuntimeEnvironment.getApplication();
    RemoteBooks.clear(ctx);
    RemoteBooks.testAllowNonZipForTest = true;
    java.util.concurrent.atomic.AtomicLong openedBookId =
        new java.util.concurrent.atomic.AtomicLong();
    DownloadService.setListener(
        new DownloadService.Listener() {
          public void onDownloadProgress(int sessionId, String bannerText) {}

          public void onDownloadBookSaved(int sessionId, long bookId, boolean openNow) {
            if (openNow) openedBookId.set(bookId);
          }

          public void onDownloadFinished(
              int sessionId, long openBookId, int completedCount, boolean batch) {}

          public void onDownloadFailed(int sessionId, Exception error, boolean batch) {}

          public void onDownloadCancelled(int sessionId) {}
        });
    String outer = s.url("/pikpak/bundle.zip").toString();
    String v1 = Archive.nested(outer, "01.zip");
    String v2 = Archive.nested(outer, "02.zip");
    try {
      DownloadService.startSingle(ctx, new DownloadService.Target(501L, v1, "묶음 1권", ""));
      Thread.sleep(100);
      // 1권을 받는 중 같은 묶음의 2권(502)을 누르면 완료 시 2권이 자동 열려야 한다.
      DownloadService.startSingle(ctx, new DownloadService.Target(502L, v2, "묶음 2권", ""));
      hold.countDown();
      long deadline = System.currentTimeMillis() + 10_000;
      while (DownloadService.isRunning() && System.currentTimeMillis() < deadline) {
        Thread.sleep(30);
      }
      assertFalse(DownloadService.isRunning());
      assertEquals(502L, openedBookId.get());
    } finally {
      hold.countDown();
      RemoteBooks.testAllowNonZipForTest = false;
      DownloadService.setListener(null);
      DownloadService.cancelActive(ctx);
      RemoteBooks.clear(ctx);
      s.shutdown();
    }
  }

  @Test
  public void onTimeoutStopsServiceEvenWhileScanIsRunning() throws Exception {
    CountDownLatch blockScan = new CountDownLatch(1);
    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            try {
              blockScan.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            return new MockResponse().setResponseCode(500);
          }
        });
    s.start();
    Context ctx = RuntimeEnvironment.getApplication();
    try (Library lib = new Library(ctx)) {
      String root = s.url("/ccomics/").toString();
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(1,?,'u','')", root);
      lib.httpAuths.put(1L, WebDav.auth("u", "p"));
      DownloadService.enqueueScan(ctx, lib, Collections.singletonList(1L));
      assertTrue(DownloadService.isScanning());

      ServiceController<DownloadService> ctrl =
          Robolectric.buildService(
              DownloadService.class,
              new Intent(ctx, DownloadService.class).setAction(DownloadService.ACTION_START));
      ctrl.create().startCommand(0, 1);
      ShadowService shadowSvc = Shadows.shadowOf(ctrl.get());
      assertFalse(shadowSvc.isStoppedBySelf());

      ctrl.get().onTimeout(1, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
      assertFalse(DownloadService.isScanning());
      assertTrue("onTimeout must always call stopSelf", shadowSvc.isStoppedBySelf());
      ctrl.destroy();
    } finally {
      blockScan.countDown();
      DownloadService.cancelActive(ctx);
      s.shutdown();
    }
  }

  @Test
  public void deleteRemoteCacheCancelsOnlyMatchingDownloadsAndKeepsUnrelatedRunning()
      throws Exception {
    CountDownLatch gate = new CountDownLatch(1);
    MockWebServer s = new MockWebServer();
    s.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            try {
              gate.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            return new MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-0/1048576")
                .setBody("a");
          }
        });
    s.start();
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("selective-del-test", 0);
    host.frame = new android.widget.FrameLayout(host);
    host.setContentView(host.frame);
    RemoteBooks.clear(host);
    String activeUrl = s.url("/pikpak/active.zip").toString();
    String unrelatedUrl = s.url("/pikpak/unrelated-done.zip").toString();
    try {
      assertTrue(RemoteBooks.file(host, unrelatedUrl).createNewFile());
      DownloadService.startSingle(host, new DownloadService.Target(601L, activeUrl, "진행중권", ""));
      host.loadingBook = true;
      assertTrue(DownloadService.isRunning());

      // 무관한 보관본 삭제 시 진행 중인 다운로드는 취소되지 않고 계속 유지되어야 한다.
      int removed =
          host.deleteRemoteCacheFiles(Collections.singletonList(RemoteBooks.fileName(unrelatedUrl)));
      assertEquals(1, removed);
      assertFalse(RemoteBooks.has(host, unrelatedUrl));
      assertTrue("unrelated active download must keep running", DownloadService.isRunning());

      // 진행 중인 파일 자체를 삭제 요청하면 그때만 해당 다운로드가 취소된다.
      host.deleteRemoteCacheFiles(Collections.singletonList(RemoteBooks.fileName(activeUrl)));
      assertFalse(DownloadService.isRunning());
    } finally {
      gate.countDown();
      DownloadService.cancelActive(host);
      RemoteBooks.clear(host);
      s.shutdown();
    }
  }
}
