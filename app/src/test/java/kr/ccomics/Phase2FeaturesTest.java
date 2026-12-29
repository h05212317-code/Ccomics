package kr.ccomics;

import static org.junit.Assert.*;

import android.app.AlertDialog;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.*;
import android.net.Uri;
import android.view.*;
import android.widget.FrameLayout;
import android.widget.Switch;
import android.widget.TextView;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import okhttp3.mockwebserver.*;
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
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class Phase2FeaturesTest {
  @After
  public void resetTestHooks() {
    DownloadService.testConnectedOverride = null;
    DownloadService.testWifiOverride = null;
    DownloadService.activeReaderOuterUrl = "";
    RemoteBooks.testAllowNonZipForTest = false;
    Context ctx = RuntimeEnvironment.getApplication();
    DownloadService.cancelActive(ctx);
    RemoteBooks.clear(ctx);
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

  private static void collectTexts(View v, List<String> out) {
    if (v instanceof TextView) {
      CharSequence t = ((TextView) v).getText();
      if (t != null && t.length() > 0) out.add(t.toString());
    }
    if (v instanceof ViewGroup) {
      ViewGroup vg = (ViewGroup) v;
      for (int i = 0; i < vg.getChildCount(); i++) collectTexts(vg.getChildAt(i), out);
    }
  }

  private static File createDummyZip(File dir, String name, int pages) throws IOException {
    File f = new File(dir, name);
    try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(f))) {
      for (int i = 0; i < pages; i++) {
        out.putNextEntry(new ZipEntry(String.format(Locale.US, "%03d.png", i + 1)));
        out.write(0);
        out.closeEntry();
      }
    }
    return f;
  }

  @Test
  public void allPhase2FeatureTogglesDefaultToOffAndRevealSubOptionsWhenEnabled() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("INSERT INTO books(id,title,grp,pages) VALUES(1,'테스트 1권','series:t',20)");

      // 1) 서재 설정: 모든 신규 기능 기본 OFF 검증
      host.settings();
      String[] libSwitches = {
        "안 읽음 필터 표시",
        "보관함 용량 상한 자동 정리",
        "읽는 중 다음 권 자동 미리받기",
        "Wi-Fi 전용 모드",
        "네트워크 끊김 자동 재개"
      };
      for (String label : libSwitches) {
        Switch sw = findSwitch(host.settingsOverlay, label);
        assertNotNull("Library switch missing: " + label, sw);
        assertFalse("Switch must default OFF: " + label, sw.isChecked());
      }
      assertNull("Storage limit size selector should be hidden while OFF", findText(host.settingsOverlay, "보관함 용량 상한"));
      findSwitch(host.settingsOverlay, "보관함 용량 상한 자동 정리").performClick();
      assertTrue(RemoteBooks.isStorageLimitEnabled(host));
      assertNotNull("Storage limit size selector should appear when ON", findText(host.settingsOverlay, "보관함 용량 상한"));
      host.closeSettings();

      // 2) 읽기 설정: 모든 신규 뷰어 기능 기본 OFF 검증
      File zip = createDummyZip(host.getCacheDir(), "p2-settings.zip", 10);
      Reader r = new Reader(host, new Archive(host, Uri.fromFile(zip).toString(), null), lib.get(1));
      host.reader = r;
      try {
        host.readerSettings();
        String[] readerSwitches = {
          "여백 자동 자르기",
          "양면 스캔 자동 반쪽 분할",
          "화질 · 야간 필터",
          "화면 방향 잠금",
          "읽기 중 화면 꺼짐 방지",
          "볼륨키 · 리모컨으로 넘기기"
        };
        for (String label : readerSwitches) {
          Switch sw = findSwitch(host.settingsOverlay, label);
          assertNotNull("Reader switch missing: " + label, sw);
          assertFalse("Reader switch must default OFF: " + label, sw.isChecked());
        }
        assertNull(findText(host.settingsOverlay, "필터 종류"));
        assertNull(findText(host.settingsOverlay, "고정 방향"));
        assertNull(findSwitch(host.settingsOverlay, "볼륨키 방향 반전"));

        findSwitch(host.settingsOverlay, "화질 · 야간 필터").performClick();
        assertNotNull(findText(host.settingsOverlay, "필터 종류"));
        findSwitch(host.settingsOverlay, "화면 방향 잠금").performClick();
        assertNotNull(findText(host.settingsOverlay, "고정 방향"));
        findSwitch(host.settingsOverlay, "볼륨키 · 리모컨으로 넘기기").performClick();
        Switch invSw = findSwitch(host.settingsOverlay, "볼륨키 방향 반전");
        assertNotNull(invSw);
        assertFalse(invSw.isChecked());
      } finally {
        host.closeSettings();
        r.close();
        host.reader = null;
      }
    }
  }

  @Test
  public void backupExportAndImportRestoresMetadataAcrossChangedPaths() throws Exception {
    Context ctx = RuntimeEnvironment.getApplication();
    android.content.SharedPreferences prefs = ctx.getSharedPreferences("backup-test-prefs", 0);
    prefs.edit().clear().apply();
    try (Library lib = new Library(ctx)) {
      lib.exec("DELETE FROM marks");
      lib.exec("DELETE FROM books");
      lib.exec("DELETE FROM shelves");
      lib.exec("DELETE FROM sources");
      lib.exec("INSERT INTO shelves VALUES('인생작')");
      lib.exec("INSERT INTO shelves VALUES('완결')");
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,shelf,size,changed,seen,pages,page,opened,done,fav,rating,rep,manualGroup,customOrder,fingerprint) VALUES"
              + "(1,1,'https://old.example/op1.zip','원피스 1권','원피스','series:op','인생작',100,1,1,200,85,12345,0,1,5,1,0,3,'fp-op-1'),"
              + "(2,1,'https://old.example/sd2.zip','슬램덩크 2권','슬램덩크','series:sd-custom','완결',100,1,1,180,179,23456,1,0,4,0,1,7,''),"
              + "(3,1,'content://same/exact.zip','베르세르크 1권','베르세르크','series:bs','인생작',100,1,1,150,40,34567,0,1,5,0,0,9,'')");
      lib.exec("INSERT INTO marks(book,page) VALUES(1,12),(1,77),(3,33)");
      String opB64 = android.util.Base64.encodeToString("series:op".getBytes("UTF-8"), 2);
      prefs.edit().putBoolean("rtl-" + opB64, false).putBoolean("solo-" + opB64, true).apply();

      ByteArrayOutputStream out = new ByteArrayOutputStream();
      LibraryBackup.ExportResult exp = LibraryBackup.exportToStream(ctx, lib, prefs, out);
      assertEquals(3, exp.books);
      assertEquals(2, exp.shelves);
      assertEquals(3, exp.marks);

      // 기기 변경 시뮬레이션: DB 초기화 + 책 경로가 새 기기/새 서버로 변경됨
      lib.exec("DELETE FROM marks");
      lib.exec("DELETE FROM books");
      lib.exec("DELETE FROM shelves");
      prefs.edit().clear().apply();
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,pages,fingerprint) VALUES"
              + "(10,2,'https://new.pikpak/moved_op1.zip','원피스 1권','원피스','series:op',200,'fp-op-1'),"
              + "(20,2,'content://sd/slamdunk_v2.zip','슬램덩크 2권','슬램덩크','series:슬램덩크',180,''),"
              + "(30,2,'content://same/exact.zip','베르세르크 1권','베르세르크','series:bs',150,'')");

      LibraryBackup.ImportResult imp =
          LibraryBackup.importFromStream(
              ctx, lib, prefs, new ByteArrayInputStream(out.toByteArray()));
      assertEquals(3, imp.restoredBooks);
      assertEquals(0, imp.unmatchedBooks);
      assertEquals(3, imp.restoredMarks);
      assertEquals(2, imp.restoredShelves);
      assertEquals(1, imp.restoredSeriesOptions);

      Library.Book b1 = lib.get(10);
      assertEquals(85, b1.page);
      assertEquals(12345L, b1.opened);
      assertTrue(b1.fav);
      assertEquals(5, b1.rating);
      assertEquals("인생작", b1.shelf);
      assertEquals(3, b1.customOrder);
      assertEquals(Arrays.asList("12", "77"), lib.strings("SELECT page FROM marks WHERE book=10 ORDER BY page"));

      // 수동 합치기(manualGroup=1) 그룹명과 완독·별점이 seriesKey+권수 매칭으로 복원된다.
      Library.Book b2 = lib.get(20);
      assertEquals("series:sd-custom", b2.grp);
      assertTrue(b2.manualGroup);
      assertTrue(b2.done);
      assertEquals(4, b2.rating);
      assertEquals("완결", b2.shelf);

      Library.Book b3 = lib.get(30);
      assertEquals(40, b3.page);
      assertEquals(Collections.singletonList("33"), lib.strings("SELECT page FROM marks WHERE book=30"));

      assertFalse(prefs.getBoolean("rtl-" + opB64, true));
      assertTrue(prefs.getBoolean("solo-" + opB64, false));
    }
  }

  @Test
  public void connectedFoldersShelfDeleteUnreadFilterAndBatchDoneWorkTogether() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("p2-lib-mgmt-test", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("DELETE FROM books");
      lib.exec("DELETE FROM sources");
      lib.exec("DELETE FROM shelves");
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(1,'content://com.android.externalstorage.documents/tree/primary%3AComics','','')");
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(2,'smb://192.168.0.5/Comics/','nasuser','')");
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(3,'https://pc.example/ccomics/','u','')");
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(4,'https://dav.pikpak.ai/Manga/','u','')");

      // 1) 연결된 폴더 관리 화면에 4종류 소스가 모두 표시된다.
      host.openRemoteSourcesSettings();
      List<String> texts = new ArrayList<>();
      collectTexts(host.settingsOverlay, texts);
      assertTrue(texts.contains("기기 폴더"));
      assertTrue(texts.contains("Windows 공유"));
      assertTrue(texts.contains("PC 원격"));
      assertTrue(texts.contains("PikPak"));
      assertTrue(texts.contains("권한 재승인"));
      host.closeSettings();

      // 2) 책장 삭제: 책장 삭제 시 작품은 유지되고 기본 책장("")으로 이동한다.
      lib.exec("INSERT INTO shelves VALUES('임시책장')");
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,shelf,pages,page,opened,done) VALUES"
              + "(1,1,'c://a1','가나다 1권','가나다','series:a','임시책장',100,0,0,0),"
              + "(2,1,'c://a2','가나다 2권','가나다','series:a','임시책장',100,0,0,0),"
              + "(3,1,'c://a3','가나다 3권','가나다','series:a','임시책장',100,0,0,0),"
              + "(4,1,'c://b1','읽는작 1권','읽는작','series:b','',100,20,1000,0),"
              + "(5,1,'c://c1','완독작 1권','완독작','series:c','',100,99,2000,1)");
      lib.deleteShelf("임시책장");
      assertTrue(lib.strings("SELECT name FROM shelves WHERE name='임시책장'").isEmpty());
      assertEquals("", lib.get(1).shelf);

      // 3) '안 읽음' 필터 매칭 검증
      host.books = lib.books();
      host.groups = new LinkedHashMap<>();
      for (Library.Book b : host.books) {
        host.groups.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
      }
      host.entries = Collections.emptyMap();
      host.ensureEntries();
      assertTrue(host.entries.get("series:a").matches("", 4, ""));
      assertFalse(host.entries.get("series:b").matches("", 4, ""));
      assertFalse(host.entries.get("series:c").matches("", 4, ""));

      // 4) 이 권까지 일괄 완독(2권까지) → 1·2권 완독, 3권 미독 유지 → 전체 미독 초기화
      host.markReadUpTo(host.groups.get("series:a").get(1));
      assertTrue(lib.get(1).done);
      assertTrue(lib.get(2).done);
      assertFalse(lib.get(3).done);

      lib.resetSeriesReadState("series:a");
      assertFalse(lib.get(1).done);
      assertFalse(lib.get(2).done);
      assertEquals(0, lib.get(1).page);
    }
  }

  @Test
  public void viewerVolumeKeysAutoCropSplitWideAndFilterRespectDefaultOff() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("p2-viewer-test", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("DELETE FROM books");
      lib.exec("INSERT INTO books(id,title,grp,pages) VALUES(1,'뷰어테스트 1권','series:vt',5)");
      File zip = createDummyZip(host.getCacheDir(), "p2-viewer.zip", 5);
      host.prefs.edit().putInt("mode", 1).putBoolean("rtl", true).putInt("tapEffect", 2).apply();
      Reader r = new Reader(host, new Archive(host, Uri.fromFile(zip).toString(), null), lib.get(1));
      r.checked = r.count();
      r.layout(0, 0, 1000, 1600);
      host.reader = r;
      try {
        Bitmap normal = Bitmap.createBitmap(600, 900, Bitmap.Config.ARGB_8888);
        Bitmap wide = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888);
        r.preparePages();
        r.pageDecoded(0, wide);
        r.pageDecoded(1, normal);
        r.pageDecoded(2, normal);

        // 1) 볼륨키 넘김: 기본 OFF에서는 소비하지 않고 페이지 그대로, ON 시 정상 넘김 + 반전 동작
        KeyEvent volDown = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN);
        KeyEvent volUp = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP);
        assertFalse(host.prefs.getBoolean("volumeKeyTurn", false));
        assertFalse(host.dispatchKeyEvent(volDown));
        assertEquals(0, r.page);

        host.prefs.edit().putBoolean("volumeKeyTurn", true).apply();
        assertTrue(host.dispatchKeyEvent(volDown));
        assertEquals(1, r.page);
        assertTrue(host.dispatchKeyEvent(volUp));
        assertEquals(0, r.page);

        host.prefs.edit().putBoolean("volumeKeyInvert", true).apply();
        assertTrue(host.dispatchKeyEvent(volUp));
        assertEquals(1, r.page);
        assertTrue(host.dispatchKeyEvent(volDown));
        assertEquals(0, r.page);

        // 2) 양면 스캔 자동 반쪽 분할: 기본 OFF → 바로 다음 페이지, ON → RTL 오른쪽 반(600..1200) → 왼쪽 반(0..600) → 다음 페이지
        assertFalse(r.isSplitPage(0));
        host.prefs.edit().putBoolean("splitWidePages", true).apply();
        r.optionsChanged();
        assertTrue(r.isSplitPage(0));
        assertEquals(0, r.splitStep);

        Rect out = new Rect();
        Rect firstHalf = r.computeDrawSrcRect(0, wide, 0, out);
        assertNotNull(firstHalf);
        assertEquals(600, firstHalf.left);
        assertEquals(1200, firstHalf.right);

        r.animateTurn(1);
        assertEquals(0, r.page);
        assertEquals(1, r.splitStep);
        Rect secondHalf = r.computeDrawSrcRect(0, wide, 1, out);
        assertNotNull(secondHalf);
        assertEquals(0, secondHalf.left);
        assertEquals(600, secondHalf.right);

        r.animateTurn(1);
        assertEquals(1, r.page);
        assertEquals(0, r.splitStep);

        // 뒤로 넘기면 양면 페이지의 두 번째 반쪽(splitStep=1)으로 진입한다.
        r.animateTurn(-1);
        assertEquals(0, r.page);
        assertEquals(1, r.splitStep);

        // LTR 방향에서는 첫 번째 반쪽이 왼쪽(0..600), 두 번째 반쪽이 오른쪽(600..1200)이다.
        r.rtl = false;
        Rect ltrFirst = r.computeDrawSrcRect(0, wide, 0, out);
        assertNotNull(ltrFirst);
        assertEquals(0, ltrFirst.left);
        assertEquals(600, ltrFirst.right);
        r.rtl = true;

        // 양면 보기(mode=2)에서는 반쪽 분할이 자동으로 비활성화된다.
        host.prefs.edit().putInt("mode", 2).apply();
        r.optionsChanged();
        assertFalse(r.isSplitPage(0));
        host.prefs.edit().putInt("mode", 1).apply();
        r.optionsChanged();

        // 3) 여백 자동 자르기 탐지 검증 (흰 여백이 있는 흑백 만화 페이지 vs 컬러 전면 표지)
        Bitmap margined = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888);
        margined.eraseColor(Color.WHITE);
        Canvas mc = new Canvas(margined);
        Paint mp = new Paint();
        mp.setColor(Color.BLACK);
        mc.drawRect(60, 90, 340, 510, mp);
        Rect detected = Reader.detectContentBounds(margined);
        assertNotNull(detected);
        assertTrue("left trimmed: " + detected.left, detected.left >= 40 && detected.left <= 65);
        assertTrue("top trimmed: " + detected.top, detected.top >= 70 && detected.top <= 95);
        assertTrue("right trimmed: " + detected.right, detected.right >= 335 && detected.right <= 360);
        assertTrue("bottom trimmed: " + detected.bottom, detected.bottom >= 505 && detected.bottom <= 530);

        Bitmap colorfulCover = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888);
        colorfulCover.eraseColor(Color.rgb(220, 60, 40));
        assertNull("Colorful full-bleed cover must not be cropped", Reader.detectContentBounds(colorfulCover));

        // 4) 화질 · 야간 필터 + 화면 방향 잠금 + 꺼짐 방지
        assertNull(Reader.buildPageFilter(false, 0, 1));
        assertNotNull(Reader.buildPageFilter(true, 0, 1));
        assertNotNull(Reader.buildPageFilter(true, 1, 1));
        assertNotNull(Reader.buildPageFilter(true, 2, 1));

        host.prefs.edit().putBoolean("imageFilterEnabled", true).putInt("imageFilterMode", 2).apply();
        r.readSettings();
        assertEquals(0xff121212, r.effectivePaperColor());

        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.getRequestedOrientation());
        assertEquals(0, host.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        host.prefs
            .edit()
            .putBoolean("readerOrientationLock", true)
            .putInt("readerOrientationMode", 1)
            .putBoolean("readerKeepScreenOn", true)
            .apply();
        host.applyReaderWindowOptions();
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, host.getRequestedOrientation());
        assertNotEquals(0, host.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
      } finally {
        r.close();
        host.reader = null;
        host.applyReaderWindowOptions();
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.getRequestedOrientation());
      }
    }
  }

  @Test
  public void wifiOnlyGuardNetworkAutoResumeAndStorageLimitLruWorkCorrectly() throws Exception {
    Context ctx = RuntimeEnvironment.getApplication();
    ctx.getSharedPreferences("options", 0).edit().clear().apply();

    // 1) Wi-Fi 전용 모드 가드: 모바일 데이터에서 원격 책 열기 시 확인 다이얼로그 표시
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("DELETE FROM books");
      lib.exec("DELETE FROM sources");
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(1,'https://dav.pikpak.ai/Comics/','u','')");
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,pages) VALUES"
              + "(1,1,'https://dav.pikpak.ai/Comics/v1.zip','테스트 1권','테스트','series:wifi',100)");
      host.prefs.edit().putBoolean(DownloadService.PREF_WIFI_ONLY, true).apply();
      DownloadService.testConnectedOverride = true;
      DownloadService.testWifiOverride = false;

      host.open(lib.get(1));
      AlertDialog dlg = ShadowAlertDialog.getLatestAlertDialog();
      assertNotNull("Wi-Fi guard dialog should show on mobile data", dlg);
      assertTrue(dlg.isShowing());
      assertEquals("1회 허용", dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE).getText());
      dlg.dismiss();
      assertFalse(DownloadService.isRunning());
    }

    // 2) 네트워크 끊김 자동 재개: 오프라인 상태에서 시작 → 대기 진입 → 연결 복구 시 자동 다운로드 완료
    byte[] payload = new byte[512 * 1024];
    new Random(99).nextBytes(payload);
    MockWebServer server = new MockWebServer();
    server.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            return RemoteBooksTest.range(payload, r, 256 * 1024);
          }
        });
    server.start();
    try {
      ctx.getSharedPreferences("options", 0)
          .edit()
          .putBoolean(DownloadService.PREF_WIFI_ONLY, false)
          .putBoolean(DownloadService.PREF_AUTO_RESUME_NETWORK, true)
          .apply();
      RemoteBooks.testAllowNonZipForTest = true;
      DownloadService.setListener(null);
      DownloadService.testConnectedOverride = false;
      String url = server.url("/pikpak/auto-resume.zip").toString();

      DownloadService.startSingle(ctx, new DownloadService.Target(77L, url, "재개 1권", ""));
      assertTrue("Should stay alive waiting for network", DownloadService.isRunning());
      assertTrue(DownloadService.isWaitingForNetwork());
      assertFalse(RemoteBooks.has(ctx, url));

      // 네트워크 복구 신호 → 자동 재개 후 완료
      DownloadService.testConnectedOverride = true;
      DownloadService.onNetworkStateChanged(ctx);
      long deadline = System.currentTimeMillis() + 10_000;
      while (DownloadService.isRunning() && System.currentTimeMillis() < deadline) {
        Thread.sleep(30);
      }
      assertFalse(DownloadService.isWaitingForNetwork());
      assertTrue("Auto-resumed download should complete", RemoteBooks.has(ctx, url));
    } finally {
      DownloadService.cancelActive(ctx);
      server.shutdown();
    }

    // 3) 보관함 용량 상한 자동 정리: 고아 → 완독 오래된 순 정리, 읽는 중·즐겨찾기·열린 책 보호
    RemoteBooks.clear(ctx);
    try (Library lib = new Library(ctx)) {
      lib.exec("DELETE FROM books");
      String uOrphan = "https://dav.pikpak.ai/c/orphan.zip";
      String uDoneOld = "https://dav.pikpak.ai/c/done_old.zip";
      String uReading = "https://dav.pikpak.ai/c/reading.zip";
      String uFav = "https://dav.pikpak.ai/c/fav.zip";
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,opened,done,fav) VALUES"
              + "(1,1,?,'완독작 1권','완독작','series:d',1000,1,0),"
              + "(2,1,?,'읽는중 1권','읽는중','series:r',2000,0,0),"
              + "(3,1,?,'즐겨찾기 1권','즐겨찾기','series:f',500,1,1)",
          uDoneOld,
          uReading,
          uFav);
      for (String u : new String[] {uOrphan, uDoneOld, uReading, uFav}) {
        try (RandomAccessFile raf = new RandomAccessFile(RemoteBooks.file(ctx, u), "rw")) {
          raf.setLength(1L << 20); // 각 1MB, 총 4MB
        }
      }
      // 상한을 2.5MB로 설정하면 고아(1MB)와 완독 오래된 책(1MB)만 삭제되고, 읽는 중·즐겨찾기(2MB)는 보호된다.
      RemoteBooks.EvictResult res =
          RemoteBooks.enforceStorageLimit(ctx, lib, (2560L << 10), Collections.emptySet());
      assertEquals(2, res.deletedCount);
      assertFalse("Orphan should be evicted first", RemoteBooks.has(ctx, uOrphan));
      assertFalse("Old finished book should be evicted", RemoteBooks.has(ctx, uDoneOld));
      assertTrue("Currently reading book must be protected", RemoteBooks.has(ctx, uReading));
      assertTrue("Favorited book must be protected", RemoteBooks.has(ctx, uFav));
    }
  }

  @Test
  public void autoPrefetchNextVolumeTriggersOnlyWhenEnabledAndAt70Percent() throws Exception {
    byte[] payload = new byte[256 * 1024];
    new Random(123).nextBytes(payload);
    MockWebServer server = new MockWebServer();
    server.setDispatcher(
        new Dispatcher() {
          public MockResponse dispatch(RecordedRequest r) {
            return RemoteBooksTest.range(payload, r, 128 * 1024);
          }
        });
    server.start();
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    RemoteBooks.testAllowNonZipForTest = true;
    DownloadService.testConnectedOverride = true;
    DownloadService.testWifiOverride = true;
    String nextUrl = server.url("/pikpak/vol2.zip").toString();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("DELETE FROM books");
      lib.exec("DELETE FROM sources");
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(1,'https://dav.pikpak.ai/Comics/','u','')");
      lib.httpAuths.put(1L, "");
      File zip1 = createDummyZip(host.getCacheDir(), "p2-vol1.zip", 10);
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,pages) VALUES"
              + "(1,1,?,'연속 1권','연속','series:cont',10),"
              + "(2,1,?,'연속 2권','연속','series:cont',10)",
          Uri.fromFile(zip1).toString(),
          nextUrl);
      host.books = lib.books();
      host.groups = new LinkedHashMap<>();
      host.groups.put("series:cont", new ArrayList<>(host.books));

      Reader r = new Reader(host, new Archive(host, Uri.fromFile(zip1).toString(), null), host.books.get(0));
      r.mode = 1;
      r.checked = 10;
      host.reader = r;
      try {
        // 기본 OFF: 8페이지(80%)에 도달해도 자동 미리받기 안 함
        r.page = 7;
        host.maybeAutoPrefetchNextVolume();
        assertFalse(DownloadService.isRunning());
        assertFalse(RemoteBooks.has(host, nextUrl));

        // ON으로 변경: 5페이지(50%)는 아직 안 받음
        host.prefs.edit().putBoolean(DownloadService.PREF_AUTO_PREFETCH_NEXT, true).apply();
        r.page = 4;
        host.maybeAutoPrefetchNextVolume();
        assertFalse(DownloadService.isRunning());

        // 7페이지(70%) 도달 시 다음 원격 권(2권) 자동 미리받기 시작 및 완료
        r.page = 6;
        host.maybeAutoPrefetchNextVolume();
        long deadline = System.currentTimeMillis() + 10_000;
        while (!RemoteBooks.has(host, nextUrl) && System.currentTimeMillis() < deadline) {
          ShadowLooper.idleMainLooper();
          Thread.sleep(30);
        }
        assertTrue("Next volume should be auto-prefetched at 70%", RemoteBooks.has(host, nextUrl));
      } finally {
        r.close();
        host.reader = null;
      }
    } finally {
      DownloadService.cancelActive(host);
      server.shutdown();
    }
  }
}
