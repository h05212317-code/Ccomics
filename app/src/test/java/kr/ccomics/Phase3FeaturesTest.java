package kr.ccomics;

import static org.junit.Assert.*;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.*;
import android.net.Uri;
import android.view.*;
import android.widget.FrameLayout;
import android.widget.Switch;
import android.widget.TextView;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import okhttp3.mockwebserver.*;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class Phase3FeaturesTest {
  @After
  public void tearDown() {
    WebDav.lanDirectEnabled = false;
    WebDav.clearLanRoots();
    Context ctx = RuntimeEnvironment.getApplication();
    ctx.getSharedPreferences("options", 0).edit().clear().apply();
  }

  private static Switch findSwitch(View v, String desc) {
    if (v instanceof Switch && desc.equals(String.valueOf(v.getContentDescription()))) {
      return (Switch) v;
    }
    if (v instanceof ViewGroup) {
      ViewGroup vg = (ViewGroup) v;
      for (int i = 0; i < vg.getChildCount(); i++) {
        Switch found = findSwitch(vg.getChildAt(i), desc);
        if (found != null) return found;
      }
    }
    return null;
  }

  private static TextView findText(View v, String exact) {
    if (v instanceof TextView && exact.equals(String.valueOf(((TextView) v).getText()))) {
      return (TextView) v;
    }
    if (v instanceof ViewGroup) {
      ViewGroup vg = (ViewGroup) v;
      for (int i = 0; i < vg.getChildCount(); i++) {
        TextView found = findText(vg.getChildAt(i), exact);
        if (found != null) return found;
      }
    }
    return null;
  }

  private static byte[] encodeBitmap(int w, int h, Bitmap.CompressFormat fmt, int color) {
    Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    b.eraseColor(color);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    b.compress(fmt, 85, out);
    b.recycle();
    return out.toByteArray();
  }

  private static File createRealImageZip(File dir, String name, int pages) throws IOException {
    byte[] png = encodeBitmap(64, 96, Bitmap.CompressFormat.PNG, Color.BLUE);
    File f = new File(dir, name);
    try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(f))) {
      for (int i = 0; i < pages; i++) {
        out.putNextEntry(new ZipEntry(String.format(Locale.US, "%03d.png", i + 1)));
        out.write(png);
        out.closeEntry();
      }
    }
    return f;
  }

  @Test
  public void allPhase3FeatureTogglesDefaultToOff() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("INSERT INTO books(id,title,grp,pages) VALUES(1,'3단계 1권','series:p3',10)");

      host.settings();
      String[] libSwitches = {
        "고속 서재 렌더링 (RecyclerView)",
        "PC 서버 LAN 직결 자동 전환",
        "PC 서버 빠른 JSON 인덱스·표지 캐시",
        "QR 코드 원클릭 연결 허용",
        "ComicInfo 작가·장르·줄거리·자동 방향",
        "PDF · 7z(CB7) 확장 포맷 지원"
      };
      for (String s : libSwitches) {
        Switch sw = findSwitch(host.settingsOverlay, s);
        assertNotNull("Library switch missing: " + s, sw);
        assertFalse("Phase 3 library switch must default OFF: " + s, sw.isChecked());
      }
      host.closeSettings();

      File zip = createRealImageZip(host.getCacheDir(), "p3-toggles.zip", 4);
      Reader r = new Reader(host, new Archive(host, Uri.fromFile(zip).toString(), null), lib.get(1));
      host.reader = r;
      try {
        host.readerSettings();
        String[] readerSwitches = {"웹툰 초장축 타일링 렌더링", "썸네일 그리드 페이지 점프"};
        for (String s : readerSwitches) {
          Switch sw = findSwitch(host.settingsOverlay, s);
          assertNotNull("Reader switch missing: " + s, sw);
          assertFalse("Phase 3 reader switch must default OFF: " + s, sw.isChecked());
        }
      } finally {
        host.closeSettings();
        r.close();
        host.reader = null;
      }
    }
  }

  @Test
  public void pcLanDirectSwitchAndFastJsonIndexWorkWithSafeFallback() throws Exception {
    assertTrue(WebDav.isPrivateLanUrl("http://192.168.0.15:17820/ccomics/"));
    assertTrue(WebDav.isPrivateLanUrl("http://10.0.0.5:17820/ccomics/"));
    assertTrue(WebDav.isPrivateLanUrl("http://100.88.12.3:17820/ccomics/"));
    assertFalse(WebDav.isPrivateLanUrl("http://8.8.8.8:17820/ccomics/"));
    assertFalse(WebDav.isPrivateLanUrl("http://evil.example/ccomics/"));

    byte[] jpg = encodeBitmap(48, 64, Bitmap.CompressFormat.JPEG, Color.RED);
    String indexJson =
        "{\"version\":1,\"files\":[{\"path\":\"만화/원피스 1권.zip\",\"size\":1234,\"mtime\":1700000000000,\"cover\":\"abc123.jpg\"}]}";
    MockWebServer lanServer = new MockWebServer();
    lanServer.setDispatcher(
        new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest r) {
            String path = r.getPath();
            if ("HEAD".equals(r.getMethod())) {
              return new MockResponse().setResponseCode(200);
            }
            if (path.endsWith("/.ccomics/index.json")) {
              if ("\"v1\"".equals(r.getHeader("If-None-Match"))) {
                return new MockResponse().setResponseCode(304);
              }
              return new MockResponse()
                  .setResponseCode(200)
                  .setHeader("ETag", "\"v1\"")
                  .setBody(indexJson);
            }
            if (path.endsWith("/.ccomics/covers/abc123.jpg")) {
              return new MockResponse()
                  .setResponseCode(200)
                  .setBody(new okio.Buffer().write(jpg));
            }
            return new MockResponse().setResponseCode(404);
          }
        });
    lanServer.start(java.net.InetAddress.getByName("127.0.0.1"), 0);
    try {
      String remoteRoot = "https://my-pc.ts.net/ccomics/";
      String lanRoot = "http://127.0.0.1:" + lanServer.getPort() + "/ccomics/";
      String canonicalFile = remoteRoot + "만화/원피스 1권.zip";
      WebDav.registerLanRoot(remoteRoot, lanRoot);

      // 기본 OFF: LAN 직결로 전환하지 않음
      WebDav.lanDirectEnabled = false;
      assertEquals(canonicalFile, WebDav.resolveTransportUrl(canonicalFile, ""));

      // ON: 로컬 LAN 응답 시 LAN 주소로 자동 전환
      WebDav.lanDirectEnabled = true;
      String resolved = WebDav.resolveTransportUrl(canonicalFile, "");
      assertTrue("Should route via LAN when reachable: " + resolved, resolved.startsWith(lanRoot));

      // JSON 인덱스 1회 GET + ETag 304 + 사전 표지 GET 검증
      WebDav.FastIndexResult r1 = WebDav.fetchFastIndex(remoteRoot, "", "");
      assertNotNull(r1);
      assertFalse(r1.notModified);
      assertEquals("\"v1\"", r1.etag);
      assertEquals(1, r1.items.size());
      assertEquals("만화/원피스 1권.zip", r1.items.get(0).relPath);
      assertEquals("abc123.jpg", r1.items.get(0).cover);

      WebDav.FastIndexResult r304 = WebDav.fetchFastIndex(remoteRoot, "", "\"v1\"");
      assertNotNull(r304);
      assertTrue(r304.notModified);

      byte[] fetchedCover = WebDav.fetchPrebuiltCover(remoteRoot, "", "abc123.jpg");
      assertNotNull(fetchedCover);
      assertEquals(jpg.length, fetchedCover.length);

      // LAN 서버 종료 후 무효화하면 원본 HTTPS로 안전하게 폴백
      lanServer.shutdown();
      WebDav.invalidateLanReachability();
      assertEquals(canonicalFile, WebDav.resolveTransportUrl(canonicalFile, ""));
    } finally {
      try {
        lanServer.shutdown();
      } catch (Exception ignored) {
      }
    }
  }

  @Test
  public void qrPairingParsesSafelyAndRespectsDefaultOffGuard() throws Exception {
    String pairStr =
        "ccomics://pair?url=https%3A%2F%2Fpc.ts.net%2Fccomics%2F&lan=http%3A%2F%2F192.168.0.10%3A17820%2Fccomics%2F&user=admin&pass=secret";
    SourceConnectorUi.PairingPayload p = SourceConnectorUi.parsePairingInput(pairStr);
    assertNotNull(p);
    assertEquals("https://pc.ts.net/ccomics/", p.url);
    assertEquals("http://192.168.0.10:17820/ccomics/", p.lanUrl);
    assertEquals("admin", p.user);
    assertEquals("secret", p.pass);

    // 외부 공개 HTTP 주소를 lan으로 끼워 넣어도 차단된다.
    SourceConnectorUi.PairingPayload badLan =
        SourceConnectorUi.parsePairingInput(
            "https://u:pw@pc.ts.net/ccomics/?lan=http://public.evil/ccomics/");
    assertNotNull(badLan);
    assertEquals("", badLan.lanUrl);

    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();

    // 기본 OFF에서는 연결 대신 설정 안내 다이얼로그를 표시한다.
    SourceConnectorUi.handlePairingIntentUri(host, Uri.parse(pairStr));
    AlertDialog offDlg = ShadowAlertDialog.getLatestAlertDialog();
    assertNotNull(offDlg);
    assertEquals("QR 코드 연결 꺼짐", Shadows.shadowOf(offDlg).getTitle().toString());
    offDlg.dismiss();

    // ON으로 바꾸면 연결 확인 다이얼로그가 열린다.
    host.prefs.edit().putBoolean(WebDav.PREF_QR_PAIRING, true).apply();
    SourceConnectorUi.handlePairingIntentUri(host, Uri.parse(pairStr));
    AlertDialog onDlg = ShadowAlertDialog.getLatestAlertDialog();
    assertNotNull(onDlg);
    assertEquals("QR 코드 PC 서버 연결", Shadows.shadowOf(onDlg).getTitle().toString());
    assertTrue(Shadows.shadowOf(onDlg).getMessage().toString().contains("192.168.0.10"));
    onDlg.dismiss();
  }

  @Test
  public void comicInfoExtendedMetadataAndAutoRtlAndExtraFormatsWork() throws Exception {
    String xml =
        "<?xml version=\"1.0\"?><ComicInfo>"
            + "<Series>드래곤볼</Series><Number>1</Number>"
            + "<Writer>토리야마 아키라</Writer><Genre>액션, 모험</Genre>"
            + "<Publisher>슈에이샤</Publisher><Year>1984</Year>"
            + "<Summary>일곱 개의 드래곤볼을 찾아 떠나는 모험 이야기</Summary>"
            + "<Manga>No</Manga></ComicInfo>";
    Archive.ComicInfo ci =
        Archive.parseComicInfo(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    assertNotNull(ci);
    assertEquals("토리야마 아키라", ci.writer);
    assertEquals("액션, 모험", ci.genre);
    assertEquals("슈에이샤", ci.publisher);
    assertEquals("1984", ci.year);
    assertEquals("No", ci.manga);

    // 7z(CB7) 실제 아카이브 생성 및 Archive 열기·디코딩·ComicInfo 추출 검증
    assertFalse(Archive.isSupportedComicFile("book.cb7", false));
    assertFalse(Archive.isSupportedComicFile("book.pdf", false));
    assertTrue(Archive.isSupportedComicFile("book.cb7", true));
    assertTrue(Archive.isSupportedComicFile("book.pdf", true));
    assertTrue(RemoteBooks.fileName("https://pc.example/test.pdf").endsWith(".pdf"));
    assertTrue(RemoteBooks.fileName("https://pc.example/test.cb7").endsWith(".cb7"));
    assertTrue(RemoteBooks.fileName("https://pc.example/test.cbz").endsWith(".zip"));

    Context ctx = RuntimeEnvironment.getApplication();
    File cb7 = new File(ctx.getCacheDir(), "sample-p3.cb7");
    byte[] img1 = encodeBitmap(16, 24, Bitmap.CompressFormat.PNG, Color.GREEN);
    byte[] img2 = encodeBitmap(32, 20, Bitmap.CompressFormat.PNG, Color.YELLOW);
    try (SevenZOutputFile out7z = new SevenZOutputFile(cb7)) {
      SevenZArchiveEntry e1 = new SevenZArchiveEntry();
      e1.setName("001.png");
      e1.setSize(img1.length);
      out7z.putArchiveEntry(e1);
      out7z.write(img1);
      out7z.closeArchiveEntry();

      SevenZArchiveEntry e2 = new SevenZArchiveEntry();
      e2.setName("002.png");
      e2.setSize(img2.length);
      out7z.putArchiveEntry(e2);
      out7z.write(img2);
      out7z.closeArchiveEntry();

      byte[] xmlBytes = xml.getBytes(StandardCharsets.UTF_8);
      SevenZArchiveEntry ec = new SevenZArchiveEntry();
      ec.setName("ComicInfo.xml");
      ec.setSize(xmlBytes.length);
      out7z.putArchiveEntry(ec);
      out7z.write(xmlBytes);
      out7z.closeArchiveEntry();
    }

    try (Archive a = new Archive(ctx, Uri.fromFile(cb7).toString(), null)) {
      assertEquals(2, a.pages.size());
      assertNotNull(a.comicInfo);
      assertEquals("토리야마 아키라", a.comicInfo.writer);
      assertFalse(a.landscape(0));
      assertTrue(a.landscape(1));
      Bitmap dec = a.decode(0, 400, 600);
      assertNotNull(dec);
      assertEquals(16, dec.getWidth());
      dec.recycle();
      assertFalse(a.fingerprint().isEmpty());
    }

    // DB v7 저장 + 작가/장르 검색 + Reader 자동 RTL/LTR 판정 (기본 OFF → ON 전환 검증)
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs.edit().clear().putBoolean("rtl", true).apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("DELETE FROM books");
      lib.exec("INSERT INTO books(id,source,url,title,series,grp,pages) VALUES(1,1,?,'드래곤볼 1권','드래곤볼','series:db',2)",
          Uri.fromFile(cb7).toString());
      Library.Book b = lib.get(1);
      lib.applyComicInfo(b, ci);
      Library.Book reloaded = lib.get(1);
      assertEquals("토리야마 아키라", reloaded.writer);
      assertEquals("No", reloaded.manga);

      Main.SeriesEntry entry =
          new Main.SeriesEntry("series:db", Collections.singletonList(reloaded), true, Collections.emptySet(), true);
      assertFalse("Writer search must stay off when flag is false", entry.matches("", 0, "토리야마", false));
      assertTrue("Writer search works when flag is true", entry.matches("", 0, "토리야마", true));
      assertTrue("Genre search works when flag is true", entry.matches("", 0, "모험", true));

      try (Archive a = new Archive(host, Uri.fromFile(cb7).toString(), null)) {
        Reader r = new Reader(host, a, reloaded);
        try {
          // 기본 OFF: 전역 기본 RTL(true) 유지
          assertTrue(r.rtl);
          // ON: ComicInfo <Manga>No</Manga> 반영해 LTR(false) 자동 전환
          host.prefs.edit().putBoolean(Library.PREF_COMIC_INFO_EXTENDED, true).apply();
          r.readSettings();
          assertFalse(r.rtl);
        } finally {
          r.close();
        }
      }
    } finally {
      cb7.delete();
    }
  }

  @Test
  public void webtoonTilingThumbGridAndRecyclerShelfRespectToggles() throws Exception {
    // 1) 웹툰 타일링 임계값 및 BitmapRegionDecoder 실동작 검증
    assertFalse(WebtoonTileCache.shouldTile(800, 1200));
    assertTrue(WebtoonTileCache.shouldTile(320, 2000));
    assertTrue(WebtoonTileCache.shouldTile(1200, 5000));

    byte[] tallJpg = encodeBitmap(320, 2000, Bitmap.CompressFormat.JPEG, Color.CYAN);
    WebtoonTileCache cache = new WebtoonTileCache();
    try {
      WebtoonTileCache.TiledPage tp = cache.openPage(0, tallJpg);
      assertNotNull(tp);
      assertEquals(320, tp.rawWidth);
      assertEquals(2000, tp.rawHeight);
      assertTrue(tp.tileCount >= 2);
      Bitmap t0 = tp.decodeTile(0, 720);
      Bitmap t1 = tp.decodeTile(1, 720);
      assertNotNull(t0);
      assertNotNull(t1);
      t0.recycle();
      t1.recycle();
    } finally {
      cache.clear();
    }

    // 2) RecyclerView 고속 서재 + 썸네일 그리드 점프 기본 OFF / ON 동작 검증
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("DELETE FROM books");
      File zip1 = createRealImageZip(host.getCacheDir(), "p3-grid-1.zip", 6);
      File zip2 = createRealImageZip(host.getCacheDir(), "p3-grid-2.zip", 6);
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,rating,pages) VALUES"
              + "(1,1,?,'가작 1권','가작','series:a',5,6),"
              + "(2,1,?,'나작 1권','나작','series:b',4,6)",
          Uri.fromFile(zip1).toString(),
          Uri.fromFile(zip2).toString());
      host.books = lib.books();
      host.groups = new LinkedHashMap<>();
      for (Library.Book b : host.books) {
        host.groups.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
      }
      host.entries = Collections.emptyMap();
      host.ensureEntries();

      // 기본 OFF: 기존 ListView(shelfList) 사용, shelfRecycler는 null
      host.renderLibrary();
      assertNotNull(host.shelfList);
      assertNull(host.shelfRecycler);

      // ON: RecyclerView 고속 서재 활성화 및 헤더 전체 스팬 검증
      host.prefs.edit().putBoolean(ShelfRecyclerController.PREF_RECYCLER_SHELF, true).apply();
      host.renderLibrary();
      assertNotNull(host.shelfRecycler);
      assertNull(host.shelfList);
      assertEquals(4, host.shelfRecycler.adapter.getItemCount()); // 2 headers + 2 books
      assertEquals(
          host.shelfRecycler.layoutManager.getSpanCount(),
          host.shelfRecycler.layoutManager.getSpanSizeLookup().getSpanSize(0));
      assertEquals(1, host.shelfRecycler.layoutManager.getSpanSizeLookup().getSpanSize(1));

      // RecyclerView 헤더는 '메인 서재 작품 수 표시(showShelfCount)' OFF일 때 개수를 숨기고, ON일 때만 표시해야 한다.
      androidx.recyclerview.widget.RecyclerView.ViewHolder hdrOff =
          host.shelfRecycler.adapter.onCreateViewHolder(host.shelfRecycler.recycler, 0);
      host.shelfRecycler.adapter.onBindViewHolder(hdrOff, 0);
      ViewGroup hdrLineOff = (ViewGroup) ((ViewGroup) hdrOff.itemView).getChildAt(1);
      assertEquals(View.GONE, hdrLineOff.getChildAt(2).getVisibility());

      host.prefs.edit().putBoolean("showShelfCount", true).apply();
      host.shelfRecycler.adapter.onBindViewHolder(hdrOff, 0);
      assertEquals(View.VISIBLE, hdrLineOff.getChildAt(2).getVisibility());
      host.prefs.edit().putBoolean("showShelfCount", false).apply();

      // 설정에 메인 서재 vs 보기·책장 메뉴 작품 수 스위치가 명확히 분리돼 있고 각각 독립 동작한다.
      host.settings();
      Switch mainCountSw = findSwitch(host.settingsOverlay, "메인 서재 작품 수 표시");
      Switch menuCountSw = findSwitch(host.settingsOverlay, "보기·책장 메뉴 작품 수 표시");
      assertNotNull(mainCountSw);
      assertNotNull(menuCountSw);
      assertFalse(mainCountSw.isChecked());
      assertTrue(menuCountSw.isChecked());
      host.closeSettings();

      // 좌상단 보기·책장 메뉴: showMenuCount ON일 때 개수 표시, OFF일 때 개수 숨김
      host.showLibraryMenu();
      AlertDialog menuOn = ShadowAlertDialog.getLatestAlertDialog();
      assertNotNull(menuOn);
      assertNotNull(findText(Shadows.shadowOf(menuOn).getView(), "2"));
      menuOn.dismiss();

      host.prefs.edit().putBoolean("showMenuCount", false).apply();
      host.showLibraryMenu();
      AlertDialog menuOff = ShadowAlertDialog.getLatestAlertDialog();
      assertNotNull(menuOff);
      assertNull(findText(Shadows.shadowOf(menuOff).getView(), "2"));
      menuOff.dismiss();
      host.prefs.edit().putBoolean("showMenuCount", true).apply();

      // 뷰어 썸네일 그리드 점프: 기본 OFF에서는 하단 바에 '목록' 없음, ON이면 표시·열기·점프 동작
      Reader r = new Reader(host, new Archive(host, Uri.fromFile(zip1).toString(), null), lib.get(1));
      host.reader = r;
      host.frame.removeAllViews();
      host.frame.addView(r, -1, -1);
      try {
        host.toggleReaderMenu();
        assertNull(findText(host.overlay, "목록"));
        host.toggleReaderMenu();

        host.prefs.edit().putBoolean(ReaderThumbGrid.PREF_READER_THUMB_GRID, true).apply();
        host.toggleReaderMenu();
        TextView listBtn = findText(host.overlay, "목록");
        assertNotNull(listBtn);
        listBtn.performClick();
        assertNotNull(host.thumbGrid);
        host.onBackPressed();
        assertNull(host.thumbGrid);
      } finally {
        r.close();
        host.reader = null;
      }
    }
  }
}
