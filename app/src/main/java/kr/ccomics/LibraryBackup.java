package kr.ccomics;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Base64;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/**
 * 서재 메타데이터 JSON 백업 및 복원.
 * 읽은 페이지·완독·별점·즐겨찾기·책장·책갈피·사용자 정의 순서·수동 작품 합치기·시리즈별 읽기 방향/첫 장 단독 설정을
 * 기기 교체나 경로 변경 후에도 url → 지문(fingerprint) → 작품키+권수 → 정규화 제목 순으로 안전하게 매칭 복원한다.
 */
final class LibraryBackup {
  static final int SCHEMA_VERSION = 1;

  static final class ExportResult {
    final int books;
    final int shelves;
    final int marks;

    ExportResult(int books, int shelves, int marks) {
      this.books = books;
      this.shelves = shelves;
      this.marks = marks;
    }
  }

  static final class ImportResult {
    final int restoredBooks;
    final int unmatchedBooks;
    final int restoredMarks;
    final int restoredShelves;
    final int restoredSeriesOptions;

    ImportResult(
        int restoredBooks,
        int unmatchedBooks,
        int restoredMarks,
        int restoredShelves,
        int restoredSeriesOptions) {
      this.restoredBooks = restoredBooks;
      this.unmatchedBooks = unmatchedBooks;
      this.restoredMarks = restoredMarks;
      this.restoredShelves = restoredShelves;
      this.restoredSeriesOptions = restoredSeriesOptions;
    }
  }

  static ExportResult exportToStream(
      Context ctx, Library db, SharedPreferences prefs, OutputStream out) throws Exception {
    JSONObject root = new JSONObject();
    root.put("schemaVersion", SCHEMA_VERSION);
    root.put("exportedAt", System.currentTimeMillis());

    List<String> shelfNames = db.strings("SELECT name FROM shelves ORDER BY name");
    JSONArray shelvesArr = new JSONArray();
    for (String s : shelfNames) shelvesArr.put(s);
    root.put("shelves", shelvesArr);

    Map<Long, List<Integer>> marksByBook = new HashMap<>();
    int totalMarks = 0;
    try (Cursor c =
        db.getReadableDatabase().rawQuery("SELECT book, page FROM marks ORDER BY book, page", null)) {
      while (c.moveToNext()) {
        long bid = c.getLong(0);
        int pg = c.getInt(1);
        marksByBook.computeIfAbsent(bid, k -> new ArrayList<>()).add(pg);
        totalMarks++;
      }
    }

    List<Library.Book> allBooks = db.books();
    Set<String> activeGroups = new LinkedHashSet<>();
    JSONArray booksArr = new JSONArray();
    for (Library.Book b : allBooks) {
      activeGroups.add(b.grp);
      JSONObject obj = new JSONObject();
      obj.put("url", b.url);
      obj.put("fingerprint", b.fingerprint);
      obj.put("title", b.title);
      obj.put("series", b.series);
      obj.put("grp", b.grp);
      obj.put("comicSeries", b.comicSeries);
      obj.put("comicNumber", b.comicNumber);
      obj.put("seriesKey", computeSeriesKey(b));
      obj.put("volumeNumber", computeVolumeNumber(b));
      obj.put("titleKey", Order.seriesKey(b.title));
      obj.put("shelf", b.shelf);
      obj.put("pages", b.pages);
      obj.put("page", b.page);
      obj.put("opened", b.opened);
      obj.put("done", b.done);
      obj.put("fav", b.fav);
      obj.put("rating", b.rating);
      obj.put("rep", b.rep);
      obj.put("cover", b.cover);
      obj.put("manualGroup", b.manualGroup);
      obj.put("customOrder", b.customOrder);
      List<Integer> marks = marksByBook.get(b.id);
      if (marks != null && !marks.isEmpty()) {
        JSONArray mArr = new JSONArray();
        for (int p : marks) mArr.put(p);
        obj.put("marks", mArr);
      }
      booksArr.put(obj);
    }
    root.put("books", booksArr);

    JSONArray seriesOptsArr = new JSONArray();
    if (prefs != null) {
      for (String grp : activeGroups) {
        if (grp == null || grp.isEmpty()) continue;
        String b64 = Base64.encodeToString(grp.getBytes(StandardCharsets.UTF_8), 2);
        boolean hasRtl = prefs.contains("rtl-" + b64);
        boolean hasSolo = prefs.contains("solo-" + b64);
        if (hasRtl || hasSolo) {
          JSONObject so = new JSONObject();
          so.put("grp", grp);
          if (hasRtl) so.put("rtl", prefs.getBoolean("rtl-" + b64, true));
          if (hasSolo) so.put("solo", prefs.getBoolean("solo-" + b64, false));
          seriesOptsArr.put(so);
        }
      }
    }
    root.put("seriesOptions", seriesOptsArr);

    Writer writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
    writer.write(root.toString(2));
    writer.flush();
    return new ExportResult(allBooks.size(), shelfNames.size(), totalMarks);
  }

  static ImportResult importFromStream(
      Context ctx, Library db, SharedPreferences prefs, InputStream in) throws Exception {
    ByteArrayOutputStream raw = new ByteArrayOutputStream();
    byte[] buf = new byte[16384];
    int n;
    long totalRead = 0;
    while ((n = in.read(buf)) > 0) {
      totalRead += n;
      if (totalRead > (64L << 20)) throw new IOException("백업 파일 크기가 너무 큽니다 (최대 64MB).");
      raw.write(buf, 0, n);
    }
    JSONObject root;
    try {
      root = new JSONObject(raw.toString("UTF-8"));
    } catch (JSONException e) {
      throw new IOException("올바른 Ccomics 백업 JSON 파일이 아닙니다.");
    }
    if (!root.has("books")) throw new IOException("백업 파일에 서재 데이터(books)가 없습니다.");

    List<Library.Book> currentBooks = db.books();
    Map<String, Library.Book> byUrl = new HashMap<>(currentBooks.size() * 2);
    Map<String, List<Library.Book>> byFp = new HashMap<>(currentBooks.size() * 2);
    Map<String, List<Library.Book>> bySeriesVol = new HashMap<>(currentBooks.size() * 2);
    Map<String, List<Library.Book>> byTitleKey = new HashMap<>(currentBooks.size() * 2);
    for (Library.Book b : currentBooks) {
      if (!b.url.isEmpty()) byUrl.put(b.url, b);
      if (!b.fingerprint.isEmpty()) {
        byFp.computeIfAbsent(b.fingerprint, k -> new ArrayList<>(1)).add(b);
      }
      String sk = computeSeriesKey(b);
      int vol = computeVolumeNumber(b);
      if (!sk.isEmpty() && vol >= 0) {
        bySeriesVol.computeIfAbsent(sk + "#" + vol, k -> new ArrayList<>(1)).add(b);
      }
      String tk = Order.seriesKey(b.title);
      if (!tk.isEmpty()) {
        byTitleKey.computeIfAbsent(tk, k -> new ArrayList<>(1)).add(b);
      }
    }

    int restoredShelves = 0;
    int restoredBooks = 0;
    int unmatchedBooks = 0;
    int restoredMarks = 0;
    int restoredSeriesOpts = 0;
    Set<Long> matchedIds = new HashSet<>();
    Map<String, String> groupRemap = new HashMap<>();

    SQLiteDatabase sqlDb = db.getWritableDatabase();
    sqlDb.beginTransactionNonExclusive();
    try {
      JSONArray shelvesArr = root.optJSONArray("shelves");
      if (shelvesArr != null) {
        for (int i = 0; i < shelvesArr.length(); i++) {
          String s = shelvesArr.optString(i, "").trim();
          if (!s.isEmpty()) {
            sqlDb.execSQL("INSERT OR IGNORE INTO shelves VALUES(?)", new Object[] {s});
            restoredShelves++;
          }
        }
      }

      JSONArray booksArr = root.optJSONArray("books");
      if (booksArr != null) {
        for (int i = 0; i < booksArr.length(); i++) {
          JSONObject rec = booksArr.optJSONObject(i);
          if (rec == null) continue;
          Library.Book target = findMatch(rec, byUrl, byFp, bySeriesVol, byTitleKey, matchedIds);
          if (target == null) {
            unmatchedBooks++;
            continue;
          }
          matchedIds.add(target.id);
          String backupGrp = rec.optString("grp", "");
          String backupSeries = rec.optString("series", "");
          boolean manualGroup = rec.optBoolean("manualGroup", false);
          String nextGrp = (manualGroup && !backupGrp.isEmpty()) ? backupGrp : target.grp;
          String nextSeries =
              (manualGroup && !backupSeries.isEmpty()) ? backupSeries : target.series;
          if (!backupGrp.isEmpty()) groupRemap.put(backupGrp, nextGrp);

          int backupPage = Math.max(0, rec.optInt("page", 0));
          int nextPage = target.pages > 0 ? Math.min(backupPage, target.pages - 1) : backupPage;
          long nextOpened = Math.max(0L, rec.optLong("opened", 0L));
          boolean nextDone = rec.optBoolean("done", false);
          boolean nextFav = rec.optBoolean("fav", false);
          int nextRating = Math.max(0, Math.min(5, rec.optInt("rating", 0)));
          String nextShelf = rec.optString("shelf", "").trim();
          if (!nextShelf.isEmpty()) {
            sqlDb.execSQL("INSERT OR IGNORE INTO shelves VALUES(?)", new Object[] {nextShelf});
          }
          boolean nextRep = rec.optBoolean("rep", target.rep);
          String nextCover = rec.optString("cover", target.cover);
          int nextCustomOrder = Math.max(0, rec.optInt("customOrder", target.customOrder));

          sqlDb.execSQL(
              "UPDATE books SET"
                  + " grp=?,series=?,shelf=?,page=?,opened=?,done=?,fav=?,rating=?,rep=?,cover=?,manualGroup=?,customOrder=?"
                  + " WHERE id=?",
              new Object[] {
                nextGrp,
                nextSeries,
                nextShelf,
                nextPage,
                nextOpened,
                nextDone ? 1 : 0,
                nextFav ? 1 : 0,
                nextRating,
                nextRep ? 1 : 0,
                nextCover == null ? "" : nextCover,
                manualGroup ? 1 : (target.manualGroup ? 1 : 0),
                nextCustomOrder,
                target.id
              });
          restoredBooks++;

          JSONArray marksArr = rec.optJSONArray("marks");
          if (marksArr != null && marksArr.length() > 0) {
            for (int m = 0; m < marksArr.length(); m++) {
              int mp = marksArr.optInt(m, -1);
              if (mp >= 0 && (target.pages <= 0 || mp < target.pages)) {
                sqlDb.execSQL(
                    "INSERT OR IGNORE INTO marks(book,page) VALUES(?,?)",
                    new Object[] {target.id, mp});
                restoredMarks++;
              }
            }
          }
        }
      }
      sqlDb.setTransactionSuccessful();
    } finally {
      sqlDb.endTransaction();
    }

    if (prefs != null) {
      JSONArray seriesOpts = root.optJSONArray("seriesOptions");
      if (seriesOpts != null && seriesOpts.length() > 0) {
        SharedPreferences.Editor ed = prefs.edit();
        for (int i = 0; i < seriesOpts.length(); i++) {
          JSONObject so = seriesOpts.optJSONObject(i);
          if (so == null) continue;
          String grp = so.optString("grp", "");
          if (grp.isEmpty()) continue;
          String mappedGrp = groupRemap.getOrDefault(grp, grp);
          String b64 = Base64.encodeToString(mappedGrp.getBytes(StandardCharsets.UTF_8), 2);
          boolean touched = false;
          if (so.has("rtl")) {
            ed.putBoolean("rtl-" + b64, so.optBoolean("rtl", true));
            touched = true;
          }
          if (so.has("solo")) {
            ed.putBoolean("solo-" + b64, so.optBoolean("solo", false));
            touched = true;
          }
          if (touched) restoredSeriesOpts++;
        }
        ed.apply();
      }
    }

    return new ImportResult(
        restoredBooks, unmatchedBooks, restoredMarks, restoredShelves, restoredSeriesOpts);
  }

  private static Library.Book findMatch(
      JSONObject rec,
      Map<String, Library.Book> byUrl,
      Map<String, List<Library.Book>> byFp,
      Map<String, List<Library.Book>> bySeriesVol,
      Map<String, List<Library.Book>> byTitleKey,
      Set<Long> matchedIds) {
    String url = rec.optString("url", "");
    if (!url.isEmpty()) {
      Library.Book exact = byUrl.get(url);
      if (exact != null && !matchedIds.contains(exact.id)) return exact;
    }
    String fp = rec.optString("fingerprint", "");
    if (!fp.isEmpty()) {
      Library.Book b = pickFirstUnmatched(byFp.get(fp), matchedIds);
      if (b != null) return b;
    }
    String sk = rec.optString("seriesKey", "");
    int vol = rec.optInt("volumeNumber", -1);
    if (!sk.isEmpty() && vol >= 0) {
      Library.Book b = pickFirstUnmatched(bySeriesVol.get(sk + "#" + vol), matchedIds);
      if (b != null) return b;
    }
    String tk = rec.optString("titleKey", "");
    if (!tk.isEmpty()) {
      List<Library.Book> list = byTitleKey.get(tk);
      if (list != null && list.size() == 1 && !matchedIds.contains(list.get(0).id)) {
        return list.get(0);
      }
    }
    return null;
  }

  private static Library.Book pickFirstUnmatched(List<Library.Book> list, Set<Long> matchedIds) {
    if (list == null) return null;
    for (Library.Book b : list) {
      if (!matchedIds.contains(b.id)) return b;
    }
    return null;
  }

  static String computeSeriesKey(Library.Book b) {
    String s = !b.comicSeries.isEmpty() ? Order.cleanComicSeries(b.comicSeries) : b.series;
    if (s == null || s.isEmpty()) s = Order.series(b.title + ".zip");
    return Order.seriesKey(s == null ? "" : s);
  }

  static int computeVolumeNumber(Library.Book b) {
    if (b.comicNumber != null && !b.comicNumber.isEmpty()) {
      try {
        double d = Double.parseDouble(b.comicNumber.trim());
        if (d >= 0 && d == Math.floor(d)) return (int) d;
      } catch (NumberFormatException ignored) {
      }
    }
    Order.Volume v = Order.volume(b.title + ".zip");
    return v != null ? v.number : -1;
  }
}
