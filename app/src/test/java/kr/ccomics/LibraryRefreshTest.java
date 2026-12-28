package kr.ccomics;

import static org.junit.Assert.*;

import android.view.*;
import android.widget.*;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class LibraryRefreshTest {
  @Test
  public void pullRequiresTopOfListAndSufficientTravel() {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("refresh", 0);
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);
    host.renderLibrary();
    ViewGroup body = (ViewGroup) host.root.getChildAt(host.root.getChildCount() - 1);
    SwipeRefreshLayout pull = (SwipeRefreshLayout) body.getChildAt(0);
    int width = host.dp(360), height = host.dp(600);
    pull.measure(
        View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
    pull.layout(0, 0, width, height);
    host.grid =
        new GridView(host) {
          public boolean canScrollVertically(int direction) {
            return direction < 0;
          }
        };
    pull.onInterceptTouchEvent(event(0, 5));
    assertFalse(pull.onInterceptTouchEvent(event(2, host.dp(150))));
    host.grid = null;
    pull.onInterceptTouchEvent(event(0, 5));
    assertFalse(pull.onInterceptTouchEvent(event(2, 6)));
    assertTrue(pull.onInterceptTouchEvent(event(2, host.dp(150))));
    pull.onTouchEvent(event(2, host.dp(220)));
    pull.onTouchEvent(event(1, host.dp(220)));
    assertTrue(pull.isRefreshing());
  }

  @Test
  public void failedListKeepsBooksAndSuccessfulEmptyListHidesThem() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    String url = "content://comics.test/document/1";
    final int[] state = {0};
    android.content.ContentProvider provider =
        new android.content.ContentProvider() {
          public boolean onCreate() {
            return true;
          }

          public android.database.Cursor query(
              android.net.Uri u, String[] fields, String s, String[] args, String order) {
            android.database.MatrixCursor result = new android.database.MatrixCursor(fields);
            if (state[0] == 0) {
              android.os.Bundle extras = new android.os.Bundle();
              extras.putString(android.provider.DocumentsContract.EXTRA_ERROR, "offline");
              result.setExtras(extras);
            } else if (state[0] == 2)
              result.addRow(new Object[] {"1", "하늘 01권.zip", "application/zip", 10, 20});
            return result;
          }

          public String getType(android.net.Uri u) {
            return "application/zip";
          }

          public android.net.Uri insert(android.net.Uri u, android.content.ContentValues values) {
            throw new UnsupportedOperationException();
          }

          public int delete(android.net.Uri u, String s, String[] args) {
            throw new UnsupportedOperationException();
          }

          public int update(
              android.net.Uri u, android.content.ContentValues values, String s, String[] args) {
            throw new UnsupportedOperationException();
          }
        };
    android.content.pm.ProviderInfo info = new android.content.pm.ProviderInfo();
    info.authority = "comics.test";
    provider.attachInfo(host, info);
    org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(
        info.authority, provider);
    try (Library lib = new Library(host)) {
      lib.exec("INSERT INTO sources(id,url) VALUES(1,?)", url);
      lib.record(1, url, "하늘 01권.zip", "single", 10, 20, 1, new java.util.ArrayList<>());
      long id = lib.books().get(0).id;
      lib.exec(
          "UPDATE books SET page=4,pages=8,fav=1,manualGroup=-1,grp=?,series=? WHERE id=?",
          "single\n하늘",
          "하늘",
          id);
      assertTrue(lib.coverFile(id).createNewFile());
      assertThrows(java.io.IOException.class, () -> lib.scan(1, () -> {}));
      assertEquals(1, lib.books().size());
      state[0] = 1;
      lib.scan(1, () -> {});
      assertTrue(lib.books().isEmpty());
      state[0] = 2;
      lib.scan(1, () -> {});
      Library.Book restored = lib.books().get(0);
      assertEquals(id, restored.id);
      assertEquals(4, restored.page);
      assertTrue(restored.fav);
      lib.record(1, url + "b", "하늘_2권_[원본].zip", "another", 10, 20, 5, new java.util.ArrayList<>());
      for (Library.Book b : lib.books()) assertEquals(restored.grp, b.grp);
      lib.exec("UPDATE books SET manualGroup=1,series='내 분류' WHERE id=?", id);
      lib.scan(1, () -> {});
      assertEquals("내 분류", lib.get(id).series);
    }
  }

  private static MotionEvent event(int action, float y) {
    return MotionEvent.obtain(0, 10, action, 20, y, 0);
  }

  @Test
  public void repeatedRefreshDoesNotQueueAnotherScan() {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.scanning.add(7L);
    assertFalse(host.refreshSources(true));
    host.scan(java.util.Arrays.asList(7L, 7L));
    assertEquals(1, host.scanning.size());
  }

  private static java.util.List<String> flatTitles(Main host) {
    host.books = host.db.books();
    host.groups.clear();
    for (Library.Book b : host.books) {
      host.groups.computeIfAbsent(b.grp, k -> new java.util.ArrayList<>()).add(b);
    }
    host.entries = java.util.Collections.emptyMap();
    host.selected = "";
    host.renderLibrary();
    java.util.List<String> out = new java.util.ArrayList<>();
    for (Main.StarSection sec : host.sectionAdapter.sections) {
      for (Main.CoverItem item : sec.items) out.add(item.title);
    }
    return out;
  }

  private static void registerTreeProvider(
      Main host, String authority, final java.util.List<String[]> files) {
    android.content.ContentProvider provider =
        new android.content.ContentProvider() {
          public boolean onCreate() {
            return true;
          }

          public android.database.Cursor query(
              android.net.Uri u, String[] fields, String s, String[] args, String order) {
            android.database.MatrixCursor result = new android.database.MatrixCursor(fields);
            for (String[] f : files) {
              result.addRow(new Object[] {f[0], f[1], "application/zip", 10L, 20L});
            }
            return result;
          }

          public String getType(android.net.Uri u) {
            return "application/zip";
          }

          public android.net.Uri insert(android.net.Uri u, android.content.ContentValues values) {
            throw new UnsupportedOperationException();
          }

          public int delete(android.net.Uri u, String s, String[] args) {
            throw new UnsupportedOperationException();
          }

          public int update(
              android.net.Uri u, android.content.ContentValues values, String s, String[] args) {
            throw new UnsupportedOperationException();
          }
        };
    android.content.pm.ProviderInfo info = new android.content.pm.ProviderInfo();
    info.authority = authority;
    provider.attachInfo(host, info);
    org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(
        info.authority, provider);
  }

  @Test
  public void customSortAppendsNewBooksToEndInOrderAcrossMultipleScans() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs
        .edit()
        .clear()
        .putInt("sortDefaultVersion", 2)
        .putBoolean("groupByRating", false)
        .putInt("sort", Main.SORT_CUSTOM)
        .putBoolean("sortDesc", false)
        .apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);

    String authority = "comics.custom.asc";
    String treeUrl =
        android.provider.DocumentsContract.buildTreeDocumentUri(authority, "root").toString();
    java.util.List<String[]> files = new java.util.ArrayList<>();
    files.add(new String[] {"1", "다람쥐 1권.cbz"});
    files.add(new String[] {"2", "바나나 1권.cbz"});
    registerTreeProvider(host, authority, files);

    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("INSERT INTO sources(id,url) VALUES(1,?)", treeUrl);
      // 초기 기존 책(아직 드래그 배치 전이라 customOrder=0 상태)
      lib.record(
          1,
          android.provider.DocumentsContract.buildDocumentUriUsingTree(
                  android.net.Uri.parse(treeUrl), "1")
              .toString(),
          "다람쥐 1권.cbz",
          "root",
          10,
          20,
          1,
          new java.util.ArrayList<>());
      lib.record(
          1,
          android.provider.DocumentsContract.buildDocumentUriUsingTree(
                  android.net.Uri.parse(treeUrl), "2")
              .toString(),
          "바나나 1권.cbz",
          "root",
          10,
          20,
          1,
          new java.util.ArrayList<>());
      assertEquals(java.util.Arrays.asList("다람쥐", "바나나"), flatTitles(host));

      // 1차 추가: '하늘' -> 기존 책 맨 뒤
      files.add(new String[] {"3", "하늘 1권.cbz"});
      lib.scan(1, () -> {});
      assertEquals(java.util.Arrays.asList("다람쥐", "바나나", "하늘"), flatTitles(host));

      // 2차 추가: 가나다순으로는 맨 앞인 '가을' -> 중간/맨 앞이 아니라 '하늘' 뒤(맨 뒤)에 추가
      files.add(new String[] {"4", "가을 1권.cbz"});
      lib.scan(1, () -> {});
      assertEquals(java.util.Arrays.asList("다람쥐", "바나나", "하늘", "가을"), flatTitles(host));

      // 3차 추가: '자두', '기린' 동시 추가 + 기존 작품 '다람쥐 2권' 추가 -> 기존 자리 유지, 새 작품 2개만 맨 뒤
      files.add(new String[] {"5", "자두 1권.cbz"});
      files.add(new String[] {"6", "기린 1권.cbz"});
      files.add(new String[] {"7", "다람쥐 2권.cbz"});
      lib.scan(1, () -> {});
      assertEquals(
          java.util.Arrays.asList("다람쥐", "바나나", "하늘", "가을", "기린", "자두"),
          flatTitles(host));
    }
  }

  @Test
  public void customSortDescendingAppendsNewBooksToVisualEnd() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs
        .edit()
        .clear()
        .putInt("sortDefaultVersion", 2)
        .putBoolean("groupByRating", false)
        .putInt("sort", Main.SORT_CUSTOM)
        .putBoolean("sortDesc", true)
        .apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);

    String authority = "comics.custom.desc";
    String treeUrl =
        android.provider.DocumentsContract.buildTreeDocumentUri(authority, "root").toString();
    java.util.List<String[]> files = new java.util.ArrayList<>();
    files.add(new String[] {"1", "가 1권.cbz"});
    files.add(new String[] {"2", "다 1권.cbz"});
    files.add(new String[] {"3", "마 1권.cbz"});
    registerTreeProvider(host, authority, files);

    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("INSERT INTO sources(id,url) VALUES(1,?)", treeUrl);
      lib.scan(1, () -> {});
      // 최초 스캔 직후 화면 순서 확인 (내림차순에서도 가나다순으로 초기 정렬 후, 이후 새 책이 맨 뒤에 붙어야 함)
      assertEquals(java.util.Arrays.asList("가", "다", "마"), flatTitles(host));

      // 1차 추가: '하늘' -> 내림차순이라도 맨 앞이 아니라 맨 뒤
      files.add(new String[] {"4", "하늘 1권.cbz"});
      lib.scan(1, () -> {});
      assertEquals(java.util.Arrays.asList("가", "다", "마", "하늘"), flatTitles(host));

      // 2차 추가: '가을' -> '하늘' 다음 맨 뒤
      files.add(new String[] {"5", "가을 1권.cbz"});
      lib.scan(1, () -> {});
      assertEquals(java.util.Arrays.asList("가", "다", "마", "하늘", "가을"), flatTitles(host));
    }
  }

  @Test
  public void customSortWithRatingGroupingAndMergePreserveCustomOrder() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs
        .edit()
        .clear()
        .putInt("sortDefaultVersion", 2)
        .putBoolean("groupByRating", true)
        .putInt("sort", Main.SORT_CUSTOM)
        .putBoolean("sortDesc", false)
        .apply();
    host.frame = new FrameLayout(host);
    host.setContentView(host.frame);

    String authority = "comics.custom.rating";
    String treeUrl =
        android.provider.DocumentsContract.buildTreeDocumentUri(authority, "root").toString();
    java.util.List<String[]> files = new java.util.ArrayList<>();
    files.add(new String[] {"1", "나루토 1권.cbz"});
    files.add(new String[] {"2", "원피스 1권.cbz"});
    registerTreeProvider(host, authority, files);

    try (Library lib = new Library(host)) {
      host.db = lib;
      lib.exec("INSERT INTO sources(id,url) VALUES(1,?)", treeUrl);
      lib.scan(1, () -> {});
      lib.exec("UPDATE books SET rating=5 WHERE grp='series:나루토'");

      // 새 책 '강철' 추가: 0점 섹션(맨 아래)에서 '원피스' 뒤(맨 뒤)에 배치
      files.add(new String[] {"3", "강철 1권.cbz"});
      lib.scan(1, () -> {});
      assertEquals(java.util.Arrays.asList("나루토", "원피스", "강철"), flatTitles(host));
      assertEquals(2, host.sectionAdapter.sections.size());
      assertEquals(5, host.sectionAdapter.sections.get(0).rating);
      assertEquals(0, host.sectionAdapter.sections.get(1).rating);
      assertEquals("원피스", host.sectionAdapter.sections.get(1).items.get(0).title);
      assertEquals("강철", host.sectionAdapter.sections.get(1).items.get(1).title);

      // 작품 합치기: 원피스(2)에 강철(3)을 합쳐도 원피스의 customOrder(2)를 유지해야 함
      int orderBefore = lib.groupCustomOrder("series:원피스");
      assertEquals(
          1,
          host.mergeSeriesGroups(
              java.util.Arrays.asList("series:원피스", "series:강철"), "series:원피스"));
      assertEquals(orderBefore, lib.groupCustomOrder("series:원피스"));
    }
  }

  @Test
  public void nonCustomSortWithoutExistingCustomOrderLeavesZero() throws Exception {
    Main host = Robolectric.buildActivity(Main.class).get();
    host.prefs = host.getSharedPreferences("options", 0);
    host.prefs
        .edit()
        .clear()
        .putInt("sortDefaultVersion", 2)
        .putInt("sort", Main.SORT_TITLE)
        .putBoolean("sortDesc", false)
        .apply();
    String authority = "comics.custom.off";
    String treeUrl =
        android.provider.DocumentsContract.buildTreeDocumentUri(authority, "root").toString();
    java.util.List<String[]> files = new java.util.ArrayList<>();
    files.add(new String[] {"1", "블리치 1권.cbz"});
    registerTreeProvider(host, authority, files);
    try (Library lib = new Library(host)) {
      lib.exec("INSERT INTO sources(id,url) VALUES(1,?)", treeUrl);
      lib.scan(1, () -> {});
      assertEquals(1, lib.books().size());
      assertEquals(0, lib.books().get(0).customOrder);
    }
  }
}
