package kr.ccomics;

import static org.junit.Assert.*;

import android.graphics.*;
import android.net.Uri;
import java.io.*;
import java.util.concurrent.CountDownLatch;
import java.util.zip.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ReaderFrameTest {
  Reader reader;
  Main host;
  CountDownLatch release;
  final int[] colors = {
    Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.MAGENTA, Color.CYAN, Color.WHITE
  };

  @Before
  public void prepare() throws Exception {
    host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("frames", 0);
    host.db = new Library(host);
    host.db.exec("INSERT INTO books(id,title,grp) VALUES(1,'Test','Test')");
    File file = new File(host.getCacheDir(), "frame-test.zip");
    try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
      for (int i = 0; i < 30; i++) {
        out.putNextEntry(new ZipEntry(i + ".png"));
        out.write(0);
        out.closeEntry();
      }
    }
    reader =
        new Reader(host, new Archive(host, Uri.fromFile(file).toString(), null), host.db.get(1));
    release = new CountDownLatch(1);
    reader.io.execute(
        () -> {
          try {
            release.await();
          } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
          }
        });
    reader.checked = reader.count();
    reader.solo = false;
    reader.layout(0, 0, 100, 100);
  }

  @After
  public void cleanup() throws Exception {
    if (reader != null) {
      if (!reader.closed) reader.close();
      release.countDown();
      reader.io.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
    }
    host.db.close();
  }

  void touch(long down, long time, int action, float x, float y) {
    android.view.MotionEvent event = android.view.MotionEvent.obtain(down, time, action, x, y, 0);
    reader.onTouchEvent(event);
    event.recycle();
  }

  void tap(long time, float x) {
    touch(time, time, 0, x, 50);
    touch(time, time + 15, 1, x, 50);
  }

  @Test
  public void rapidEdgeTapsAdvanceOnReleaseInBothDirections() {
    reader.mode = 1;
    assertEquals(0, reader.effect);
    assertEquals(2, reader.tapEffect);
    draw();
    decode(0);
    decode(1);
    assertFalse(reader.doubleZoom);
    long t = android.os.SystemClock.uptimeMillis();
    tap(t, 5);
    assertEquals(1, reader.page);
    draw();
    decode(2);
    tap(t + 65, 5);
    assertEquals(2, reader.page);
    tap(t + 120, 96);
    assertEquals(1, reader.page);
    assertEquals(1f, reader.zoom, 0f);
  }

  @Test
  public void centerDoubleZoomDoesNotDelayEdgeTaps() {
    host.prefs.edit().putBoolean("doubleZoom", true).apply();
    reader.readGestures();
    reader.mode = 1;
    reader.effect = 2;
    draw();
    decode(0);
    decode(1);
    long t = android.os.SystemClock.uptimeMillis();
    tap(t, 5);
    assertEquals(1, reader.page);
    tap(t + 100, 50);
    tap(t + 205, 50);
    assertTrue(reader.zoom > 1f);
  }

  @Test
  public void doubleZoomOffAndSwipeOff() {
    host.prefs.edit().putBoolean("swipeTurn", false).apply();
    reader.readGestures();
    reader.mode = 1;
    reader.effect = 2;
    draw();
    decode(0);
    decode(1);
    long t = android.os.SystemClock.uptimeMillis();
    tap(t, 50);
    tap(t + 100, 50);
    assertEquals(1f, reader.zoom, 0f);
    touch(t + 200, t + 200, 0, 5, 50);
    touch(t + 200, t + 240, 2, 85, 50);
    touch(t + 200, t + 255, 1, 90, 50);
    assertEquals(0, reader.page);
  }

  @Test
  @Config(qualifiers = "w320dp-h640dp")
  public void redesignedLibraryTopMenuStarHeaderAndFloatingResume() {
    host.frame = new android.widget.FrameLayout(host);
    host.setContentView(host.frame);
    host.prefs.edit().clear().apply();
    host.db.exec(
        "UPDATE books SET title='원피스 1권',series='원피스',grp='series:원피스',rating=5,opened=100,page=4,pages=20,done=0 WHERE id=1");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,rating,pages) VALUES(2,'나루토 1권','나루토','series:나루토',5,10)");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,rating,pages) VALUES(3,'블리치 1권','블리치','series:블리치',4,10)");
    host.books = host.db.books();
    host.groups.clear();
    for (Library.Book b : host.books)
      host.groups.computeIfAbsent(b.grp, k -> new java.util.ArrayList<>()).add(b);

    // 1. 상단 통합 메뉴([전체] ⌄)와 하단 플로팅 이어읽기 기본 ON 확인
    assertTrue(host.showFloatingResume());
    host.selected = "";
    host.shelf = "";
    host.renderLibrary();

    android.view.ViewGroup topBar = (android.view.ViewGroup) host.root.getChildAt(0);
    android.view.ViewGroup menuBtn = (android.view.ViewGroup) topBar.getChildAt(0);
    android.widget.TextView pill = (android.widget.TextView) menuBtn.getChildAt(0);
    assertEquals("전체", pill.getText().toString());
    assertEquals(host.dp(30), pill.getLayoutParams().height);
    assertEquals("메뉴 열기", menuBtn.getChildAt(1).getContentDescription().toString());

    // 별점 첫 헤더: 정렬방식 ↑/↓ + 숫자만(작품 문구 없음, ★별점 없음), 빨간색 강조
    android.view.View firstHdr = host.sectionAdapter.getView(0, null, host.shelfList);
    android.view.ViewGroup firstLine = (android.view.ViewGroup) ((android.view.ViewGroup) firstHdr).getChildAt(1);
    android.widget.TextView sortTv = (android.widget.TextView) firstLine.getChildAt(1);
    android.widget.TextView countTv = (android.widget.TextView) firstLine.getChildAt(2);
    assertEquals(android.view.View.VISIBLE, sortTv.getVisibility());
    assertEquals("제목순 ↑", sortTv.getText().toString());
    assertFalse(sortTv.getText().toString().contains("★별점"));
    assertEquals("2", countTv.getText().toString());
    assertEquals(host.countAccentColor(), countTv.getCurrentTextColor());

    // 두 번째 별점 헤더: 정렬 텍스트 숨김, 숫자만("1") 표시
    android.view.View secondHdr = host.sectionAdapter.getView(2, null, host.shelfList);
    android.view.ViewGroup secondLine = (android.view.ViewGroup) ((android.view.ViewGroup) secondHdr).getChildAt(1);
    assertEquals(android.view.View.GONE, secondLine.getChildAt(1).getVisibility());
    assertEquals("1", ((android.widget.TextView) secondLine.getChildAt(2)).getText().toString());

    // 플로팅 이어 읽기 오버레이 존재 (body = SwipeRefreshLayout + floatingBar)
    android.view.ViewGroup body =
        (android.view.ViewGroup) host.root.getChildAt(host.root.getChildCount() - 1);
    assertTrue(host.floatingResumeVisible);
    assertEquals(2, body.getChildCount());

    // 플로팅 좌/우 스와이프로 닫기 동작 확인
    android.view.View floating = body.getChildAt(1);
    long t = android.os.SystemClock.uptimeMillis();
    android.view.MotionEvent d = android.view.MotionEvent.obtain(t, t, 0, 200f, 500f, 0);
    android.view.MotionEvent m = android.view.MotionEvent.obtain(t, t + 20, 2, 200f + host.dp(100), 500f, 0);
    android.view.MotionEvent u = android.view.MotionEvent.obtain(t, t + 40, 1, 200f + host.dp(110), 500f, 0);
    floating.dispatchTouchEvent(d);
    floating.dispatchTouchEvent(m);
    floating.dispatchTouchEvent(u);
    d.recycle();
    m.recycle();
    u.recycle();
    assertTrue(host.resumeDismissed);
    assertFalse(host.floatingResumeVisible);

    // 설정 OFF일 때는 resumeDismissed=false여도 표시하지 않음
    host.resumeDismissed = false;
    host.prefs.edit().putBoolean("showFloatingResume", false).apply();
    host.renderLibrary();
    body = (android.view.ViewGroup) host.root.getChildAt(host.root.getChildCount() - 1);
    assertFalse(host.floatingResumeVisible);
    assertEquals(1, body.getChildCount());
  }

  @Test
  @Config(qualifiers = "w320dp-h640dp")
  public void floatingResumeRecognizesExternalBookAfterDetachedOpenAndRestart() {
    host.frame = new android.widget.FrameLayout(host);
    host.setContentView(host.frame);
    host.prefs.edit().clear().apply();
    host.db.exec("INSERT OR IGNORE INTO sources(id,url,user,secret) VALUES(2,'https://dav.pikpak.ai/Comics/','u','')");
    host.db.exec(
        "UPDATE books SET title='내부작 1권',series='내부작',grp='series:내부작',opened=1000,page=5,pages=20,done=0 WHERE id=1");
    host.db.exec(
        "INSERT INTO books(id,source,url,title,series,grp,size,changed,seen,opened,page,pages,done) "
            + "VALUES(20,2,'https://dav.pikpak.ai/Comics/op116.zip','원피스 116권','원피스','series:원피스',450000000,1,1,0,0,331,0)");
    host.books = host.db.books();
    host.groups.clear();
    for (Library.Book b : host.books)
      host.groups.computeIfAbsent(b.grp, k -> new java.util.ArrayList<>()).add(b);

    // 다운로드 후 db.get(20)으로 새로 읽은 외부 책 인스턴스를 읽고 닫았을 때 syncBookInMemory가 메모리 서재에도 반영해야 한다.
    Library.Book detachedExt = host.db.get(20L);
    assertNotNull(detachedExt);
    detachedExt.page = 42;
    detachedExt.opened = 5000L;
    detachedExt.done = false;
    host.db.exec("UPDATE books SET page=?,opened=?,done=0 WHERE id=20", 42, 5000L);
    host.syncBookInMemory(detachedExt);

    host.selected = "";
    host.shelf = "";
    host.renderLibrary();
    assertTrue(host.floatingResumeVisible);
    android.view.ViewGroup body =
        (android.view.ViewGroup) host.root.getChildAt(host.root.getChildCount() - 1);
    android.view.ViewGroup floating = (android.view.ViewGroup) body.getChildAt(1);
    android.view.ViewGroup tx = (android.view.ViewGroup) floating.getChildAt(1);
    String titleText = ((android.widget.TextView) tx.getChildAt(1)).getText().toString();
    assertTrue("floating resume should show external One Piece 116, got: " + titleText, titleText.contains("원피스"));
    assertTrue("floating resume should show 116권, got: " + titleText, titleText.contains("116"));
  }

  @Test
  public void seriesDirectionAndFirstPageOverridesFollowAllVolumes() {
    assertFalse(reader.solo);
    reader.saveDirection(false, false);
    reader.saveDirection(true, true);
    String firstGroup = reader.book.grp;
    host.prefs.edit().putBoolean(reader.firstPageKey(), true).apply();
    reader.book.id++;
    reader.readSettings();
    assertTrue(reader.rtl);
    assertTrue(reader.solo);
    reader.book.grp = "Other";
    reader.readSettings();
    assertFalse(reader.rtl);
    assertFalse(reader.solo);
    reader.book.grp = firstGroup;
    reader.saveDirection(false, false);
    assertFalse(host.prefs.contains(reader.directionKey()));
  }

  @Test
  public void longPressEdgeMovesNextAndPreviousVolumeWhenEnabled() {
    host.reader = reader;
    host.prefs.edit().putBoolean("autoNext", false).putBoolean("longPressVolume", true).apply();
    reader.readGestures();
    reader.rtl = true; // RTL: 왼쪽=다음, 오른쪽=이전
    reader.layout(0, 0, 1000, 1600);
    // 3권 시리즈(1, 2, 3)에서 현재 2권(reader.book.id == 1을 2번으로 구성)
    Library.Book prev = host.db.get(1);
    prev.id = 100;
    prev.title = "테스트 1권";
    Library.Book cur = reader.book;
    cur.grp = "series:lp";
    Library.Book next = host.db.get(1);
    next.id = 200;
    next.title = "테스트 3권";
    host.groups.put("series:lp", java.util.Arrays.asList(prev, cur, next));

    // 왼쪽(다음 영역) 꾹 누르기 -> 다음 권 확인 다이얼로그
    android.view.MotionEvent leftPress = android.view.MotionEvent.obtain(0, 0, 0, 100f, 800f, 0);
    assertTrue(reader.handleLongPress(leftPress));
    leftPress.recycle();
    android.app.AlertDialog nextDlg = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
    assertNotNull(nextDlg);
    assertEquals("테스트 3권", org.robolectric.Shadows.shadowOf(nextDlg).getMessage().toString());
    nextDlg.dismiss();

    // 오른쪽(이전 영역) 꾹 누르기 -> 이전 권 확인 다이얼로그
    android.view.MotionEvent rightPress = android.view.MotionEvent.obtain(0, 0, 0, 900f, 800f, 0);
    assertTrue(reader.handleLongPress(rightPress));
    rightPress.recycle();
    android.app.AlertDialog prevDlg = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
    assertNotNull(prevDlg);
    assertEquals("테스트 1권", org.robolectric.Shadows.shadowOf(prevDlg).getMessage().toString());
    prevDlg.dismiss();

    // 가운데 영역 꾹 누르기 -> 동작 안 함
    android.view.MotionEvent midPress = android.view.MotionEvent.obtain(0, 0, 0, 500f, 800f, 0);
    assertFalse(reader.handleLongPress(midPress));
    midPress.recycle();

    // 설정 OFF 시 동작 안 함
    host.prefs.edit().putBoolean("longPressVolume", false).apply();
    reader.readGestures();
    android.view.MotionEvent offPress = android.view.MotionEvent.obtain(0, 0, 0, 100f, 800f, 0);
    assertFalse(reader.handleLongPress(offPress));
    offPress.recycle();

    // 실제 터치에서 미세 흔들림(12dp)이 있어도 판정 시간 뒤 정상 동작하고, 큰 스와이프(36dp)는 취소된다.
    host.prefs.edit().putBoolean("longPressVolume", true).apply();
    reader.readGestures();
    long t = android.os.SystemClock.uptimeMillis();
    android.view.MotionEvent down = android.view.MotionEvent.obtain(t, t, 0, 100f, 800f, 0);
    reader.onTouchEvent(down);
    down.recycle();
    assertTrue(reader.edgeLongPressArmed);
    android.view.MotionEvent wiggle =
        android.view.MotionEvent.obtain(t, t + 100, 2, 100f + host.dp(12), 800f + host.dp(4), 0);
    reader.onTouchEvent(wiggle);
    wiggle.recycle();
    assertTrue("slight thumb wiggle should not cancel edge long press", reader.edgeLongPressArmed);
    android.view.MotionEvent bigMove =
        android.view.MotionEvent.obtain(t, t + 150, 2, 100f + host.dp(36), 800f, 0);
    reader.onTouchEvent(bigMove);
    bigMove.recycle();
    assertFalse("intentional swipe should cancel edge long press", reader.edgeLongPressArmed);
  }

  @Test
  public void longPressTimeIsConfigurableAndDefaultsToSixHundredMs() {
    host.prefs.edit().remove("longPressMs").apply();
    reader.readGestures();
    assertEquals(600L, reader.longPressMs);
    host.prefs.edit().putLong("longPressMs", 1000L).apply();
    reader.readGestures();
    assertEquals(1000L, reader.longPressMs);
    host.prefs.edit().putLong("longPressMs", 123L).apply();
    reader.readGestures();
    assertEquals(600L, reader.longPressMs);
  }

  @Test
  public void volumeHintShowsOnlyForPendingVolumeAndRespectsToggle() {
    host.reader = reader;
    host.frame = new android.widget.FrameLayout(host);
    host.frame.addView(reader, -1, -1);
    host.prefs.edit().putBoolean("volumeHint", true).apply();
    host.volumeHintBookId = reader.book.id;
    host.volumeHintLabel = "다음 권";
    host.showVolumeHintIfPending(reader.book);
    assertNotNull(host.volumeHint);
    assertEquals(host.frame, host.volumeHint.getParent());
    assertEquals(0, host.volumeHintBookId);
    host.hideVolumeHint();

    host.showVolumeHintIfPending(reader.book); // 예약 없이 연 책은 표시하지 않는다
    assertNull(host.volumeHint);

    host.prefs.edit().putBoolean("volumeHint", false).apply();
    host.volumeHintBookId = reader.book.id;
    host.volumeHintLabel = "이전 권";
    host.showVolumeHintIfPending(reader.book);
    assertNull(host.volumeHint);
  }

  @Test
  public void longPressWorksAfterSeekBarMoveBothWithOverlayOpenAndClosed() {
    host.reader = reader;
    host.frame = new android.widget.FrameLayout(host);
    host.frame.addView(reader, -1, -1);
    int width = host.dp(320), screenHeight = host.dp(600);
    host.frame.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(width, 1073741824),
        android.view.View.MeasureSpec.makeMeasureSpec(screenHeight, 1073741824));
    host.frame.layout(0, 0, width, screenHeight);
    host.prefs.edit().putBoolean("autoNext", false).putBoolean("longPressVolume", true).apply();
    reader.readGestures();
    reader.rtl = true;

    host.db.exec("UPDATE books SET title='탐색 2권',grp='series:seeklp' WHERE id=1");
    host.db.exec("INSERT INTO books(id,title,grp) VALUES(101,'탐색 1권','series:seeklp')");
    host.db.exec("INSERT INTO books(id,title,grp) VALUES(103,'탐색 3권','series:seeklp')");
    reader.book.grp = "series:seeklp";
    // groups에 현재 권이 빠져 있어도 DB 폴백으로 시리즈 전권을 찾아야 한다.
    host.groups.put("series:seeklp", java.util.Collections.singletonList(host.db.get(103)));

    // 1. 탐색바 열기 -> 탐색바로 페이지 이동 -> 메뉴 바가 열린 상태(overlay != null)에서 곧장 왼쪽 꾹 누르기
    host.toggleReaderMenu();
    assertNotNull(host.overlay);
    android.view.ViewGroup bar = (android.view.ViewGroup) host.seek.getParent();
    bar.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(width, 1073741824),
        android.view.View.MeasureSpec.makeMeasureSpec(host.dp(60), 1073741824));
    bar.layout(0, 0, width, host.dp(60));
    float sx = host.seek.getLeft() + host.seek.getWidth() * .25f;
    float sy = host.seek.getTop() + host.seek.getHeight() / 2f;
    long t = android.os.SystemClock.uptimeMillis();
    for (int action : new int[] {0, 1}) {
      android.view.MotionEvent ev =
          android.view.MotionEvent.obtain(t, t + action * 10, action, sx, sy, 0);
      bar.dispatchTouchEvent(ev);
      ev.recycle();
    }
    assertTrue("seekbar should move page", reader.page > 0);
    assertNotNull("overlay remains open after seekbar", host.overlay);

    // 메뉴 바가 열린 채로 왼쪽 가장자리 꾹 누르기 -> 메뉴 닫히고 다음 권 동작
    long t2 = t + 100;
    touch(t2, t2, 0, width * 0.1f, screenHeight * 0.5f);
    assertTrue("long press should arm even while overlay is open", reader.edgeLongPressArmed);
    org.robolectric.shadows.ShadowLooper.idleMainLooper(
        reader.longPressMs + 20, java.util.concurrent.TimeUnit.MILLISECONDS);
    touch(t2, t2 + reader.longPressMs + 30, 1, width * 0.1f, screenHeight * 0.5f);
    assertNull("long press should dismiss overlay", host.overlay);
    android.app.AlertDialog nextDlg = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
    assertNotNull(nextDlg);
    assertEquals("탐색 3권", org.robolectric.Shadows.shadowOf(nextDlg).getMessage().toString());
    nextDlg.dismiss();

    // 2. 미세 확대 잔여(1.03f) 상태에서도 오른쪽 가장자리 꾹 누르기 -> 이전 권 동작
    reader.zoom = 1.03f;
    long t3 = t2 + 1000;
    touch(t3, t3, 0, width * 0.9f, screenHeight * 0.5f);
    assertTrue(reader.edgeLongPressArmed);
    org.robolectric.shadows.ShadowLooper.idleMainLooper(
        reader.longPressMs + 20, java.util.concurrent.TimeUnit.MILLISECONDS);
    touch(t3, t3 + reader.longPressMs + 30, 1, width * 0.9f, screenHeight * 0.5f);
    android.app.AlertDialog prevDlg = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
    assertNotNull(prevDlg);
    assertEquals("탐색 1권", org.robolectric.Shadows.shadowOf(prevDlg).getMessage().toString());
    prevDlg.dismiss();

    // 3. 읽기 화면 로딩 중 상단 진행 배너 표시 및 취소 시 숨김 확인
    host.loadingBook = true;
    host.scanMessage = "탐색 3권 받는 중…";
    host.updateScanBanner();
    assertNotNull(host.readerStatusBar);
    assertEquals(android.view.View.VISIBLE, host.readerStatusBar.getVisibility());
    assertEquals("탐색 3권 받는 중…", host.readerStatusText.getText().toString());
    host.cancelLoadingBook();
    assertNull(host.readerStatusBar);
  }

  @Test
  public void backNavigationAndLeaveReaderKeepActiveDownloadRunning() throws Exception {
    java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
    okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer();
    server.setDispatcher(
        new okhttp3.mockwebserver.Dispatcher() {
          public okhttp3.mockwebserver.MockResponse dispatch(
              okhttp3.mockwebserver.RecordedRequest r) {
            try {
              gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            return new okhttp3.mockwebserver.MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-0/1048576")
                .setBody("a");
          }
        });
    server.start();
    host.frame = new android.widget.FrameLayout(host);
    host.setContentView(host.frame);
    host.books = host.db.books();
    host.groups.clear();
    for (Library.Book b : host.books)
      host.groups.computeIfAbsent(b.grp, k -> new java.util.ArrayList<>()).add(b);
    String url = server.url("/pikpak/keep-alive.zip").toString();
    try {
      DownloadService.setListener(null);
      DownloadService.startSingle(host, new DownloadService.Target(55L, url, "유지 1권", ""));
      assertTrue(DownloadService.isRunning());
      assertTrue(DownloadService.isWaitingToOpen());

      // 1. 시리즈 화면에서 뒤로가기 눌러도 다운로드가 끊기지 않고 메인 서재로 돌아간다.
      host.loadingBook = true;
      host.selected = "Test";
      host.renderLibrary();
      host.onBackPressed();
      assertEquals("back press should exit series view instead of cancelling", "", host.selected);
      assertTrue("download must stay running after back press", DownloadService.isRunning());
      assertFalse("auto-open should be detached after navigating away", DownloadService.isWaitingToOpen());

      // 2. 읽기 화면을 나가도(leaveReader) 진행 중인 백그라운드 다운로드는 계속 유지된다.
      host.reader = reader;
      release.countDown();
      host.leaveReader();
      reader = null;
      assertNull(host.reader);
      assertTrue("download must stay running after leaveReader", DownloadService.isRunning());
      assertTrue(host.loadingBook);
    } finally {
      gate.countDown();
      DownloadService.cancelActive(host);
      RemoteBooks.clear(host);
      server.shutdown();
    }
  }

  @Test
  public void seekBarTouchFollowsDirection() {
    host.reader = reader;
    host.frame = new android.widget.FrameLayout(host);
    host.frame.addView(reader, -1, -1);
    int width = host.dp(320), screenHeight = host.dp(600);
    host.frame.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(width, 1073741824),
        android.view.View.MeasureSpec.makeMeasureSpec(screenHeight, 1073741824));
    host.frame.layout(0, 0, width, screenHeight);
    int readerHeightBefore = reader.getHeight();
    int readerTopBefore = reader.getTop();
    host.toggleReaderMenu();
    android.view.ViewGroup bar = (android.view.ViewGroup) host.seek.getParent();
    assertSame(host.overlay, bar);
    assertEquals(host.indicator, bar.getChildAt(0));
    assertEquals(host.seek, bar.getChildAt(1));
    assertEquals("책갈피", ((android.widget.TextView) bar.getChildAt(2)).getText());
    assertEquals("보기 설정", ((android.widget.TextView) bar.getChildAt(3)).getText());
    assertFalse(host.readerImmersive);
    int height = host.dp(60);
    bar.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(width, 1073741824),
        android.view.View.MeasureSpec.makeMeasureSpec(height, 1073741824));
    bar.layout(0, 0, width, height);
    assertTrue(host.seek.getWidth() >= host.dp(48));
    for (boolean rtl : new boolean[] {true, false}) {
      reader.rtl = rtl;
      host.readerStatus();
      float x = host.seek.getLeft() + host.seek.getWidth() * .2f,
          y = host.seek.getTop() + host.seek.getHeight() / 2f;
      long t = android.os.SystemClock.uptimeMillis();
      for (int action : new int[] {0, 1}) {
        android.view.MotionEvent e =
            android.view.MotionEvent.obtain(t, t + action * 10, action, x, y, 0);
        bar.dispatchTouchEvent(e);
        e.recycle();
      }
      assertEquals(rtl, reader.page > reader.count() / 2);
    }
    android.view.WindowInsets insets =
        new android.view.WindowInsets.Builder()
            .setInsets(
                android.view.WindowInsets.Type.statusBars(),
                android.graphics.Insets.of(0, 24, 0, 0))
            .setInsets(
                android.view.WindowInsets.Type.navigationBars(),
                android.graphics.Insets.of(0, 0, 0, 52))
            .setVisible(android.view.WindowInsets.Type.systemBars(), true)
            .build();
    host.frame.dispatchApplyWindowInsets(insets);
    bar.dispatchApplyWindowInsets(insets);
    host.topBar.dispatchApplyWindowInsets(insets);
    assertEquals(host.dp(2) + 52, bar.getPaddingBottom());
    assertEquals(host.dp(2) + 24, host.topBar.getPaddingTop());
    // 상·하단 바 표시 후에도 만화 뷰(reader)의 크기와 위치가 밀리지 않아야 한다.
    assertEquals(readerHeightBefore, reader.getHeight());
    assertEquals(readerTopBefore, reader.getTop());
    host.toggleReaderMenu();
    assertNull(host.overlay);
    assertTrue(host.readerImmersive);
  }

  @Test
  public void releaseMetadataIdentifiesSignedAsset() throws Exception {
    org.json.JSONObject data = new org.json.JSONObject().put("tag_name", "v1.1.0");
    String url = "https://github.com/" + AppUpdates.REPO + "/releases/download/v1.1.0/Ccomics.apk";
    org.json.JSONObject asset =
        new org.json.JSONObject()
            .put("name", "Ccomics.apk")
            .put("size", 100)
            .put("digest", "sha256:" + new String(new char[64]).replace((char) 0, 'a'))
            .put("browser_download_url", url);
    data.put("assets", new org.json.JSONArray().put(asset));
    assertEquals(url, new AppUpdates.Release(data).url);
    assertTrue(AppUpdates.compare("1.10.0", "1.9.9") > 0);
    asset.put("browser_download_url", "https://example.org/Ccomics.apk");
    assertThrows(IOException.class, () -> new AppUpdates.Release(data));
  }

  @Test
  @Config(qualifiers = "w800dp-h900dp")
  public void wideSeriesScreenUsesTheSameCoverGridAsLibrary() {
    host.frame = new android.widget.FrameLayout(host);
    host.setContentView(host.frame);
    host.prefs
        .edit()
        .putInt("sortDefaultVersion", 2)
        .putBoolean("groupByRating", false)
        .putInt("sort", Main.SORT_TITLE)
        .putBoolean("sortDesc", false)
        .apply();
    host.db.exec(
        "INSERT INTO books(id,title,grp,series,pages) VALUES(2,'Test 02','Test','Test',10)");
    host.db.exec("UPDATE books SET series='Test' WHERE id=1");
    host.books = host.db.books();
    host.groups.put("Test", host.books);
    for (int size = 0; size < 3; size++) {
      host.prefs.edit().remove("thumbWidthDp").putInt("size", size).apply();
      host.selected = "";
      host.renderLibrary();
      int width = host.grid.getRequestedColumnWidth();
      assertEquals(1, host.grid.getAdapter().getCount());
      host.selected = "Test";
      host.renderLibrary();
      assertEquals(2, host.grid.getAdapter().getCount());
      assertEquals(width, host.grid.getRequestedColumnWidth());
      android.view.ViewGroup body =
          (android.view.ViewGroup) host.root.getChildAt(host.root.getChildCount() - 1);
      assertEquals(1, body.getChildCount());
    }
    // 바(슬라이더) 조절 즉시 UI 반영 테스트 (재실행 없음)
    host.applyThumbWidth(180);
    assertEquals(host.dp(180), host.grid.getRequestedColumnWidth());
    assertEquals(180, host.prefs.getInt("thumbWidthDp", -1));
  }

  /** 와이드 화면에서 권이 두 줄이면 스크롤 없이 두 줄이 한 화면에 다 들어가야 한다. */
  @Test
  @Config(qualifiers = "w1000dp-h600dp")
  public void twoRowsOfVolumesFitWithoutScrolling() {
    host.frame = new android.widget.FrameLayout(host);
    host.setContentView(host.frame);
    host.db.exec("UPDATE books SET title='메이드 1권',series='메이드',grp='series:메이드',pages=132 WHERE id=1");
    for (int i = 2; i <= 8; i++)
      host.db.exec(
          "INSERT INTO books(id,title,series,grp,pages) VALUES(?,?,'메이드','series:메이드',132)",
          i,
          "메이드 " + i + "권");
    host.books = host.db.books();
    host.groups.clear();
    for (Library.Book b : host.books)
      host.groups.computeIfAbsent(b.grp, k -> new java.util.ArrayList<>()).add(b);
    host.selected = "series:메이드";
    host.renderLibrary();
    int w = host.dp(1000), h = host.dp(600);
    for (int pass = 0; pass < 4; pass++) {
      host.frame.measure(
          android.view.View.MeasureSpec.makeMeasureSpec(w, 1073741824),
          android.view.View.MeasureSpec.makeMeasureSpec(h, 1073741824));
      host.frame.layout(0, 0, w, h);
      org.robolectric.shadows.ShadowLooper.idleMainLooper();
    }
    android.widget.GridView g = host.grid;
    int cols = g.getNumColumns();
    assertTrue("expected 2 rows, cols=" + cols, cols >= 4 && cols < 8);
    assertEquals(8, g.getChildCount());
    android.view.View last = g.getChildAt(g.getChildCount() - 1);
    assertTrue(
        "second row bottom " + last.getBottom() + " must fit in " + (g.getHeight() - g.getPaddingBottom()),
        last.getBottom() <= g.getHeight() - g.getPaddingBottom());
    assertFalse(g.canScrollVertically(1));
  }

  /** 상태 문구(표지 확인/다운로드)가 최상단 바 빈 공간에 표시돼 책장 UI가 아래로 밀리지 않아야 한다. */
  @Test
  @Config(qualifiers = "w1000dp-h600dp")
  public void statusBannerLivesInTopBarWithoutShiftingBookshelf() {
    host.frame = new android.widget.FrameLayout(host);
    host.setContentView(host.frame);
    host.books = host.db.books();
    host.groups.clear();
    for (Library.Book b : host.books)
      host.groups.computeIfAbsent(b.grp, k -> new java.util.ArrayList<>()).add(b);
    int w = host.dp(1000), h = host.dp(600);
    for (String sel : new String[] {"", host.books.get(0).grp}) {
      host.selected = sel;
      host.scanMessage = "";
      host.renderLibrary();
      host.frame.measure(
          android.view.View.MeasureSpec.makeMeasureSpec(w, 1073741824),
          android.view.View.MeasureSpec.makeMeasureSpec(h, 1073741824));
      host.frame.layout(0, 0, w, h);
      android.view.View topBar = host.root.getChildAt(0);
      android.view.View body = host.root.getChildAt(host.root.getChildCount() - 1);
      int bodyTopBefore = body.getTop();
      assertEquals(android.view.View.GONE, host.scanBanner.getVisibility());
      // scanBanner는 최상단 바 안에 들어 있어야 한다.
      android.view.ViewParent p = host.scanBanner.getParent();
      boolean insideTopBar = false;
      while (p != null) {
        if (p == topBar) {
          insideTopBar = true;
          break;
        }
        p = p.getParent();
      }
      assertTrue("scanBanner must live inside top bar", insideTopBar);

      host.scanMessage = "표지 확인 12 / 291";
      host.updateScanBanner();
      host.frame.measure(
          android.view.View.MeasureSpec.makeMeasureSpec(w, 1073741824),
          android.view.View.MeasureSpec.makeMeasureSpec(h, 1073741824));
      host.frame.layout(0, 0, w, h);
      assertEquals(android.view.View.VISIBLE, host.scanBanner.getVisibility());
      assertEquals("bookshelf must not shift vertically", bodyTopBefore, body.getTop());
    }
  }

  /** 여러 개로 나뉜 작품을 선택해 하나의 대표 작품으로 합치면 권 제목도 대상 작품명으로 통일되어야 한다. */
  @Test
  public void mergeMultipleSeriesUnifiesIntoChosenTargetTitle() {
    host.frame = new android.widget.FrameLayout(host);
    host.setContentView(host.frame);
    host.db.exec(
        "UPDATE books SET title='특수접두-원피스 1권',series='특수접두 원피스',grp='series:split1',pages=120 WHERE id=1");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,pages,rating) VALUES(2,'원피스 2권','원피스','series:원피스',130,5)");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,pages,rating) VALUES(3,'별도분류 원피스 3권','별도분류 원피스','series:split3',140,4)");
    host.books = host.db.books();
    host.groups.clear();
    for (Library.Book b : host.books)
      host.groups.computeIfAbsent(b.grp, k -> new java.util.ArrayList<>()).add(b);
    host.entries.clear();
    host.ensureEntries();

    int merged =
        host.mergeSeriesGroups(
            java.util.Arrays.asList("series:split1", "series:원피스", "series:split3"),
            "series:원피스");
    assertEquals(2, merged);
    java.util.List<Library.Book> after = host.db.books();
    assertEquals(3, after.size());
    Order.sortBooks(after);
    for (int i = 0; i < after.size(); i++) {
      Library.Book b = after.get(i);
      assertEquals("series:원피스", b.grp);
      assertEquals("원피스", b.series);
      assertTrue(b.manualGroup);
      assertEquals(5, b.rating);
      assertEquals(
          "원피스 " + (i + 1) + "권",
          Order.volumeDisplayTitle("원피스", b.title, b.comicNumber, true));
    }
  }

  @Test
  public void ratingGroupingToggleIsIndependentOfSortAndCustomOrderRespectsRatingBoundary()
      throws Exception {
    host.frame = new android.widget.FrameLayout(host);
    host.setContentView(host.frame);
    host.prefs.edit().clear().apply();
    // 기본값: 별점순 표시하기 ON, 제목순 ↑
    assertTrue(host.groupByRating());
    assertEquals(Main.SORT_TITLE, host.currentSort());
    assertFalse(host.currentSortDesc());

    host.db.exec(
        "UPDATE books SET title='나루토 001권',series='나루토',grp='series:나루토',rating=5 WHERE id=1");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,rating,pages) VALUES(2,'가정교사 1권','가정교사','series:가정교사',5,10)");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,rating,pages) VALUES(3,'원피스 1권','원피스','series:원피스',3,10)");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,rating,pages) VALUES(4,'블리치 1권','블리치','series:블리치',0,10)");
    host.books = host.db.books();
    host.groups.clear();
    for (Library.Book b : host.books)
      host.groups.computeIfAbsent(b.grp, k -> new java.util.ArrayList<>()).add(b);

    // 1. 별점순 표시하기 ON + 제목순 ↑ → 5→3→0 섹션, 5점 섹션 내부는 가나다순(가정교사 → 나루토)
    host.selected = "";
    host.renderLibrary();
    assertNotNull(host.shelfList);
    assertNotNull(host.sectionAdapter);
    assertTrue(host.sectionAdapter.showHeaders);
    assertEquals(3, host.sectionAdapter.sections.size());
    assertEquals(5, host.sectionAdapter.sections.get(0).rating);
    assertEquals("가정교사", host.sectionAdapter.sections.get(0).items.get(0).title);
    assertEquals("나루토", host.sectionAdapter.sections.get(0).items.get(1).title);
    assertEquals(3, host.sectionAdapter.sections.get(1).rating);
    assertEquals(0, host.sectionAdapter.sections.get(2).rating);

    // 슬라이더 크기 변경 시 별점 섹션 어댑터 즉시 반영
    host.applyThumbWidth(170);
    assertEquals(170, host.sectionAdapter.widthDp);

    // 2. 별점순 표시하기 ON + 제목순 ↓ → 섹션은 5→3→0 유지, 5점 섹션 내부만 역순(나루토 → 가정교사)
    host.prefs.edit().putBoolean("sortDesc", true).apply();
    host.renderLibrary();
    assertEquals(5, host.sectionAdapter.sections.get(0).rating);
    assertEquals("나루토", host.sectionAdapter.sections.get(0).items.get(0).title);
    assertEquals("가정교사", host.sectionAdapter.sections.get(0).items.get(1).title);

    // 3. 사용자 정의 정렬 + 배치 모드 아이콘 표시 확인 + 같은 별점 섹션 내부만 이동 허용
    host.prefs.edit().putInt("sort", Main.SORT_CUSTOM).putBoolean("sortDesc", false).apply();
    host.renderLibrary();
    android.view.ViewGroup topBar = (android.view.ViewGroup) host.root.getChildAt(0);
    boolean foundArrangeIcon = false;
    for (int i = 0; i < topBar.getChildCount(); i++) {
      CharSequence desc = topBar.getChildAt(i).getContentDescription();
      if (desc != null && "배치 모드".equals(desc.toString())) foundArrangeIcon = true;
    }
    assertTrue("사용자 정의 정렬에서 배치 모드 아이콘이 표시되어야 합니다", foundArrangeIcon);

    host.arrangeMode = true;
    host.renderLibrary();
    assertNotNull(host.dragController);

    // 같은 별점 섹션(5점: 가정교사, 나루토) 내 이동은 성공
    assertEquals("가정교사", host.sectionAdapter.sections.get(0).items.get(0).title);
    assertTrue(host.reorderCustomSection(0, 0, 0, 1));
    assertEquals("나루토", host.sectionAdapter.sections.get(0).items.get(0).title);
    assertEquals("가정교사", host.sectionAdapter.sections.get(0).items.get(1).title);

    // 다른 별점 섹션(5점 → 3점) 이동은 차단
    assertFalse(host.reorderCustomSection(0, 0, 1, 0));

    // 다시 그려도 사용자 정의 순서 유지
    host.arrangeMode = false;
    host.renderLibrary();
    assertEquals("나루토", host.sectionAdapter.sections.get(0).items.get(0).title);
    assertEquals("가정교사", host.sectionAdapter.sections.get(0).items.get(1).title);

    // 4. 별점순 표시하기 OFF + 사용자 정의 → 단일 평면 섹션에서 다른 별점 작품끼리도 자유 이동 가능
    host.prefs.edit().putBoolean("groupByRating", false).apply();
    host.arrangeMode = true;
    host.renderLibrary();
    assertFalse(host.sectionAdapter.showHeaders);
    assertEquals(1, host.sectionAdapter.sections.size());
    assertEquals(4, host.sectionAdapter.sections.get(0).items.size());
    String firstBefore = host.sectionAdapter.sections.get(0).items.get(0).title;
    String lastBefore = host.sectionAdapter.sections.get(0).items.get(3).title;
    assertTrue(host.reorderCustomSection(0, 3, 0, 0));
    assertEquals(lastBefore, host.sectionAdapter.sections.get(0).items.get(0).title);
    assertEquals(firstBefore, host.sectionAdapter.sections.get(0).items.get(1).title);

    // 뒤로가기 시 배치 모드 종료
    host.onBackPressed();
    assertFalse(host.arrangeMode);
  }

  @Test
  @Config(qualifiers = "w400dp-h720dp")
  public void dragArrangeCanMoveToVeryEndViaLastTileEmptySlotAndBottomWithoutPingPong() {
    host.frame = new android.widget.FrameLayout(host);
    host.setContentView(host.frame);
    host.prefs
        .edit()
        .clear()
        .putInt("sortDefaultVersion", 2)
        .putBoolean("groupByRating", false)
        .putInt("sort", Main.SORT_CUSTOM)
        .putBoolean("sortDesc", false)
        .putInt("thumbWidthDp", 100)
        .apply();
    host.db.exec(
        "UPDATE books SET title='가 1권',series='가',grp='series:가',rating=5,customOrder=1 WHERE id=1");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,rating,customOrder,pages) VALUES(2,'나 1권','나','series:나',5,2,10)");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,rating,customOrder,pages) VALUES(3,'다 1권','다','series:다',5,3,10)");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,rating,customOrder,pages) VALUES(4,'라 1권','라','series:라',5,4,10)");
    host.db.exec(
        "INSERT INTO books(id,title,series,grp,rating,customOrder,pages) VALUES(5,'마 1권','마','series:마',5,5,10)");
    host.books = host.db.books();
    host.groups.clear();
    for (Library.Book b : host.books)
      host.groups.computeIfAbsent(b.grp, k -> new java.util.ArrayList<>()).add(b);

    host.selected = "";
    host.arrangeMode = true;
    host.renderLibrary();

    int w = host.dp(400), h = host.dp(720);
    Runnable relayout =
        () -> {
          org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
          host.shelfList.requestLayout();
          host.frame.measure(
              android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
              android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY));
          host.frame.layout(0, 0, w, h);
          org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        };
    relayout.run();

    Main.ShelfDragController dc = host.dragController;
    assertNotNull(dc);
    assertEquals(3, host.sectionAdapter.cols);
    assertEquals(2, host.shelfList.getChildCount());

    android.view.View row0 = host.shelfList.getChildAt(0);
    android.view.View row1 = host.shelfList.getChildAt(1);
    Main.TileHolder[] h0 = (Main.TileHolder[]) row0.getTag();
    Main.TileHolder[] h1 = (Main.TileHolder[]) row1.getTag();
    int[] listLoc = new int[2];
    host.shelfList.getLocationOnScreen(listLoc);
    int r0X = listLoc[0] + row0.getLeft(), r0Y = listLoc[1] + row0.getTop();
    int r1X = listLoc[0] + row1.getLeft(), r1Y = listLoc[1] + row1.getTop();

    // 1. 맨 뒤 바로 앞('라', index 3)을 맨 뒤('마', index 4) 위로 드래그 → 맨 뒤로 이동하고 애니메이션 중에도 되튕기지 않아야 한다.
    dc.startDrag(h1[0]);
    float lastTileCenterX = r1X + (h1[1].root.getLeft() + h1[1].root.getRight()) * 0.5f;
    float lastTileCenterY = r1Y + (h1[1].root.getTop() + h1[1].root.getBottom()) * 0.5f;
    dc.checkSwap(lastTileCenterX, lastTileCenterY);
    relayout.run();
    assertEquals("마", host.sectionAdapter.sections.get(0).items.get(3).title);
    assertEquals("라", host.sectionAdapter.sections.get(0).items.get(4).title);
    assertEquals(4, dc.dragIdx);

    // 밀려난 '마'(h1[0])가 슬라이드 애니메이션 중(translationX로 여전히 4번 자리 위에 보임)이어도 핑퐁으로 되돌아가면 안 된다.
    h1 = (Main.TileHolder[]) host.shelfList.getChildAt(1).getTag();
    float tileStep = h1[1].root.getLeft() - h1[0].root.getLeft();
    h1[0].root.setTranslationX(tileStep);
    dc.checkSwap(lastTileCenterX, lastTileCenterY);
    assertEquals(4, dc.dragIdx);
    assertEquals("라", host.sectionAdapter.sections.get(0).items.get(4).title);
    h1[0].root.setTranslationX(0f);
    dc.finishDrag();

    // 2. 맨 앞('가', index 0)을 마지막 줄 빈 칸(3번째 열)으로 드래그 → 맨 뒤(index 4)로 이동
    relayout.run();
    row0 = host.shelfList.getChildAt(0);
    row1 = host.shelfList.getChildAt(1);
    h0 = (Main.TileHolder[]) row0.getTag();
    h1 = (Main.TileHolder[]) row1.getTag();
    host.shelfList.getLocationOnScreen(listLoc);
    r1X = listLoc[0] + row1.getLeft();
    r1Y = listLoc[1] + row1.getTop();
    assertNull(h1[2].item);
    dc.startDrag(h0[0]);
    float emptySlotX = r1X + (h1[2].root.getLeft() + h1[2].root.getRight()) * 0.5f;
    float emptySlotY = r1Y + (h1[2].root.getTop() + h1[2].root.getBottom()) * 0.5f;
    dc.checkSwap(emptySlotX, emptySlotY);
    relayout.run();
    assertEquals(4, dc.dragIdx);
    assertEquals("가", host.sectionAdapter.sections.get(0).items.get(4).title);
    dc.finishDrag();

    // 3. 첫 항목('나', index 0)을 마지막 줄 아래 여백으로 드래그 → 맨 뒤(index 4)로 이동
    relayout.run();
    row0 = host.shelfList.getChildAt(0);
    row1 = host.shelfList.getChildAt(1);
    h0 = (Main.TileHolder[]) row0.getTag();
    host.shelfList.getLocationOnScreen(listLoc);
    r1X = listLoc[0] + row1.getLeft();
    r1Y = listLoc[1] + row1.getTop();
    dc.startDrag(h0[0]);
    dc.checkSwap(r1X + w * 0.5f, r1Y + row1.getHeight() + host.dp(30));
    relayout.run();
    assertEquals(4, dc.dragIdx);
    assertEquals("나", host.sectionAdapter.sections.get(0).items.get(4).title);

    // 4. 같은 드래그 중 첫 줄 위 여백으로 올리면 맨 앞(index 0)으로 이동
    row0 = host.shelfList.getChildAt(0);
    host.shelfList.getLocationOnScreen(listLoc);
    r0X = listLoc[0] + row0.getLeft();
    r0Y = listLoc[1] + row0.getTop();
    dc.checkSwap(r0X + w * 0.5f, r0Y - host.dp(10));
    relayout.run();
    assertEquals(0, dc.dragIdx);
    assertEquals("나", host.sectionAdapter.sections.get(0).items.get(0).title);
    dc.finishDrag();
  }

  Bitmap draw() {
    Bitmap result = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
    reader.onDraw(new Canvas(result));
    return result;
  }

  void decode(int i) {
    Bitmap image = Bitmap.createBitmap(50, 100, Bitmap.Config.ARGB_8888);
    image.eraseColor(colors[i % colors.length]);
    reader.pageDecoded(i, image);
  }

  void assertVisible(int page) {
    Bitmap rendered = draw();
    int[] spread = reader.spread(page);
    boolean pair = spread.length == 2;
    assertEquals(
        colors[spread[0] % colors.length],
        rendered.getPixel(pair ? (reader.rtl ? 75 : 25) : 50, 50));
    if (pair)
      assertEquals(colors[spread[1] % colors.length], rendered.getPixel(reader.rtl ? 25 : 75, 50));
  }

  void exercise(int mode, boolean rtl, int effect) {
    reader.mode = mode;
    reader.rtl = rtl;
    reader.effect = effect;
    reader.tapEffect = effect;
    draw();
    for (int i : reader.spread(0)) decode(i);
    assertVisible(0);
    for (int k = 0; k < 10; k++) {
      int from = reader.page, dir = k < 6 ? 1 : -1, to = reader.next(dir);
      int[] target = reader.spread(to);
      if (k % 2 == 0) reader.animateTurn(dir);
      else {
        reader.startTurn(dir);
        reader.progress = .4f;
        reader.settle(true);
      }
      if (reader.waitingToCommit) {
        assertVisible(from);
        for (int i : target) {
          if (!reader.window.has(i)) {
            assertVisible(from);
            decode(i);
          }
        }
      }
      if (effect != 2) {
        assertNotNull(reader.animator);
        for (int frame = 1; frame < 10; frame++) {
          reader.progress = frame / 10f;
          Bitmap b = draw();
          int content = 0;
          for (int y = 5; y < 100; y += 10)
            for (int x = 5; x < 100; x += 10) if (b.getPixel(x, y) != reader.paper) content++;
          assertTrue("blank transition frame " + frame, content >= 25);
        }
        reader.animator.end();
      }
      reader.images.evictAll(); // Scroll cache eviction must never replace the displayed sheet.
      assertVisible(target[0]);
      assertEquals(target[0], reader.page);
    }
  }

  @Test
  public void rtlSinglePageCurl() {
    exercise(1, true, 0);
  }

  @Test
  public void rtlTwoPageCurl() {
    exercise(2, true, 0);
  }

  @Test
  public void ltrTwoPageCurl() {
    exercise(2, false, 0);
  }

  @Test
  public void ltrSinglePageSlide() {
    exercise(1, false, 1);
  }

  @Test
  public void instantTwoPageTurn() {
    exercise(2, true, 2);
  }

  @Test
  public void seekRetainsEntireOldSpreadUntilBothNewPagesArrive() {
    reader.mode = 2;
    draw();
    decode(0);
    decode(1);
    assertVisible(0);
    reader.seek(12);
    assertVisible(0);
    decode(13);
    assertVisible(0);
    decode(12);
    assertVisible(12);
    reader.seek(22);
    draw();
    reader.seek(4);
    draw();
    decode(22);
    decode(23);
    assertVisible(12);
    decode(4);
    assertVisible(12);
    decode(5);
    assertVisible(4);
  }

  @Test
  public void touchZoneOverlayDragsBoundariesSavesAndAppliesAsymmetricTapZones() {
    host.reader = reader;
    host.frame = new android.widget.FrameLayout(host);
    host.frame.addView(reader, -1, -1);
    int w = host.dp(360), h = host.dp(720);
    host.frame.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
        android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY));
    host.frame.layout(0, 0, w, h);

    // 메뉴가 열려 있는 상태에서 터치 범위 설정을 열면 메뉴는 닫히고 전체 화면 오버레이가 뜬다.
    host.toggleReaderMenu();
    assertNotNull(host.overlay);
    host.openTouchZoneEditor();
    assertNull(host.overlay);
    assertNotNull(host.touchZoneOverlay);

    TouchZoneOverlay tz = host.touchZoneOverlay;
    tz.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
        android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY));
    tz.layout(0, 0, w, h);

    // 실제 캔버스 그리기가 예외 없이 동작해야 한다.
    Bitmap preview = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    tz.draw(new Canvas(preview));
    preview.recycle();

    long t = android.os.SystemClock.uptimeMillis();
    float midY = h * 0.45f;

    // 1. 왼쪽 경계(0.33)를 오른쪽(0.58)으로 드래그 (가운데 50%를 넘어 비대칭 배치)
    float startL = w * tz.left;
    float targetL = w * 0.58f;
    android.view.MotionEvent d1 = android.view.MotionEvent.obtain(t, t, 0, startL, midY, 0);
    android.view.MotionEvent m1 = android.view.MotionEvent.obtain(t, t + 20, 2, targetL, midY, 0);
    android.view.MotionEvent u1 = android.view.MotionEvent.obtain(t, t + 40, 1, targetL, midY, 0);
    tz.canvas.onTouchEvent(d1);
    tz.canvas.onTouchEvent(m1);
    tz.canvas.onTouchEvent(u1);
    d1.recycle();
    m1.recycle();
    u1.recycle();
    assertEquals(0.58f, tz.left, 0.02f);

    // 2. 오른쪽 경계(0.67)를 0.80으로 드래그
    float startR = w * tz.right;
    float targetR = w * 0.80f;
    android.view.MotionEvent d2 = android.view.MotionEvent.obtain(t + 50, t + 50, 0, startR, midY, 0);
    android.view.MotionEvent m2 = android.view.MotionEvent.obtain(t + 50, t + 70, 2, targetR, midY, 0);
    android.view.MotionEvent u2 = android.view.MotionEvent.obtain(t + 50, t + 90, 1, targetR, midY, 0);
    tz.canvas.onTouchEvent(d2);
    tz.canvas.onTouchEvent(m2);
    tz.canvas.onTouchEvent(u2);
    d2.recycle();
    m2.recycle();
    u2.recycle();
    assertEquals(0.80f, tz.right, 0.02f);

    // 3. 저장 버튼 실행 → prefs와 reader에 반영되고 오버레이가 닫힌다.
    tz.listener.onSave(tz.left, tz.right);
    assertNull(host.touchZoneOverlay);
    assertEquals(0.58f, reader.tapLeft, 0.02f);
    assertEquals(0.80f, reader.tapRight, 0.02f);

    // 4. 비대칭 영역 실제 탭 동작 검증 (rtl=true, width=w):
    //    55% 위치는 화면 중앙 오른쪽이지만 tapLeft(58%) 안쪽이므로 '왼쪽 영역(다음 페이지)'으로 동작해야 한다.
    reader.mode = 1;
    reader.rtl = true;
    reader.effect = 2;
    reader.tapEffect = 2;
    reader.layout(0, 0, w, h);
    draw();
    decode(0);
    decode(1);
    assertEquals(0, reader.page);
    tap(t + 200, w * 0.55f);
    assertEquals(1, reader.page);
    // 68% 위치는 가운데 메뉴 영역 → 메뉴 토글, 페이지 유지
    tap(t + 260, w * 0.68f);
    assertEquals(1, reader.page);
    assertNotNull(host.overlay);
    host.toggleReaderMenu();
    // 90% 위치는 오른쪽 영역 → 이전 페이지(0쪽)
    tap(t + 320, w * 0.90f);
    assertEquals(0, reader.page);

    // 5. 뒤로가기 시 터치 범위 오버레이만 닫히고 리더는 유지된다.
    host.openTouchZoneEditor();
    assertNotNull(host.touchZoneOverlay);
    host.onBackPressed();
    assertNull(host.touchZoneOverlay);
    assertSame(reader, host.reader);
  }

  private byte[] pngBytes(int w, int h, int color) {
    Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    bmp.eraseColor(color);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
    bmp.recycle();
    return out.toByteArray();
  }

  @Test
  @Config(qualifiers = "w720dp-h600dp")
  public void titleTapTogglesImageInfoPersistsAndSplitsByReadingDirection() throws Exception {
    File file = new File(host.getCacheDir(), "image-info-test.zip");
    try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
      byte[][] imgs = {
        pngBytes(120, 180, Color.RED),
        pngBytes(140, 200, Color.GREEN),
        pngBytes(240, 160, Color.BLUE),
        pngBytes(110, 170, Color.YELLOW),
      };
      String[] names = {"vol01/001.png", "vol01/002.png", "vol01/003.png", "vol01/004.png"};
      for (int i = 0; i < imgs.length; i++) {
        out.putNextEntry(new ZipEntry(names[i]));
        out.write(imgs[i]);
        out.closeEntry();
      }
    }
    Archive archive = new Archive(host, Uri.fromFile(file).toString(), null);
    // 실제 decode 호출을 통해 Archive.pageMeta에 원본 해상도가 캐시되는지 함께 검증한다.
    Bitmap b0 = archive.decode(0, 800, 1200);
    Bitmap b1 = archive.decode(1, 800, 1200);
    Bitmap b2 = archive.decode(2, 800, 1200);
    Bitmap b3 = archive.decode(3, 800, 1200);
    Reader r = new Reader(host, archive, host.db.get(1));
    try {
      r.checked = r.count();
      r.solo = false;
      r.mode = 2; // 두 페이지 보기
      r.rtl = true; // 우→좌
      r.landscape.set(2); // 3쪽은 가로 양면 이미지
      host.reader = r;
      host.frame = new android.widget.FrameLayout(host);
      host.frame.addView(r, -1, -1);
      int w = host.dp(720), h = host.dp(600);
      Runnable relayout =
          () -> {
            host.frame.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY));
            host.frame.layout(0, 0, w, h);
          };
      relayout.run();
      r.pageDecoded(0, b0);
      r.pageDecoded(1, b1);
      r.pageDecoded(2, b2);
      r.pageDecoded(3, b3);

      // 1. 기본값 OFF: 메뉴 열었을 때 이미지 정보는 숨겨져 있다.
      host.prefs.edit().remove(Main.PREF_READER_IMAGE_INFO).apply();
      host.toggleReaderMenu();
      assertFalse(host.isReaderImageInfoEnabled());
      assertEquals(android.view.View.GONE, host.readerInlineInfoHost.getVisibility());
      assertEquals(android.view.View.GONE, host.readerStackedInfoHost.getVisibility());

      // 2. 상단 제목 터치 → ON + 기억 + 제목과 읽기방향 사이에 인라인 배치
      host.readerTitleSlot.performClick();
      relayout.run();
      assertTrue(host.isReaderImageInfoEnabled());
      assertTrue(host.prefs.getBoolean(Main.PREF_READER_IMAGE_INFO, false));
      assertEquals(android.view.View.VISIBLE, host.readerInlineInfoHost.getVisibility());
      assertEquals(android.view.View.GONE, host.readerStackedInfoHost.getVisibility());
      assertEquals(android.view.View.VISIBLE, host.readerInfoSplit.getVisibility());
      assertEquals(android.view.View.GONE, host.readerInfoSingle.getVisibility());
      // 제목 → 인라인 정보 → 읽기 방향 순서 및 겹침 없음 확인
      assertTrue(host.readerTitleSlot.getRight() <= host.readerInlineInfoHost.getLeft());
      assertTrue(host.readerInlineInfoHost.getRight() <= host.directionButton.getLeft());
      assertTrue(host.readerInlineInfoHost.getWidth() > host.dp(200));

      // 3. 우→좌(RTL): 우측 = 앞페이지(1p, 001.png, 120×180), 좌측 = 뒷페이지(2p, 002.png, 140×200)
      assertEquals("1p", host.readerInfoRightBadge.getText().toString());
      assertEquals("001.png", host.readerInfoRightName.getText().toString());
      assertTrue(host.readerInfoRightMeta.getText().toString().contains("120×180"));
      assertEquals("2p", host.readerInfoLeftBadge.getText().toString());
      assertEquals("002.png", host.readerInfoLeftName.getText().toString());
      assertTrue(host.readerInfoLeftMeta.getText().toString().contains("140×200"));

      // 4. 좌→우(LTR)로 방향 전환 시 좌측 = 앞페이지(1p), 우측 = 뒷페이지(2p)로 즉시 반전
      r.saveDirection(false, false);
      assertEquals("1p", host.readerInfoLeftBadge.getText().toString());
      assertEquals("001.png", host.readerInfoLeftName.getText().toString());
      assertTrue(host.readerInfoLeftMeta.getText().toString().contains("120×180"));
      assertEquals("2p", host.readerInfoRightBadge.getText().toString());
      assertEquals("002.png", host.readerInfoRightName.getText().toString());
      assertTrue(host.readerInfoRightMeta.getText().toString().contains("140×200"));

      // 5. 메뉴 닫고 다시 열어도 ON 상태가 기억되어 그대로 표시된다.
      host.toggleReaderMenu();
      assertNull(host.overlay);
      host.toggleReaderMenu();
      assertNotNull(host.overlay);
      assertEquals(android.view.View.VISIBLE, host.readerInlineInfoHost.getVisibility());
      assertEquals("1p", host.readerInfoLeftBadge.getText().toString());
      assertEquals("2p", host.readerInfoRightBadge.getText().toString());

      // 6. 가로 양면 단일 페이지(3쪽): 가운데 단일 카드로 표시 + 양면 표기
      r.seek(2);
      assertEquals(android.view.View.GONE, host.readerInfoSplit.getVisibility());
      assertEquals(android.view.View.VISIBLE, host.readerInfoSingle.getVisibility());
      assertEquals("3p", host.readerInfoSingleBadge.getText().toString());
      assertEquals("003.png", host.readerInfoSingleName.getText().toString());
      assertTrue(host.readerInfoSingleMeta.getText().toString().contains("240×160"));
      assertTrue(host.readerInfoSingleMeta.getText().toString().contains("양면"));

      // 7. 마지막 홀수 단면 페이지(4쪽): 2페이지 보기에서 방향에 맞는 한쪽에만 표시
      r.seek(3);
      assertEquals(android.view.View.VISIBLE, host.readerInfoSplit.getVisibility());
      // 현재 LTR이므로 좌측=4p, 우측=빈 칸(—)
      assertEquals("4p", host.readerInfoLeftBadge.getText().toString());
      assertEquals(android.view.View.VISIBLE, host.readerInfoRightEmpty.getVisibility());
      // RTL로 전환하면 우측=4p, 좌측=빈 칸(—)
      r.saveDirection(true, false);
      assertEquals("4p", host.readerInfoRightBadge.getText().toString());
      assertEquals(android.view.View.VISIBLE, host.readerInfoLeftEmpty.getVisibility());

      // 8. 제목을 다시 터치 → OFF + 기억 + 원래 레이아웃 복귀
      host.readerTitleSlot.performClick();
      assertFalse(host.isReaderImageInfoEnabled());
      assertFalse(host.prefs.getBoolean(Main.PREF_READER_IMAGE_INFO, true));
      assertEquals(android.view.View.GONE, host.readerInlineInfoHost.getVisibility());
      assertEquals(android.view.View.GONE, host.readerStackedInfoHost.getVisibility());
      assertEquals(
          1f,
          ((android.widget.LinearLayout.LayoutParams) host.readerTitleSlot.getLayoutParams()).weight,
          0.01f);
    } finally {
      r.close();
      r.io.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
      host.reader = null;
    }
  }

  @Test
  @Config(qualifiers = "w360dp-h740dp")
  public void narrowPortraitStacksImageInfoWithoutCramming() {
    host.reader = reader;
    reader.mode = 1;
    reader.rtl = true;
    host.frame = new android.widget.FrameLayout(host);
    host.frame.addView(reader, -1, -1);
    int w = host.dp(360), h = host.dp(740);
    host.frame.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
        android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY));
    host.frame.layout(0, 0, w, h);

    host.prefs.edit().putBoolean(Main.PREF_READER_IMAGE_INFO, true).apply();
    host.toggleReaderMenu();
    host.frame.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
        android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY));
    host.frame.layout(0, 0, w, h);

    // 좁은 세로 화면에서는 제목과 읽기방향 사이에 억지로 우겨넣지 않고 하단 전용 행으로 깔끔히 배치한다.
    assertEquals(android.view.View.GONE, host.readerInlineInfoHost.getVisibility());
    assertEquals(android.view.View.VISIBLE, host.readerStackedInfoHost.getVisibility());
    assertEquals(
        1f,
        ((android.widget.LinearLayout.LayoutParams) host.readerTitleSlot.getLayoutParams()).weight,
        0.01f);
    assertTrue(host.readerStackedInfoHost.getWidth() > host.dp(300));
    assertEquals("1p", host.readerInfoSingleBadge.getText().toString());
    assertEquals("0.png", host.readerInfoSingleName.getText().toString());
  }

  @Test
  public void seekToBackInDualModeScansAroundTargetWithoutSpreadFlicker() throws Exception {
    File file = new File(host.getCacheDir(), "wide-seek-flicker.zip");
    java.util.Set<Integer> widePages =
        new java.util.HashSet<>(java.util.Arrays.asList(3, 6, 9, 12, 15, 22, 28));
    byte[] portrait = pngBytes(100, 160, Color.GRAY);
    byte[] landscape = pngBytes(240, 160, Color.BLUE);
    try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
      for (int i = 0; i < 42; i++) {
        out.putNextEntry(new ZipEntry(String.format(java.util.Locale.US, "%03d.png", i + 1)));
        out.write(widePages.contains(i) ? landscape : portrait);
        out.closeEntry();
      }
    }
    Library.Book book = host.db.get(1);
    book.changed = 987654L;
    book.size = file.length();
    book.page = 0;
    Archive archive = new Archive(host, Uri.fromFile(file).toString(), null);
    Reader r = new Reader(host, archive, book);
    try {
      r.solo = false;
      r.mode = 2; // 두 페이지 보기
      r.rtl = true;
      host.reader = r;
      r.seek(34);

      int[] lastSpread = r.spread(34);
      assertArrayEquals(new int[] {34, 35}, lastSpread);
      int flips = 0;

      r.inspectGeometry();
      long deadline = System.currentTimeMillis() + 5000L;
      while ((r.checking || r.nextGeometryBatch(34) != null)
          && System.currentTimeMillis() < deadline) {
        Thread.sleep(10);
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        int[] cur = r.spread(34);
        if (!java.util.Arrays.equals(lastSpread, cur)) {
          flips++;
          lastSpread = cur;
        }
      }
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
      int[] finalSpread = r.spread(34);
      if (!java.util.Arrays.equals(lastSpread, finalSpread)) flips++;

      // 직전 양면 페이지(28)가 확정되며 [34, 35] -> [33, 34]로 정확히 1회만 전환되고 중간 깜빡임이 없다.
      assertFalse(r.checking);
      assertArrayEquals(new int[] {33, 34}, finalSpread);
      assertEquals(1, flips);
      // 현재 페이지 짝짓기에 무관한 앞쪽 구간(0쪽)은 굳이 스캔하지 않는다.
      assertFalse(r.inspected.get(0));
      assertTrue(r.landscape.get(28));
    } finally {
      r.close();
      r.io.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
      host.reader = null;
    }

    // 닫은 뒤 다시 열면 검사 이력(inspected)과 양면 위치(landscape)가 복원되어 즉시 확정된다.
    Archive archive2 = new Archive(host, Uri.fromFile(file).toString(), null);
    Reader r2 = new Reader(host, archive2, book);
    try {
      r2.solo = false;
      r2.mode = 2;
      r2.seek(34);
      assertArrayEquals(new int[] {33, 34}, r2.spread(34));
      assertNull(r2.nextGeometryBatch(34));
    } finally {
      r2.close();
      r2.io.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
    }
  }

  @Test
  public void fitHeightAllowsSwipeTurnAtHorizontalEdgeAndAvoidsHardwareLayer() {
    assertEquals(android.view.View.LAYER_TYPE_NONE, reader.getLayerType());
    reader.mode = 1;
    reader.fit = 2; // 높이 맞춤
    reader.rtl = true;
    reader.effect = 2;
    reader.tapEffect = 2;
    reader.layout(0, 0, 100, 100);
    draw();
    Bitmap wide = Bitmap.createBitmap(260, 100, Bitmap.Config.ARGB_8888);
    wide.eraseColor(Color.RED);
    reader.pageDecoded(0, wide);
    decode(1);
    assertEquals(0, reader.page);

    // fitPanX가 이미 왼쪽 끝(+1)에 도달한 상태에서 오른쪽으로 더 끌면(RTL 다음 장) 스와이프 넘김이 동작해야 한다.
    reader.fitPanX = 1f;
    assertFalse("panFit must return false when already at horizontal edge", reader.panFit(20f, 0f));

    long t = android.os.SystemClock.uptimeMillis();
    touch(t, t, 0, 20, 50);
    touch(t, t + 30, 2, 70, 50);
    touch(t, t + 60, 1, 90, 50);
    assertEquals("swipe should turn to page 1 at horizontal edge in fit-height mode", 1, reader.page);
  }

  @Test
  public void verticalModeDisablesEdgeLongPressAndTouchZoneAppliesCompatInsets() {
    reader.mode = 3; // 세로 스크롤
    reader.longPressVolume = true;
    reader.layout(0, 0, 1000, 1600);
    long t = android.os.SystemClock.uptimeMillis();
    touch(t, t, 0, 100f, 800f);
    assertFalse("vertical scroll mode must not arm edge long press", reader.edgeLongPressArmed);
    assertFalse(reader.handleLongPressAt(100f));

    // TouchZoneOverlay가 WindowInsetsCompat(시스템바 + 컷아웃)으로 좌/우/하단 마진을 반영한다.
    TouchZoneOverlay tz = new TouchZoneOverlay(host, 0.33f, 0.67f, true, false, null);
    androidx.core.view.WindowInsetsCompat insets =
        new androidx.core.view.WindowInsetsCompat.Builder()
            .setInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars(),
                androidx.core.graphics.Insets.of(24, 0, 32, 48))
            .build();
    androidx.core.view.ViewCompat.dispatchApplyWindowInsets(tz, insets);
    android.widget.FrameLayout.LayoutParams lp =
        (android.widget.FrameLayout.LayoutParams) tz.controls.getLayoutParams();
    assertEquals(host.dp(16) + 24, lp.leftMargin);
    assertEquals(host.dp(16) + 32, lp.rightMargin);
    assertEquals(host.dp(18) + 48, lp.bottomMargin);
  }
}
