package kr.ccomics;

import static org.junit.Assert.*;

import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Switch;
import android.widget.TextView;
import java.util.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SettingsUiTest {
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

  @Test
  public void librarySettingsGroupsControlsAndKeepsOverlayOpenOnToggle() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("settings-ui-test", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(1,'https://pc.example/ccomics/','u1','')");
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(2,'https://dav.pikpak.ai/%EB%A7%8C%ED%99%94/','u2','')");

      host.settings();
      assertEquals(Main.SETTINGS_LIBRARY, host.settingsPage);
      assertNotNull(host.settingsOverlay);

      List<String> texts = new ArrayList<>();
      collectTexts(host.settingsOverlay, texts);
      assertTrue(texts.contains("설정"));
      int idxDisplay = texts.indexOf("화면 표시");
      int idxStorage = texts.indexOf("저장공간");
      int idxFolder = texts.indexOf("폴더 및 서재");
      int idxApp = texts.indexOf("앱 정보");
      assertTrue(idxDisplay >= 0);
      assertTrue(idxStorage > idxDisplay);
      assertTrue(idxFolder > idxStorage);
      assertTrue(idxApp > idxFolder);
      assertTrue(texts.contains("2/2 켜짐"));
      assertTrue(texts.contains("작품 합치기"));
      assertTrue(texts.contains("등록 시 표지"));
      assertTrue(texts.contains("전체 표지 바꾸기"));

      // 스위치 조작 시 설정 화면이 닫히지 않고 즉시 설정이 반영된다.
      Switch ratingSw = findSwitch(host.settingsOverlay, "별점별 묶기");
      assertNotNull(ratingSw);
      boolean before = host.groupByRating();
      ratingSw.performClick();
      assertEquals(!before, host.groupByRating());
      assertEquals(Main.SETTINGS_LIBRARY, host.settingsPage);
      assertTrue(host.settingsDirty);

      Switch cloudSw = findSwitch(host.settingsOverlay, "1권만 받아도 구름 채움");
      assertNotNull(cloudSw);
      assertTrue(host.cloudFillOnAny());
      cloudSw.performClick();
      assertFalse(host.cloudFillOnAny());
      cloudSw.performClick();
      assertTrue(host.cloudFillOnAny());

      // 테마 세그먼트 클릭 시 어둡게로 전환되면서 설정 화면이 유지된다.
      TextView darkBtn = findText(host.settingsOverlay, "어둡게");
      assertNotNull(darkBtn);
      darkBtn.performClick();
      assertEquals(2, host.prefs.getInt("theme", 0));
      assertTrue(host.dark);
      assertEquals(Main.SETTINGS_LIBRARY, host.settingsPage);
      assertNotNull(host.settingsOverlay);

      // 원격 폴더 관리 진입 → 1탭으로 보관본만 전환 → 뒤로가기 시 서재 설정 복귀 → 다시 뒤로가기 시 닫힘
      host.openRemoteSourcesSettings();
      assertEquals(Main.SETTINGS_REMOTE, host.settingsPage);
      List<String> remoteTexts = new ArrayList<>();
      collectTexts(host.settingsOverlay, remoteTexts);
      assertTrue(remoteTexts.contains("PikPak"));
      assertTrue(remoteTexts.contains("PC 원격"));

      TextView cachedBtn = findText(host.settingsOverlay, "보관본만");
      assertNotNull(cachedBtn);
      cachedBtn.performClick();
      assertEquals(Main.SOURCE_CACHED_ONLY, host.sourceMode(1, "https://pc.example/ccomics/"));

      host.onBackPressed();
      assertEquals(Main.SETTINGS_LIBRARY, host.settingsPage);
      host.onBackPressed();
      assertEquals(Main.SETTINGS_NONE, host.settingsPage);
      assertNull(host.settingsOverlay);
    }
  }

  @Test
  public void settingsOverlayAppliesSystemBarInsetsWhenAttached() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("settings-insets-test", 0);
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      host.settings();
      assertNotNull(host.settingsOverlay);
      androidx.core.view.WindowInsetsCompat insets =
          new androidx.core.view.WindowInsetsCompat.Builder()
              .setInsets(
                  androidx.core.view.WindowInsetsCompat.Type.systemBars(),
                  androidx.core.graphics.Insets.of(0, 72, 0, 96))
              .build();
      androidx.core.view.ViewCompat.dispatchApplyWindowInsets(host.settingsOverlay, insets);
      assertEquals(72, host.settingsOverlay.getPaddingTop());
      assertEquals(96, host.settingsOverlay.getPaddingBottom());

      // 일반모드(폭 < 680dp)에서는 전체 폭, 와이드모드(폭 >= 680dp)에서는 중앙 정렬 최대 폭으로 배치된다.
      host.getResources().getConfiguration().screenWidthDp = 390;
      host.refreshSettingsView();
      View narrowContent = host.settingsOverlay.findViewWithTag("settings_content");
      assertNotNull(narrowContent);
      assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, narrowContent.getLayoutParams().width);

      host.getResources().getConfiguration().screenWidthDp = 960;
      host.refreshSettingsView();
      View wideContent = host.settingsOverlay.findViewWithTag("settings_content");
      assertNotNull(wideContent);
      assertEquals(host.dp(640), wideContent.getLayoutParams().width);
    }
  }

  @Test
  public void bookManageAndVolumePickerDistinguishPartialCacheAndSelectAll() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("book-manage-ui-test", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    RemoteBooks.clear(host);
    try (Library lib = new Library(host)) {
      host.db = lib;
      String u1 = "https://dav.pikpak.ai/conan/1.zip";
      String u2 = "https://dav.pikpak.ai/conan/2.zip";
      String u3 = "https://dav.pikpak.ai/conan/3.zip";
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(1,'https://dav.pikpak.ai/conan/','u','')");
      lib.exec(
          "INSERT INTO books(source,url,title,series,grp,size,changed,seen,pages) VALUES"
              + "(1,?,'명탐정 코난 1권','명탐정 코난','series:conan',100000000,1,1,180),"
              + "(1,?,'명탐정 코난 2권','명탐정 코난','series:conan',100000000,1,1,180),"
              + "(1,?,'명탐정 코난 3권','명탐정 코난','series:conan',100000000,1,1,180)",
          u1,
          u2,
          u3);
      List<Library.Book> books = lib.books();
      host.books = books;
      host.groups.put("series:conan", books);

      // 1권은 완료 저장, 2권은 미완료(.part만 존재), 3권은 미보관
      assertTrue(RemoteBooks.file(host, u1).createNewFile());
      assertTrue(new java.io.File(RemoteBooks.file(host, u2).getPath() + ".part").createNewFile());
      assertEquals(100, RemoteBooks.partialPercent(host, u1));
      assertEquals(0, RemoteBooks.partialPercent(host, u2));
      assertEquals(-1, RemoteBooks.partialPercent(host, u3));

      // 2권 상세에서 꾹 누르기 -> '미완료 캐시 지우기'로 구분 표시되어야 함
      host.selected = "series:conan";
      host.manage(books.get(1));
      assertEquals(Main.SETTINGS_BOOK_MANAGE, host.settingsPage);
      List<String> texts = new ArrayList<>();
      collectTexts(host.settingsOverlay, texts);
      assertTrue(texts.contains("원격 보관함 · 미리 받기"));
      assertTrue(texts.contains("미완료 캐시 지우기"));
      assertTrue(texts.contains("여러 권 선택해서 받기"));
      assertTrue(texts.contains("이 시리즈 전체 미리 받기"));

      // 여러 권 선택 화면 진입 -> '미보관 전체' 누르면 2권·3권(2권) 선택됨
      host.openVolumeDownloadPicker(books.get(1), true);
      assertEquals(Main.SETTINGS_VOLUME_PICKER, host.settingsPage);
      TextView allChip = findText(host.settingsOverlay, "미보관 전체");
      assertNotNull(allChip);
      allChip.performClick();
      assertNotNull(findText(host.settingsOverlay, "2권 선택"));

      // 뒤로가기 2번: 권 선택 -> 권 관리 -> 닫힘
      host.onBackPressed();
      assertEquals(Main.SETTINGS_BOOK_MANAGE, host.settingsPage);
      host.onBackPressed();
      assertEquals(Main.SETTINGS_NONE, host.settingsPage);
    } finally {
      RemoteBooks.clear(host);
    }
  }

  private static void awaitWorkerAndUi(Main host) throws Exception {
    host.worker.submit(() -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS);
    org.robolectric.shadows.ShadowLooper.idleMainLooper();
  }

  @Test
  public void tempCacheRowShowsSizeAndConfirmsBeforeDeleting() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("temp-cache-ui-test", 0);
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    WebDav.Cache.clear(host);
    java.io.File dummy = new java.io.File(WebDav.Cache.dir(host), "sample.part");
    try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(dummy, "rw")) {
      raf.setLength(2L << 20); // 2.0MB
    }
    try (Library lib = new Library(host)) {
      host.db = lib;
      host.settings();
      awaitWorkerAndUi(host);
      assertEquals(2L << 20, SettingsUi.tempCacheBytes(host));
      assertNotNull(findText(host.settingsOverlay, "2.0MB"));

      TextView tempRowTitle = findText(host.settingsOverlay, "임시 파일 정리");
      assertNotNull(tempRowTitle);
      ((View) tempRowTitle.getParent().getParent()).performClick();

      android.app.AlertDialog dlg = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
      assertNotNull(dlg);
      assertTrue(dlg.isShowing());
      String msg = org.robolectric.Shadows.shadowOf(dlg).getMessage().toString();
      assertTrue(msg.contains("2.0MB"));
      assertTrue(msg.contains("삭제하시겠습니까"));
      assertEquals("확인", dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE).getText());
      assertEquals("취소", dlg.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).getText());
      dlg.dismiss();

      // 표지 캐시 삭제도 용량 배지 및 확인/취소 다이얼로그를 표시한다.
      java.io.File coverDummy = new java.io.File(lib.covers, "999.jpg");
      try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(coverDummy, "rw")) {
        raf.setLength(1536L << 10); // 1.5MB
      }
      host.refreshSettingsView();
      awaitWorkerAndUi(host);
      assertEquals(1536L << 10, SettingsUi.coverCacheBytes(host));
      assertNotNull(findText(host.settingsOverlay, "1.5MB"));

      TextView coverRowTitle = findText(host.settingsOverlay, "표지 캐시 삭제");
      assertNotNull(coverRowTitle);
      ((View) coverRowTitle.getParent().getParent()).performClick();

      android.app.AlertDialog coverDlg =
          org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
      assertNotNull(coverDlg);
      assertTrue(coverDlg.isShowing());
      String coverMsg = org.robolectric.Shadows.shadowOf(coverDlg).getMessage().toString();
      assertTrue(coverMsg.contains("1.5MB"));
      assertTrue(coverMsg.contains("삭제하시겠습니까"));
      assertEquals(
          "확인", coverDlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE).getText());
      assertEquals(
          "취소", coverDlg.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).getText());
      coverDlg.dismiss();
      coverDummy.delete();
    } finally {
      WebDav.Cache.clear(host);
    }
  }

  private static View findContentDesc(View v, String desc) {
    if (desc.equals(String.valueOf(v.getContentDescription()))) return v;
    if (v instanceof ViewGroup) {
      ViewGroup vg = (ViewGroup) v;
      for (int i = 0; i < vg.getChildCount(); i++) {
        View found = findContentDesc(vg.getChildAt(i), desc);
        if (found != null) return found;
      }
    }
    return null;
  }

  @Test
  public void topBarSettingsIconOpensSettingsDirectlyAndCoverRulesWork() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(1,'content://local/comics','','')");
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,size,changed,seen,pages) VALUES"
              + "(1,1,'c://op1','원피스 1권','원피스','series:op',100,1,1,10),"
              + "(2,1,'c://op2','원피스 2권','원피스','series:op',100,1,1,10),"
              + "(3,1,'c://op3','원피스 3권','원피스','series:op',100,1,1,10),"
              + "(4,1,'c://sd1','슬램덩크 1권','슬램덩크','series:sd',100,1,1,10),"
              + "(5,1,'c://sd2','슬램덩크 2권','슬램덩크','series:sd',100,1,1,10),"
              + "(6,1,'c://sd3','슬램덩크 3권','슬램덩크','series:sd',100,1,1,10)");
      host.books = lib.books();
      host.groups = new LinkedHashMap<>();
      for (Library.Book b : host.books) {
        host.groups.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
      }
      host.ensureEntries();
      host.renderLibrary();

      // 우측 상단에 점 세 개(더보기)가 아니라 설정 아이콘이 있고, 누르면 바로 설정 화면으로 열린다.
      assertNull(findContentDesc(host.frame, "더보기"));
      View settingsBtn = findContentDesc(host.frame, "설정");
      assertNotNull(settingsBtn);
      assertTrue(settingsBtn instanceof ToolsIcon);
      assertEquals("settings", ((ToolsIcon) settingsBtn).symbol);

      settingsBtn.performClick();
      assertEquals(Main.SETTINGS_LIBRARY, host.settingsPage);
      assertNotNull(host.settingsOverlay);

      // 등록 시 표지 세그먼트(첫 권 / 최신 권 / 랜덤) 전환이 즉시 저장된다.
      assertEquals(Library.COVER_FIRST, host.defaultCoverMode());
      TextView latestSeg = findText(host.settingsOverlay, "최신 권");
      assertNotNull(latestSeg);
      latestSeg.performClick();
      assertEquals(Library.COVER_LATEST, host.defaultCoverMode());
      assertEquals(Library.COVER_LATEST, Library.defaultCoverMode(host));

      // 신규 시리즈 등록 시 '최신 권' 설정이 새 시리즈에만 적용되고 기존 시리즈는 유지된다.
      Set<String> existing = new HashSet<>(Arrays.asList("series:op", "series:sd"));
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,size,changed,seen,pages) VALUES"
              + "(7,1,'c://hh1','헌터 1권','헌터','series:hh',100,1,1,10),"
              + "(8,1,'c://hh2','헌터 2권','헌터','series:hh',100,1,1,10)");
      assertEquals(1, lib.applyDefaultCoversToNewGroups(existing, new Random(7)));
      assertTrue(lib.get(8).rep);
      assertFalse(lib.get(7).rep);
      assertFalse(lib.get(3).rep);

      // 전체 표지 바꾸기: 최신 권 -> 첫 권 -> 랜덤 순서로 일괄 변경 검증
      host.books = lib.books();
      host.groups.clear();
      for (Library.Book b : host.books) {
        host.groups.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
      }
      assertEquals(3, host.applyAllSeriesCovers(Library.COVER_LATEST));
      assertEquals(3L, host.entries.get("series:op").rep.id);
      assertEquals(6L, host.entries.get("series:sd").rep.id);
      assertEquals(8L, host.entries.get("series:hh").rep.id);

      assertEquals(3, host.applyAllSeriesCovers(Library.COVER_FIRST));
      assertEquals(1L, host.entries.get("series:op").rep.id);
      assertEquals(4L, host.entries.get("series:sd").rep.id);
      assertEquals(7L, host.entries.get("series:hh").rep.id);

      assertEquals(3, host.applyAllSeriesCovers(Library.COVER_RANDOM));
      // 2권 이상 시리즈는 랜덤 일괄 변경 시 직전 대표 권(1, 4, 7)과 다른 권으로 바뀐다.
      assertNotEquals(1L, host.entries.get("series:op").rep.id);
      assertNotEquals(4L, host.entries.get("series:sd").rep.id);
      assertNotEquals(7L, host.entries.get("series:hh").rep.id);
    }
  }

  @Test
  public void coverFillToggleAppliesToMainShelfAndDetailShelf() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("cover-fill-test", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(1,'content://local/comics','','')");
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,size,changed,seen,pages) VALUES"
              + "(1,1,'c://gt1','은혼 1권','은혼','series:gt',100,1,1,10),"
              + "(2,1,'c://gt2','은혼 2권','은혼','series:gt',100,1,1,10)");
      host.books = lib.books();
      host.groups = new LinkedHashMap<>();
      for (Library.Book b : host.books) {
        host.groups.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
      }
      host.ensureEntries();

      // 1) 메인 서재(별점 묶기 ListView): 기본은 맞춤(FIT_CENTER)
      host.selected = "";
      host.renderLibrary();
      assertFalse(host.coverFill());
      assertNotNull(host.sectionAdapter);
      int tileRowPos = -1;
      for (int i = 0; i < host.sectionAdapter.getCount(); i++) {
        if (host.sectionAdapter.getItemViewType(i) == 1) {
          tileRowPos = i;
          break;
        }
      }
      assertTrue(tileRowPos >= 0);
      View mainRow = host.sectionAdapter.getView(tileRowPos, null, host.shelfList);
      Main.TileHolder mainHolder = ((Main.TileHolder[]) mainRow.getTag())[0];
      assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER, mainHolder.img.getScaleType());

      // 설정 화면 표지 영역에서 '맞춤' 클릭 -> '채우기'로 전환 및 메인 서재 즉시 반영
      host.settings();
      TextView fitBtn = findText(host.settingsOverlay, "맞춤");
      assertNotNull(fitBtn);
      fitBtn.performClick();
      assertTrue(host.coverFill());
      assertEquals("채우기", fitBtn.getText().toString());
      View mainRowFilled = host.sectionAdapter.getView(tileRowPos, mainRow, host.shelfList);
      assertEquals(
          android.widget.ImageView.ScaleType.CENTER_CROP,
          ((Main.TileHolder[]) mainRowFilled.getTag())[0].img.getScaleType());
      host.closeSettings();

      // 2) 만화 내부 서재(GridView): 채우기(CENTER_CROP) 적용 후 '맞춤' 복귀 검증
      host.selected = "series:gt";
      host.renderLibrary();
      assertNotNull(host.gridAdapter);
      View detailTile = host.gridAdapter.getView(0, null, host.grid);
      Main.TileHolder detailHolder = (Main.TileHolder) detailTile.getTag();
      assertEquals(
          android.widget.ImageView.ScaleType.CENTER_CROP, detailHolder.img.getScaleType());

      host.settings();
      TextView fillBtn = findText(host.settingsOverlay, "채우기");
      assertNotNull(fillBtn);
      fillBtn.performClick();
      assertFalse(host.coverFill());
      assertEquals("맞춤", fillBtn.getText().toString());
      View detailTileFit = host.gridAdapter.getView(0, detailTile, host.grid);
      assertEquals(
          android.widget.ImageView.ScaleType.FIT_CENTER,
          ((Main.TileHolder) detailTileFit.getTag()).img.getScaleType());
    }
  }

  @Test
  public void seriesManageFavAndDoneApplyToAllVolumesWhileDetailAppliesToSingleVolume()
      throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("series-manage-toggle-test", 0);
    host.prefs.edit().clear().apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.theme();
    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("INSERT INTO sources(id,url,user,secret) VALUES(1,'content://local/comics','','')");
      lib.exec(
          "INSERT INTO books(id,source,url,title,series,grp,size,changed,seen,pages,page,opened,done,fav) VALUES"
              + "(1,1,'c://op1','원피스 1권','원피스','series:op',100,1,1,100,10,50,0,0),"
              + "(2,1,'c://op2','원피스 2권','원피스','series:op',100,1,1,100,20,60,0,0),"
              + "(3,1,'c://op3','원피스 3권','원피스','series:op',100,1,1,100,30,70,0,0)");
      host.books = lib.books();
      host.groups = new LinkedHashMap<>();
      for (Library.Book b : host.books) {
        host.groups.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
      }
      host.ensureEntries();

      // 1) 메인 서재(작품 관리, selected="")에서 즐겨찾기/완독 ON -> 3권 전체에 적용
      host.selected = "";
      host.manage(host.books.get(0));
      Switch favSw = findSwitch(host.settingsOverlay, "즐겨찾기");
      Switch doneSw = findSwitch(host.settingsOverlay, "완독으로 표시");
      assertNotNull(favSw);
      assertNotNull(doneSw);
      assertFalse(favSw.isChecked());
      assertFalse(doneSw.isChecked());

      favSw.performClick();
      doneSw.performClick();
      for (Library.Book b : lib.books()) {
        assertTrue("all volumes should be favorited", b.fav);
        assertTrue("all volumes should be marked done", b.done);
      }

      // 메인 서재에서 완독 OFF -> 3권 전체 미독 + 읽던 위치 초기화
      doneSw.performClick();
      for (Library.Book b : lib.books()) {
        assertFalse("all volumes should be unmarked done", b.done);
        assertEquals(0, b.page);
        assertEquals(0L, b.opened);
      }
      host.closeSettings();

      // 2) 권 상세(selected="series:op")에서 2권만 완독 ON -> 2권만 완독, 1·3권은 유지
      host.selected = "series:op";
      host.manage(host.books.get(1));
      Switch detailDone = findSwitch(host.settingsOverlay, "완독으로 표시");
      assertNotNull(detailDone);
      assertFalse(detailDone.isChecked());
      detailDone.performClick();
      assertFalse(lib.get(1).done);
      assertTrue(lib.get(2).done);
      assertFalse(lib.get(3).done);
    }
  }
}
