package kr.ccomics;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import android.graphics.Bitmap;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.security.keystore.*;
import android.util.Base64;
import java.io.*;
import java.security.KeyStore;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import jcifs.*;
import jcifs.smb.*;

final class Library extends SQLiteOpenHelper {
  final Context ctx;
  final File covers;

  static final String PREF_COMIC_INFO_EXTENDED = "comicInfoExtendedEnabled";
  static final String PREF_EXTRA_FORMATS = "extraFormatsEnabled";

  static boolean isComicInfoExtendedEnabled(Context ctx) {
    return ctx != null
        && ctx.getSharedPreferences("options", 0).getBoolean(PREF_COMIC_INFO_EXTENDED, false);
  }

  static boolean isExtraFormatsEnabled(Context ctx) {
    return ctx != null
        && ctx.getSharedPreferences("options", 0).getBoolean(PREF_EXTRA_FORMATS, false);
  }

  Library(Context c) {
    super(c, "library.db", null, 7);
    ctx = c;
    setWriteAheadLoggingEnabled(true);
    covers = new File(c.getFilesDir(), "covers");
    covers.mkdirs();
  }

  public void onCreate(SQLiteDatabase db) {
    db.execSQL(
        "CREATE TABLE sources(id INTEGER PRIMARY KEY,url TEXT UNIQUE,user TEXT,secret TEXT)");
    db.execSQL(
        "CREATE TABLE books(id INTEGER PRIMARY KEY,source INTEGER,url TEXT UNIQUE,title TEXT,series"
            + " TEXT,grp TEXT,shelf TEXT DEFAULT '',size INTEGER,changed INTEGER,seen"
            + " INTEGER,missing INTEGER DEFAULT 0,pages INTEGER DEFAULT 0,page INTEGER DEFAULT"
            + " 0,opened INTEGER DEFAULT 0,done INTEGER DEFAULT 0,fav INTEGER DEFAULT 0,cover TEXT"
            + " DEFAULT '',rep INTEGER DEFAULT 0,error TEXT DEFAULT '')");
    db.execSQL("ALTER TABLE books ADD COLUMN fingerprint TEXT DEFAULT ''");
    db.execSQL("ALTER TABLE books ADD COLUMN manualGroup INTEGER DEFAULT 0");
    db.execSQL("ALTER TABLE books ADD COLUMN bundle INTEGER DEFAULT 0");
    db.execSQL("ALTER TABLE books ADD COLUMN rating INTEGER DEFAULT 0");
    db.execSQL("ALTER TABLE books ADD COLUMN comicSeries TEXT DEFAULT ''");
    db.execSQL("ALTER TABLE books ADD COLUMN comicNumber TEXT DEFAULT ''");
    db.execSQL("ALTER TABLE books ADD COLUMN customOrder INTEGER DEFAULT 0");
    db.execSQL("ALTER TABLE books ADD COLUMN writer TEXT DEFAULT ''");
    db.execSQL("ALTER TABLE books ADD COLUMN genre TEXT DEFAULT ''");
    db.execSQL("ALTER TABLE books ADD COLUMN summary TEXT DEFAULT ''");
    db.execSQL("ALTER TABLE books ADD COLUMN publisher TEXT DEFAULT ''");
    db.execSQL("ALTER TABLE books ADD COLUMN year TEXT DEFAULT ''");
    db.execSQL("ALTER TABLE books ADD COLUMN manga TEXT DEFAULT ''");
    db.execSQL("CREATE INDEX series_index ON books(grp)");
    db.execSQL("CREATE INDEX IF NOT EXISTS books_source_idx ON books(source)");
    db.execSQL("CREATE INDEX IF NOT EXISTS books_vis_idx ON books(missing, bundle)");
    db.execSQL("CREATE INDEX IF NOT EXISTS books_fp_idx ON books(source, fingerprint)");
    db.execSQL("CREATE TABLE shelves(name TEXT PRIMARY KEY)");
    db.execSQL("CREATE TABLE marks(book INTEGER,page INTEGER,PRIMARY KEY(book,page))");
  }

  public void onUpgrade(SQLiteDatabase db, int from, int to) {
    if (from < 3) db.execSQL("ALTER TABLE books ADD COLUMN manualGroup INTEGER DEFAULT -1");
    if (from < 2) db.execSQL("ALTER TABLE books ADD COLUMN fingerprint TEXT DEFAULT ''");
    if (from < 4) db.execSQL("ALTER TABLE books ADD COLUMN bundle INTEGER DEFAULT 0");
    if (from < 5) {
      db.execSQL("ALTER TABLE books ADD COLUMN rating INTEGER DEFAULT 0");
      db.execSQL("ALTER TABLE books ADD COLUMN comicSeries TEXT DEFAULT ''");
      db.execSQL("ALTER TABLE books ADD COLUMN comicNumber TEXT DEFAULT ''");
    }
    if (from < 6) {
      db.execSQL("ALTER TABLE books ADD COLUMN customOrder INTEGER DEFAULT 0");
    }
    if (from < 7) {
      db.execSQL("ALTER TABLE books ADD COLUMN writer TEXT DEFAULT ''");
      db.execSQL("ALTER TABLE books ADD COLUMN genre TEXT DEFAULT ''");
      db.execSQL("ALTER TABLE books ADD COLUMN summary TEXT DEFAULT ''");
      db.execSQL("ALTER TABLE books ADD COLUMN publisher TEXT DEFAULT ''");
      db.execSQL("ALTER TABLE books ADD COLUMN year TEXT DEFAULT ''");
      db.execSQL("ALTER TABLE books ADD COLUMN manga TEXT DEFAULT ''");
      db.execSQL("CREATE INDEX IF NOT EXISTS books_source_idx ON books(source)");
      db.execSQL("CREATE INDEX IF NOT EXISTS books_vis_idx ON books(missing, bundle)");
      db.execSQL("CREATE INDEX IF NOT EXISTS books_fp_idx ON books(source, fingerprint)");
    }
  }

  static class Book {
    long id, source, size, changed, opened;
    String url, title, series, grp, shelf, cover, error, comicSeries, comicNumber, fingerprint;
    String writer, genre, summary, publisher, year, manga;
    int pages, page, rating, customOrder;
    boolean fav, done, rep, missing, manualGroup;

    Book(Cursor c) {
      id = c.getLong(0);
      source = c.getLong(1);
      url = str(c, 2);
      title = str(c, 3);
      series = str(c, 4);
      grp = str(c, 5);
      shelf = str(c, 6);
      size = c.getLong(7);
      changed = c.getLong(8);
      pages = c.getInt(9);
      page = c.getInt(10);
      opened = c.getLong(11);
      done = c.getInt(12) != 0;
      fav = c.getInt(13) != 0;
      cover = str(c, 14);
      rep = c.getInt(15) != 0;
      missing = c.getInt(16) != 0;
      error = str(c, 17);
      rating = c.getInt(18);
      manualGroup = c.getInt(19) == 1;
      comicSeries = str(c, 20);
      comicNumber = str(c, 21);
      customOrder = c.getInt(22);
      fingerprint = c.getColumnCount() > 23 ? str(c, 23) : "";
      writer = c.getColumnCount() > 24 ? str(c, 24) : "";
      genre = c.getColumnCount() > 25 ? str(c, 25) : "";
      summary = c.getColumnCount() > 26 ? str(c, 26) : "";
      publisher = c.getColumnCount() > 27 ? str(c, 27) : "";
      year = c.getColumnCount() > 28 ? str(c, 28) : "";
      manga = c.getColumnCount() > 29 ? str(c, 29) : "";
    }

    private static String str(Cursor c, int index) {
      String s = c.getString(index);
      return s == null ? "" : s;
    }
  }

  static final String SELECT =
      "SELECT"
          + " id,source,url,title,series,grp,shelf,size,changed,pages,page,opened,done,fav,cover,rep,missing,error,rating,manualGroup,comicSeries,comicNumber,customOrder,fingerprint,writer,genre,summary,publisher,year,manga"
          + " FROM books";

  List<Book> books() {
    List<Book> r = new ArrayList<>();
    try (Cursor c = getReadableDatabase().rawQuery(SELECT + " WHERE missing=0 AND bundle=0", null)) {
      while (c.moveToNext()) r.add(new Book(c));
    }
    return r;
  }

  /** 원격 보관함 매칭용: 숨김·누락·묶음 원본을 포함해 PC 원격(HTTP/HTTPS) 책 전체를 돌려준다. */
  List<Book> allRemoteBooks() {
    List<Book> r = new ArrayList<>();
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(SELECT + " WHERE url LIKE 'http://%' OR url LIKE 'https://%'", null)) {
      while (c.moveToNext()) r.add(new Book(c));
    }
    return r;
  }

  Book get(long id) {
    try (Cursor c =
        getReadableDatabase().rawQuery(SELECT + " WHERE id=?", new String[] {"" + id})) {
      return c.moveToFirst() ? new Book(c) : null;
    }
  }

  void exec(String sql, Object... args) {
    getWritableDatabase().execSQL(sql, args);
  }

  List<String> strings(String sql, String... args) {
    List<String> r = new ArrayList<>();
    try (Cursor c = getReadableDatabase().rawQuery(sql, args)) {
      while (c.moveToNext()) r.add(c.getString(0));
    }
    return r;
  }

  static SecretKey key() throws Exception {
    KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
    ks.load(null);
    if (ks.containsAlias("ccomics.smb")) return (SecretKey) ks.getKey("ccomics.smb", null);
    KeyGenerator gen = KeyGenerator.getInstance("AES", "AndroidKeyStore");
    gen.init(
        new KeyGenParameterSpec.Builder(
                "ccomics.smb", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build());
    return gen.generateKey();
  }

  static String encrypt(String password) throws Exception {
    if (password.isEmpty()) return "";
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.ENCRYPT_MODE, key());
    return Base64.encodeToString(cipher.getIV(), 2)
        + "."
        + Base64.encodeToString(cipher.doFinal(password.getBytes("UTF-8")), 2);
  }

  static String decrypt(String value) throws Exception {
    if (value.isEmpty()) return "";
    String[] s = value.split("\\.");
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(s[0], 2)));
    return new String(cipher.doFinal(Base64.decode(s[1], 2)), "UTF-8");
  }

  static final class Source {
    final long id;
    final String url, user;

    Source(long id, String url, String user) {
      this.id = id;
      this.url = url;
      this.user = user;
    }
  }

  static final int SOURCE_LOCAL = 0, SOURCE_SMB = 1, SOURCE_PC = 2, SOURCE_PIKPAK = 3;

  static int sourceKind(String url) {
    if (url == null || url.isEmpty()) return SOURCE_LOCAL;
    if (WebDav.isPikPak(url)) return SOURCE_PIKPAK;
    if (WebDav.isUrl(url)) return SOURCE_PC;
    if (url.startsWith("smb://")) return SOURCE_SMB;
    return SOURCE_LOCAL;
  }

  static String sourceDisplayName(String url) {
    if (url == null || url.isEmpty()) return "알 수 없는 폴더";
    if (WebDav.isUrl(url)) return WebDav.displayName(url);
    if (url.startsWith("smb://")) {
      String stripped = url.substring("smb://".length()).replaceAll("/+$", "");
      return stripped.isEmpty() ? "Windows 공유" : stripped;
    }
    try {
      Uri uri = Uri.parse(url);
      String docId = null;
      if (DocumentsContract.isTreeUri(uri)) {
        docId = DocumentsContract.getTreeDocumentId(uri);
      } else {
        docId = Uri.decode(uri.getLastPathSegment());
      }
      if (docId != null && !docId.isEmpty()) {
        if (docId.startsWith("primary:")) {
          String rel = docId.substring("primary:".length());
          return rel.isEmpty() ? "내장 저장소" : "내장 저장소/" + rel;
        }
        int colon = docId.indexOf(':');
        if (colon > 0 && colon + 1 < docId.length()) {
          return docId.substring(0, colon) + "/" + docId.substring(colon + 1);
        }
        return docId;
      }
    } catch (Exception ignored) {
    }
    return Uri.decode(url);
  }

  List<Source> allSources() {
    List<Source> out = new ArrayList<>();
    try (Cursor c =
        getReadableDatabase().rawQuery("SELECT id,url,user FROM sources ORDER BY id", null)) {
      while (c.moveToNext())
        out.add(
            new Source(
                c.getLong(0),
                c.getString(1) == null ? "" : c.getString(1),
                c.getString(2) == null ? "" : c.getString(2)));
    }
    return out;
  }

  List<Source> remoteSources() {
    List<Source> out = new ArrayList<>();
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT id,url,user FROM sources WHERE url LIKE 'http://%' OR url LIKE 'https://%' ORDER BY id",
                null)) {
      while (c.moveToNext())
        out.add(
            new Source(
                c.getLong(0),
                c.getString(1) == null ? "" : c.getString(1),
                c.getString(2) == null ? "" : c.getString(2)));
    }
    return out;
  }

  void deleteShelf(String name) {
    if (name == null || name.isEmpty()) return;
    SQLiteDatabase database = getWritableDatabase();
    database.beginTransactionNonExclusive();
    try {
      database.execSQL("UPDATE books SET shelf='' WHERE shelf=?", new Object[] {name});
      database.execSQL("DELETE FROM shelves WHERE name=?", new Object[] {name});
      database.setTransactionSuccessful();
    } finally {
      database.endTransaction();
    }
  }

  /** 지정한 권 ID 목록을 일괄 완독 처리한다. */
  void markBooksDone(Collection<Long> ids) {
    if (ids == null || ids.isEmpty()) return;
    SQLiteDatabase database = getWritableDatabase();
    database.beginTransactionNonExclusive();
    try {
      SQLiteStatement stmt = database.compileStatement("UPDATE books SET done=1 WHERE id=?");
      try {
        for (Long id : ids) {
          if (id == null) continue;
          stmt.bindLong(1, id);
          stmt.executeUpdateDelete();
        }
      } finally {
        stmt.close();
      }
      database.setTransactionSuccessful();
    } finally {
      database.endTransaction();
    }
  }

  /** 시리즈 전체의 읽은 위치·완독 상태를 미독으로 초기화한다. */
  void resetSeriesReadState(String grp) {
    if (grp == null || grp.isEmpty()) return;
    exec("UPDATE books SET done=0,opened=0,page=0 WHERE grp=?", grp);
  }

  Source source(long id) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery("SELECT id,url,user FROM sources WHERE id=?", new String[] {"" + id})) {
      if (!c.moveToFirst()) return null;
      return new Source(
          c.getLong(0),
          c.getString(1) == null ? "" : c.getString(1),
          c.getString(2) == null ? "" : c.getString(2));
    }
  }

  int sourceBookCount(long id) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT count(*) FROM books WHERE source=? AND missing=0 AND bundle=0",
                new String[] {"" + id})) {
      return c.moveToFirst() ? c.getInt(0) : 0;
    }
  }

  void updateSourceAuth(long id, String user, String password) throws Exception {
    exec("UPDATE sources SET user=?,secret=? WHERE id=?", user, encrypt(password), id);
    reconnect(id);
  }

  /** 원격·로컬 폴더 연결 해제: 해당 소스의 책·북마크·표지·캐시를 정리하고 소스 레코드를 지운다. */
  void removeSource(long id) {
    List<String> bookIds = strings("SELECT id FROM books WHERE source=?", "" + id);
    List<String> bookUrls = strings("SELECT url FROM books WHERE source=?", "" + id);
    SQLiteDatabase database = getWritableDatabase();
    database.beginTransactionNonExclusive();
    try {
      database.execSQL("DELETE FROM marks WHERE book IN (SELECT id FROM books WHERE source=?)", new Object[] {id});
      database.execSQL("DELETE FROM books WHERE source=?", new Object[] {id});
      database.execSQL("DELETE FROM sources WHERE id=?", new Object[] {id});
      database.setTransactionSuccessful();
    } finally {
      database.endTransaction();
    }
    reconnect(id);
    for (String bid : bookIds) coverFile(Long.parseLong(bid)).delete();
    Set<String> cacheFiles = new HashSet<>();
    for (String u : bookUrls) if (WebDav.isUrl(u)) cacheFiles.add(RemoteBooks.fileName(u));
    if (!cacheFiles.isEmpty()) RemoteBooks.deleteAll(ctx, cacheFiles);
  }

  long register(String url, String user, String password) throws Exception {
    String secret = encrypt(password);
    exec("INSERT OR IGNORE INTO sources(url,user,secret) VALUES(?,?,?)", url, user, secret);
    exec("UPDATE sources SET user=?,secret=? WHERE url=?", user, secret, url);
    return Long.parseLong(strings("SELECT id FROM sources WHERE url=?", url).get(0));
  }

  final Map<Long, CIFSContext> sessions = new HashMap<>();

  synchronized CIFSContext session(long id) throws Exception {
    CIFSContext s = sessions.get(id);
    if (s == null) {
      try (Cursor c =
          getReadableDatabase()
              .rawQuery("SELECT user,secret FROM sources WHERE id=?", new String[] {"" + id})) {
        if (!c.moveToFirst()) throw new IOException("연결 정보가 없습니다.");
        s = Archive.server(c.getString(0), decrypt(c.getString(1)));
        sessions.put(id, s);
      }
    }
    return s;
  }

  synchronized void reconnect(long id) {
    httpAuths.remove(id);
    CIFSContext old = sessions.remove(id);
    if (old != null)
      try {
        old.close();
      } catch (Exception ignored) {
      }
  }

  final Map<Long, String> httpAuths = new HashMap<>();

  /** PC 원격 폴더(WebDAV) 접속용 인증 헤더. */
  synchronized String httpAuth(long id) throws Exception {
    String a = httpAuths.get(id);
    if (a == null) {
      try (Cursor c =
          getReadableDatabase()
              .rawQuery("SELECT user,secret FROM sources WHERE id=?", new String[] {"" + id})) {
        if (!c.moveToFirst()) throw new IOException("연결 정보가 없습니다.");
        a = WebDav.auth(c.getString(0), decrypt(c.getString(1)));
        httpAuths.put(id, a);
      }
    }
    return a;
  }

  /** 기기 밖(Windows 공유·PC 원격 폴더)에서 읽는 책인지. */
  static boolean external(Book b) {
    return b.url.startsWith("smb://") || WebDav.isUrl(b.url);
  }

  Archive open(Book b) throws Exception {
    if (WebDav.isUrl(b.url)) {
      // 보관함에 받아 둔 권은 PC·네트워크 없이 저장본으로 연다.
      if (RemoteBooks.has(ctx, b.url)) return new Archive(ctx, RemoteBooks.localAddress(ctx, b.url), null);
      return new Archive(ctx, b.url, null, httpAuth(b.source), b.size);
    }
    return new Archive(ctx, b.url, b.url.startsWith("smb://") ? session(b.source) : null);
  }

  /** 표지·쪽수 색인용: 원격 WebDAV 책은 무디스크 QuickChannel로 64KB 목차 + 표지 1장만 빠르게 읽는다. */
  Archive openForScan(Book b) throws Exception {
    if (WebDav.isUrl(b.url)) {
      if (RemoteBooks.has(ctx, b.url))
        return new Archive(ctx, RemoteBooks.localAddress(ctx, b.url), null);
      long knownSize = b.size;
      int split = b.url.indexOf(Archive.NESTED);
      if (split >= 0) {
        knownSize = -1L;
        String outerUrl = b.url.substring(0, split);
        try (Cursor c =
            getReadableDatabase()
                .rawQuery("SELECT size FROM books WHERE url=?", new String[] {outerUrl})) {
          if (c.moveToFirst() && c.getLong(0) > 0) knownSize = c.getLong(0);
        }
      }
      return Archive.openQuick(ctx, b.url, httpAuth(b.source), knownSize);
    }
    return open(b);
  }

  private Set<Long> existingCoverIds() {
    String[] files = covers.list();
    if (files == null || files.length == 0) return Collections.emptySet();
    Set<Long> ids = new HashSet<>(files.length * 2);
    for (String f : files) {
      if (f.endsWith(".jpg") && f.length() > 4) {
        try {
          ids.add(Long.parseLong(f.substring(0, f.length() - 4)));
        } catch (NumberFormatException ignored) {
        }
      }
    }
    return ids;
  }

  final class IndexBatch {
    final long source, token;
    final List<Long> pending;
    final Set<Long> coverIds;
    final List<Runnable> updates = new ArrayList<>(128);

    IndexBatch(long source, long token, List<Long> pending, Set<Long> coverIds) {
      this.source = source;
      this.token = token;
      this.pending = pending;
      this.coverIds = coverIds;
    }

    synchronized void add(String url, String name, String parent, long size, long modified) {
      updates.add(() -> record(source, url, name, parent, size, modified, token, pending, coverIds));
      if (updates.size() >= 128) flush();
    }

    synchronized void flush() {
      if (updates.isEmpty()) return;
      SQLiteDatabase database = getWritableDatabase();
      database.beginTransactionNonExclusive();
      try {
        for (Runnable write : updates) write.run();
        database.setTransactionSuccessful();
      } finally {
        database.endTransaction();
        updates.clear();
      }
    }
  }

  interface Notice {
    void changed();

    default void progress(int done, int total) {}
  }

  private static boolean isScanCancelled(java.util.concurrent.atomic.AtomicBoolean cancelled) {
    return cancelled != null && cancelled.get();
  }

  /** WebDAV 하위 폴더들을 병렬 탐색해 초기 색인 목록 수집 지연을 줄인다(다운로드 중에는 양보). */
  private void scanWebDavTree(
      String rootUrl,
      String auth,
      IndexBatch batch,
      boolean pikpak,
      java.util.concurrent.atomic.AtomicBoolean cancelled)
      throws Exception {
    final int workers = pikpak ? 4 : 8;
    final ArrayDeque<String> queue = new ArrayDeque<>();
    final HashSet<String> visited = new HashSet<>();
    final java.util.concurrent.atomic.AtomicReference<Exception> failure =
        new java.util.concurrent.atomic.AtomicReference<>();
    final Object lock = new Object();
    final int[] active = {0};
    queue.add(rootUrl);
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(workers);
    try {
      for (int i = 0; i < workers; i++) {
        pool.execute(
            () -> {
              while (true) {
                if (isScanCancelled(cancelled)) return;
                DownloadService.waitIfDownloadActive();
                if (isScanCancelled(cancelled)) return;
                String parent;
                synchronized (lock) {
                  while (queue.isEmpty()
                      && active[0] > 0
                      && failure.get() == null
                      && !isScanCancelled(cancelled)) {
                    try {
                      lock.wait(250L);
                    } catch (InterruptedException e) {
                      return;
                    }
                  }
                  if (failure.get() != null || isScanCancelled(cancelled) || queue.isEmpty()) return;
                  parent = queue.remove();
                  if (!visited.add(parent)) continue;
                  active[0]++;
                }
                try {
                  List<WebDav.Entry> entries = WebDav.list(parent, auth);
                  if (isScanCancelled(cancelled)) return;
                  List<WebDav.Entry> files = new ArrayList<>();
                  synchronized (lock) {
                    for (WebDav.Entry e : entries) {
                      if (e.dir) queue.add(e.url.endsWith("/") ? e.url : e.url + "/");
                      else files.add(e);
                    }
                    if (!queue.isEmpty()) lock.notifyAll();
                  }
                  // SQLite 일괄 쓰기는 큐 잠금 밖에서 실행해 다른 PROPFIND 워커를 막지 않는다.
                  for (WebDav.Entry e : files) batch.add(e.url, e.name, parent, e.size, e.modified);
                } catch (Exception e) {
                  failure.compareAndSet(null, e);
                } finally {
                  synchronized (lock) {
                    active[0]--;
                    lock.notifyAll();
                  }
                }
              }
            });
      }
      pool.shutdown();
      pool.awaitTermination(10, java.util.concurrent.TimeUnit.MINUTES);
    } finally {
      pool.shutdownNow();
    }
    if (failure.get() != null) throw failure.get();
  }

  /** 한 번 갱신에서 일시 오류(끊김·시간 초과·429 등)로 실패한 책을 다시 확인하기 전 쉬는 간격(차례별). */
  static final long[] WEBDAV_RETRY_DELAYS_MS = {1200L, 3000L};

  /**
   * WebDAV 원격 책 표지·쪽수 색인을 무디스크 QuickChannel + DB 배치 커밋으로 고속 처리한다.
   * PikPak은 429 제한 회피를 위해 초기 동시성을 4로 낮추고, 실패한 책은 직링크 캐시를 비우고 동시 연결을 줄여 재시도한다.
   */
  private void indexPendingWebDav(
      long token,
      ArrayList<Long> pending,
      Notice notice,
      boolean pikpak,
      java.util.concurrent.atomic.AtomicBoolean cancelled) {
    indexPendingWebDav(token, pending, notice, pikpak, cancelled, "", "", null);
  }

  private void indexPendingWebDav(
      long token,
      ArrayList<Long> pending,
      Notice notice,
      boolean pikpak,
      java.util.concurrent.atomic.AtomicBoolean cancelled,
      String fastRootUrl,
      String fastAuth,
      Map<String, String> prebuiltCoverByUrl) {
    final int[] done = {0};
    final int[] total = {pending.size()};
    List<Long> round = new ArrayList<>(pending);
    for (int attempt = 0; attempt <= WEBDAV_RETRY_DELAYS_MS.length && !round.isEmpty(); attempt++) {
      if (isScanCancelled(cancelled)) return;
      if (attempt > 0) {
        try {
          Thread.sleep(WEBDAV_RETRY_DELAYS_MS[attempt - 1]);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
      if (isScanCancelled(cancelled)) return;
      boolean last = attempt == WEBDAV_RETRY_DELAYS_MS.length;
      int maxWorkers = attempt == 0 ? (pikpak ? 4 : 8) : (last ? 1 : 2);
      round =
          indexWebDavRound(
              token,
              round,
              pending,
              notice,
              done,
              total,
              maxWorkers,
              last,
              cancelled,
              fastRootUrl,
              fastAuth,
              prebuiltCoverByUrl);
    }
  }

  /** 로컬 저장소(SAF) 책 표지·쪽수 색인을 멀티코어 병렬 + DB 배치 커밋으로 고속 처리한다. */
  private void indexPendingLocal(
      long token,
      ArrayList<Long> pending,
      Notice notice,
      java.util.concurrent.atomic.AtomicBoolean cancelled) {
    final int maxWorkers = Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 2));
    final int workers = Math.min(maxWorkers, Math.max(1, pending.size()));
    final ArrayDeque<Long> queue = new ArrayDeque<>(pending);
    final Object queueLock = new Object();
    final Object dbLock = new Object();
    final List<Runnable> dbWrites = new ArrayList<>(24);
    final int[] active = {0};
    final int[] done = {0};
    final int[] total = {pending.size()};
    final Runnable flushDb =
        () -> {
          synchronized (dbLock) {
            if (dbWrites.isEmpty()) return;
            SQLiteDatabase database = getWritableDatabase();
            database.beginTransactionNonExclusive();
            try {
              for (Runnable r : dbWrites) r.run();
              database.setTransactionSuccessful();
            } finally {
              database.endTransaction();
              dbWrites.clear();
            }
          }
        };
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(workers);
    try {
      for (int w = 0; w < workers; w++) {
        pool.execute(
            () -> {
              while (true) {
                if (isScanCancelled(cancelled)) return;
                long id;
                synchronized (queueLock) {
                  while (queue.isEmpty() && active[0] > 0 && !isScanCancelled(cancelled)) {
                    try {
                      queueLock.wait(250L);
                    } catch (InterruptedException e) {
                      return;
                    }
                  }
                  if (isScanCancelled(cancelled) || queue.isEmpty()) return;
                  id = queue.remove();
                  active[0]++;
                }
                try {
                  Book b = get(id);
                  if (b == null) continue;
                  try (Archive a = open(b)) {
                    int index = 0;
                    for (int i = 0; i < a.pages.size(); i++)
                      if (a.name(i).equals(b.cover)) {
                        index = i;
                        break;
                      }
                    Bitmap image = a.decodeCover(index, 320, 480);
                    writeCover(id, image);
                    image.recycle();
                    int pageCount = a.pages.size();
                    String fp = a.fingerprint();
                    Archive.ComicInfo ci = a.comicInfo;
                    boolean shouldFlush;
                    synchronized (dbLock) {
                      dbWrites.add(
                          () -> {
                            exec(
                                "UPDATE books SET pages=?,page=min(page,?),done=CASE WHEN done=1 AND ?>pages THEN 0 ELSE done END,fingerprint=?,error='',bundle=0 WHERE id=?",
                                pageCount,
                                pageCount - 1,
                                pageCount,
                                fp,
                                id);
                            applyComicInfo(b, ci);
                          });
                      shouldFlush = dbWrites.size() >= 16;
                    }
                    if (shouldFlush) flushDb.run();
                  } catch (Archive.Bundle bundle) {
                    flushDb.run();
                    ArrayList<Long> added = new ArrayList<>();
                    synchronized (dbLock) {
                      exec("UPDATE books SET bundle=1,pages=0,error='' WHERE id=?", id);
                      expandBundle(b, bundle.volumes, token, added);
                      pending.addAll(added);
                    }
                    if (!added.isEmpty()) {
                      synchronized (queueLock) {
                        queue.addAll(added);
                        total[0] += added.size();
                        queueLock.notifyAll();
                      }
                    }
                  } catch (Exception e) {
                    String errMsg = reason(e);
                    boolean shouldFlush;
                    synchronized (dbLock) {
                      dbWrites.add(() -> exec("UPDATE books SET error=? WHERE id=?", errMsg, id));
                      shouldFlush = dbWrites.size() >= 16;
                    }
                    if (shouldFlush) flushDb.run();
                  }
                  int finished, curTotal;
                  synchronized (queueLock) {
                    finished = ++done[0];
                    curTotal = total[0];
                  }
                  notice.progress(finished, curTotal);
                  if (finished % 20 == 0) {
                    flushDb.run();
                    notice.changed();
                  }
                } finally {
                  synchronized (queueLock) {
                    active[0]--;
                    queueLock.notifyAll();
                  }
                }
              }
            });
      }
      pool.shutdown();
      pool.awaitTermination(30, java.util.concurrent.TimeUnit.MINUTES);
      flushDb.run();
    } catch (InterruptedException ignored) {
      Thread.currentThread().interrupt();
    } finally {
      flushDb.run();
      pool.shutdownNow();
    }
  }

  /** 한 차례 색인. 마지막 차례가 아니면 실패한 책은 오류를 기록하지 않고 돌려준다(진행 수도 올리지 않음). */
  private List<Long> indexWebDavRound(
      long token,
      List<Long> ids,
      ArrayList<Long> pending,
      Notice notice,
      int[] done,
      int[] total,
      int maxWorkers,
      boolean lastRound,
      java.util.concurrent.atomic.AtomicBoolean cancelled,
      String fastRootUrl,
      String fastAuth,
      Map<String, String> prebuiltCoverByUrl) {
    final int workers = Math.min(maxWorkers, Math.max(1, ids.size()));
    final ArrayDeque<Long> queue = new ArrayDeque<>(ids);
    final List<Long> failed = Collections.synchronizedList(new ArrayList<>());
    final Object queueLock = new Object();
    final Object dbLock = new Object();
    final List<Runnable> dbWrites = new ArrayList<>(16);
    final int[] active = {0};
    final Runnable flushDb =
        () -> {
          synchronized (dbLock) {
            if (dbWrites.isEmpty()) return;
            SQLiteDatabase database = getWritableDatabase();
            database.beginTransactionNonExclusive();
            try {
              for (Runnable r : dbWrites) r.run();
              database.setTransactionSuccessful();
            } finally {
              database.endTransaction();
              dbWrites.clear();
            }
          }
        };
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(workers);
    try {
      for (int w = 0; w < workers; w++) {
        pool.execute(
            () -> {
              while (true) {
                if (isScanCancelled(cancelled)) return;
                DownloadService.waitIfDownloadActive();
                if (isScanCancelled(cancelled)) return;
                long id;
                synchronized (queueLock) {
                  while (queue.isEmpty() && active[0] > 0 && !isScanCancelled(cancelled)) {
                    try {
                      queueLock.wait(250L);
                    } catch (InterruptedException e) {
                      return;
                    }
                  }
                  if (isScanCancelled(cancelled) || queue.isEmpty()) return;
                  id = queue.remove();
                  active[0]++;
                }
                try {
                  Book b = get(id);
                  if (b == null) continue;
                  // PC 서버 2.0이 사전 생성한 25KB 표지 썸네일이 있으면 1MB 표지 이미지 수신을 건너뛴다.
                  boolean gotPrebuiltCover = false;
                  if (prebuiltCoverByUrl != null
                      && !fastRootUrl.isEmpty()
                      && b.cover.isEmpty()) {
                    String preName = prebuiltCoverByUrl.get(b.url);
                    if (preName != null && !preName.isEmpty()) {
                      byte[] jpg = WebDav.fetchPrebuiltCover(fastRootUrl, fastAuth, preName);
                      if (jpg != null) {
                        try {
                          writeCoverRaw(id, jpg);
                          gotPrebuiltCover = true;
                        } catch (IOException ignored) {
                        }
                      }
                    }
                  }
                  if (gotPrebuiltCover && b.pages > 0 && b.error.isEmpty()) {
                    // 쪽수·지문은 이미 알고 있고 표지만 비어 있던 경우 ZIP 자체를 열지 않고 즉시 종료한다.
                  } else {
                    try (Archive a = openForScan(b)) {
                      if (!gotPrebuiltCover) {
                        int index = 0;
                        for (int i = 0; i < a.pages.size(); i++)
                          if (a.name(i).equals(b.cover)) {
                            index = i;
                            break;
                          }
                        Bitmap image = a.decodeCover(index, 320, 480);
                        writeCover(id, image);
                        image.recycle();
                      }
                      int pageCount = a.pages.size();
                      String fp = a.fingerprint();
                      Archive.ComicInfo ci = a.comicInfo;
                      boolean shouldFlush;
                      synchronized (dbLock) {
                        dbWrites.add(
                            () -> {
                              exec(
                                  "UPDATE books SET pages=?,page=min(page,?),done=CASE WHEN done=1 AND ?>pages THEN 0 ELSE done END,fingerprint=?,error='',bundle=0 WHERE id=?",
                                  pageCount,
                                  pageCount - 1,
                                  pageCount,
                                  fp,
                                  id);
                              applyComicInfo(b, ci);
                            });
                        shouldFlush = dbWrites.size() >= 16;
                      }
                      if (shouldFlush) flushDb.run();
                    } catch (Archive.Bundle bundle) {
                      flushDb.run();
                      ArrayList<Long> added = new ArrayList<>();
                      synchronized (dbLock) {
                        exec("UPDATE books SET bundle=1,pages=0,error='' WHERE id=?", id);
                        expandBundle(b, bundle.volumes, token, added);
                        pending.addAll(added);
                      }
                      if (!added.isEmpty()) {
                        synchronized (queueLock) {
                          queue.addAll(added);
                          total[0] += added.size();
                          queueLock.notifyAll();
                        }
                      }
                    } catch (Exception e) {
                      WebDav.forgetDirect(b.url);
                      if (!lastRound) {
                        failed.add(id);
                        continue;
                      }
                      String errMsg = reason(e);
                      boolean shouldFlush;
                      synchronized (dbLock) {
                        dbWrites.add(() -> exec("UPDATE books SET error=? WHERE id=?", errMsg, id));
                        shouldFlush = dbWrites.size() >= 16;
                      }
                      if (shouldFlush) flushDb.run();
                    }
                  }
                  int finished, curTotal;
                  synchronized (queueLock) {
                    finished = ++done[0];
                    curTotal = total[0];
                  }
                  notice.progress(finished, curTotal);
                  if (finished % 20 == 0) {
                    flushDb.run();
                    notice.changed();
                  }
                } finally {
                  synchronized (queueLock) {
                    active[0]--;
                    queueLock.notifyAll();
                  }
                }
              }
            });
      }
      pool.shutdown();
      pool.awaitTermination(30, java.util.concurrent.TimeUnit.MINUTES);
      flushDb.run();
    } catch (InterruptedException ignored) {
      Thread.currentThread().interrupt();
    } finally {
      flushDb.run();
      pool.shutdownNow();
    }
    if (!failed.isEmpty()) notice.changed();
    return new ArrayList<>(failed);
  }

  void scan(long source, Notice notice) throws Exception {
    scan(source, notice, null);
  }

  void scan(long source, Notice notice, java.util.concurrent.atomic.AtomicBoolean cancelled)
      throws Exception {
    List<String> srcUrls = strings("SELECT url FROM sources WHERE id=?", "" + source);
    if (srcUrls.isEmpty() || isScanCancelled(cancelled)) return;
    String url = srcUrls.get(0);
    long token = System.currentTimeMillis();
    Set<String> preExistingGroups =
        new HashSet<>(strings("SELECT DISTINCT grp FROM books WHERE missing=0 AND bundle=0"));
    ArrayList<Long> pending = new ArrayList<>();
    if (ctx.getSharedPreferences("options", 0).getInt("rules-" + source, 0) < 4)
      // 페이지 정렬 규칙이 바뀌어 첫 장(표지)이 달라질 수 있으므로 표지 썸네일을 한 번 다시 만든다.
      for (String id : strings("SELECT id FROM books WHERE source=?", "" + source))
        coverFile(Long.parseLong(id)).delete();
    Set<Long> coverIds = existingCoverIds();
    IndexBatch batch = new IndexBatch(source, token, pending, coverIds);
    boolean isWebDav = WebDav.isUrl(url);
    boolean isPikPak = isWebDav && WebDav.isPikPak(url);
    Map<String, String> prebuiltCoverByUrl = null;
    String fastAuth = "";
    boolean fastNotModified = false;
    if (isWebDav) {
      fastAuth = httpAuth(source);
      boolean usedFastIndex = false;
      if (!isPikPak && WebDav.isFastIndexEnabled(ctx)) {
        SharedPreferences opt = ctx.getSharedPreferences("options", 0);
        String etagKey = "fastIndexEtag-" + source;
        String prevEtag = opt.getString(etagKey, "");
        WebDav.FastIndexResult fast = WebDav.fetchFastIndex(url, fastAuth, prevEtag);
        if (fast != null) {
          usedFastIndex = true;
          if (fast.notModified) {
            fastNotModified = true;
            // 미변경(304)이면 기존 책 중 표지·색인이 누락된 항목만 검사한다.
            try (Cursor c =
                getReadableDatabase()
                    .rawQuery(
                        "SELECT id,pages,error FROM books WHERE source=? AND missing=0 AND bundle=0",
                        new String[] {"" + source})) {
              while (c.moveToNext()) {
                long bid = c.getLong(0);
                if (c.getInt(1) == 0
                    || !c.getString(2).isEmpty()
                    || !coverIds.contains(bid)) pending.add(bid);
              }
            }
          } else {
            prebuiltCoverByUrl = new HashMap<>(fast.items.size() * 2);
            for (WebDav.FastIndexItem item : fast.items) {
              if (isScanCancelled(cancelled)) return;
              String rel = item.relPath.replace('\\', '/');
              int slash = rel.lastIndexOf('/');
              String fname = slash >= 0 ? rel.substring(slash + 1) : rel;
              String parentRel = slash >= 0 ? rel.substring(0, slash + 1) : "";
              String fileUrl = WebDav.buildChildUrl(url, rel);
              String parentUrl =
                  parentRel.isEmpty() ? url : WebDav.buildChildUrl(url, parentRel);
              if (!item.cover.isEmpty()) prebuiltCoverByUrl.put(fileUrl, item.cover);
              batch.add(fileUrl, fname, parentUrl, item.size, item.mtime);
            }
            if (!fast.etag.isEmpty()) opt.edit().putString(etagKey, fast.etag).apply();
          }
        }
      }
      if (!usedFastIndex) {
        scanWebDavTree(url, fastAuth, batch, isPikPak, cancelled);
      }
    } else if (url.startsWith("smb://")) {
      CIFSContext smb = session(source);
      ArrayDeque<String> dirs = new ArrayDeque<>();
      dirs.add(url);
      HashSet<String> visited = new HashSet<>();
      while (!dirs.isEmpty() && !isScanCancelled(cancelled)) {
        String parent = dirs.remove();
        if (!visited.add(parent)) continue;
        try (SmbFile dir = new SmbFile(parent, smb)) {
          for (SmbFile f : dir.listFiles())
            try (SmbFile child = f) {
              if (isScanCancelled(cancelled)) break;
              if (child.isDirectory()) {
                if ((child.getAttributes() & 0x400) == 0) dirs.add(child.getCanonicalPath());
              } else
                batch.add(
                    child.getCanonicalPath(),
                    child.getName(),
                    parent,
                    child.length(),
                    child.lastModified());
            }
        }
      }
    } else {
      Uri uri = Uri.parse(url);
      String[] fields = {"document_id", "_display_name", "mime_type", "_size", "last_modified"};
      boolean tree = DocumentsContract.isTreeUri(uri);
      ArrayDeque<String> dirs = new ArrayDeque<>();
      dirs.add(tree ? DocumentsContract.getTreeDocumentId(uri) : "single");
      HashSet<String> visited = new HashSet<>();
      while (!dirs.isEmpty() && !isScanCancelled(cancelled)) {
        String parent = dirs.remove();
        if (!visited.add(parent)) continue;
        Uri listing = tree ? DocumentsContract.buildChildDocumentsUriUsingTree(uri, parent) : uri;
        try (Cursor c = ctx.getContentResolver().query(listing, fields, null, null, null)) {
          if (c == null) throw new IOException("폴더 목록을 읽을 수 없습니다.");
          if (c.getExtras().containsKey(DocumentsContract.EXTRA_ERROR))
            throw new IOException("저장소에서 목록을 읽지 못했습니다.");
          if (c.getExtras().getBoolean(DocumentsContract.EXTRA_LOADING))
            throw new IOException("파일 공급자가 목록을 준비하고 있습니다. 다시 갱신하세요.");
          while (c.moveToNext() && !isScanCancelled(cancelled)) {
            if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) {
              dirs.add(c.getString(0));
              continue;
            }
            Uri file =
                tree ? DocumentsContract.buildDocumentUriUsingTree(uri, c.getString(0)) : uri;
            batch.add(
                file.toString(),
                c.getString(1),
                tree ? parent : "single",
                c.getLong(3),
                c.getLong(4));
          }
        }
      }
    }
    if (isScanCancelled(cancelled)) return;
    batch.flush();
    if (!fastNotModified) {
      exec("UPDATE books SET missing=1 WHERE source=? AND seen<>?", source, token);
    }
    assignCustomOrderToNewGroups(preExistingGroups);
    applyDefaultCoversToNewGroups(preExistingGroups, new Random());
    notice.changed();
    SharedPreferences rules = ctx.getSharedPreferences("options", 0);
    String rulesKey = "rules-" + source;
    if (rules.getInt(rulesKey, 0) < RULES) recheckBundles(source, token, pending);
    if (isScanCancelled(cancelled)) return;
    if (isWebDav && !pending.isEmpty()) {
      indexPendingWebDav(
          token, pending, notice, isPikPak, cancelled, url, fastAuth, prebuiltCoverByUrl);
    } else if (!url.startsWith("smb://") && pending.size() > 1) {
      indexPendingLocal(token, pending, notice, cancelled);
    } else {
      int n = 0;
      for (int k = 0; k < pending.size() && !isScanCancelled(cancelled); k++) {
        if (isWebDav) DownloadService.waitIfDownloadActive();
        if (isScanCancelled(cancelled)) break;
        long id = pending.get(k);
        Book b = get(id);
        try (Archive a = isWebDav ? openForScan(b) : open(b)) {
          int index = 0;
          for (int i = 0; i < a.pages.size(); i++)
            if (a.name(i).equals(b.cover)) {
              index = i;
              break;
            }
          Bitmap image = a.decodeCover(index, 320, 480);
          writeCover(id, image);
          image.recycle();
          int pageCount = a.pages.size();
          exec(
              "UPDATE books SET pages=?,page=min(page,?),done=CASE WHEN done=1 AND ?>pages THEN 0 ELSE done END,fingerprint=?,error='',bundle=0 WHERE id=?",
              pageCount,
              pageCount - 1,
              pageCount,
              a.fingerprint(),
              id);
          applyComicInfo(b, a);
        } catch (Archive.Bundle bundle) {
          exec("UPDATE books SET bundle=1,pages=0,error='' WHERE id=?", id);
          expandBundle(b, bundle.volumes, token, pending);
        } catch (Exception e) {
          exec("UPDATE books SET error=? WHERE id=?", reason(e), id);
        }
        notice.progress(k + 1, pending.size());
        if (++n % 8 == 0) notice.changed();
      }
    }
    if (isScanCancelled(cancelled)) return;
    reconcileMoved(source, pending);
    assignCustomOrderToNewGroups(preExistingGroups);
    applyDefaultCoversToNewGroups(preExistingGroups, new Random());
    if (isWebDav) purgeMissingRemoteCaches(source);
    rules.edit().putInt(rulesKey, RULES).apply();
    notice.changed();
  }

  static final String PREF_DEFAULT_COVER_MODE = "defaultCoverMode";
  static final int COVER_FIRST = 0;
  static final int COVER_LATEST = 1;
  static final int COVER_RANDOM = 2;

  static int defaultCoverMode(Context ctx) {
    int mode = ctx.getSharedPreferences("options", 0).getInt(PREF_DEFAULT_COVER_MODE, COVER_FIRST);
    return Math.max(COVER_FIRST, Math.min(COVER_RANDOM, mode));
  }

  /** 정렬된 시리즈 권 목록에서 지정 방식(첫 권·최신 권·랜덤)에 맞는 대표 표지 권을 고른다. */
  static Book pickCoverBook(List<Book> sortedGroup, int mode, Random rng, long avoidId) {
    if (sortedGroup == null || sortedGroup.isEmpty()) return null;
    if (mode == COVER_LATEST) return sortedGroup.get(sortedGroup.size() - 1);
    if (mode == COVER_RANDOM) {
      if (sortedGroup.size() == 1) return sortedGroup.get(0);
      List<Book> candidates = new ArrayList<>(sortedGroup.size());
      for (Book b : sortedGroup) if (b.id != avoidId) candidates.add(b);
      if (candidates.isEmpty()) candidates = sortedGroup;
      return candidates.get((rng != null ? rng : new Random()).nextInt(candidates.size()));
    }
    return sortedGroup.get(0);
  }

  /** 스캔 중 새로 등록된 시리즈 그룹에 현재 설정된 기본 표지 규칙을 적용한다. */
  int applyDefaultCoversToNewGroups(Set<String> preExistingGroups, Random rng) {
    int mode = defaultCoverMode(ctx);
    Map<String, List<Book>> byGroup = new LinkedHashMap<>();
    for (Book b : books()) {
      if (preExistingGroups != null && preExistingGroups.contains(b.grp)) continue;
      byGroup.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
    }
    if (byGroup.isEmpty()) return 0;
    SQLiteDatabase database = getWritableDatabase();
    int updated = 0;
    database.beginTransactionNonExclusive();
    try {
      for (Map.Entry<String, List<Book>> e : byGroup.entrySet()) {
        List<Book> list = e.getValue();
        boolean hasRep = false;
        for (Book b : list) {
          if (b.rep) {
            hasRep = true;
            break;
          }
        }
        if (hasRep) continue;
        Order.sortBooks(list);
        Book chosen = pickCoverBook(list, mode, rng, -1L);
        if (chosen != null) {
          database.execSQL("UPDATE books SET rep=(id=?) WHERE grp=?", new Object[] {chosen.id, e.getKey()});
          updated++;
        }
      }
      database.setTransactionSuccessful();
    } finally {
      database.endTransaction();
    }
    return updated;
  }

  /** 현재 서재(최상단)의 모든 작품 대표 표지를 지정 방식(첫 권·최신 권·랜덤)으로 일괄 변경한다. */
  Set<Long> applyAllSeriesCovers(int mode, Random rng) {
    Map<String, List<Book>> byGroup = new LinkedHashMap<>();
    for (Book b : books()) {
      byGroup.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
    }
    Set<Long> chosenIds = new LinkedHashSet<>();
    if (byGroup.isEmpty()) return chosenIds;
    SQLiteDatabase database = getWritableDatabase();
    database.beginTransactionNonExclusive();
    try {
      database.execSQL("UPDATE books SET rep=0 WHERE missing=0 AND bundle=0");
      for (List<Book> list : byGroup.values()) {
        Order.sortBooks(list);
        long currentRepId = list.get(0).id;
        for (Book b : list) {
          if (b.rep) {
            currentRepId = b.id;
            break;
          }
        }
        Book chosen = pickCoverBook(list, mode, rng, mode == COVER_RANDOM ? currentRepId : -1L);
        if (chosen != null) {
          database.execSQL("UPDATE books SET rep=1 WHERE id=?", new Object[] {chosen.id});
          chosenIds.add(chosen.id);
        }
      }
      database.setTransactionSuccessful();
    } finally {
      database.endTransaction();
    }
    return chosenIds;
  }

  /**
   * 성공적으로 새로고침된 원격 소스에서 사라졌거나 다른 파일로 대체(missing=1)된 항목의
   * 오래된 원격 보관함 파일(.zip/.part/.pieces)과 임시 캐시를 자동 삭제한다.
   */
  private void purgeMissingRemoteCaches(long source) {
    Set<String> activeNames = new HashSet<>();
    for (String u : strings("SELECT url FROM books WHERE source=? AND missing=0", "" + source)) {
      if (WebDav.isUrl(u)) activeNames.add(RemoteBooks.fileName(u));
    }
    for (String u : strings("SELECT url FROM books WHERE source=? AND missing=1", "" + source)) {
      if (!WebDav.isUrl(u)) continue;
      String fn = RemoteBooks.fileName(u);
      if (!activeNames.contains(fn)) {
        RemoteBooks.delete(ctx, fn);
        WebDav.Cache.invalidate(ctx, u);
      }
    }
  }

  /** 인식 규칙이 바뀐 뒤 한 번, 이미 열리던 책 중 권 ZIP 묶음인 것을 찾아 권별로 나눈다. */
  static final int RULES = 5;
  /** 로컬 DB 제목·시리즈 재정리 버전(저장소 재접속 없이 백그라운드 1회 실행). */
  static final int RENORM_VERSION = 11;

  final java.util.concurrent.ConcurrentHashMap<Long, Integer> coverVersions =
      new java.util.concurrent.ConcurrentHashMap<>();

  int coverVersion(long id) {
    Integer v = coverVersions.get(id);
    return v == null ? 0 : v;
  }

  void bumpCoverVersion(long id) {
    coverVersions.merge(id, 1, Integer::sum);
  }

  int groupRating(String group) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery("SELECT coalesce(max(rating),0) FROM books WHERE grp=?", new String[] {group})) {
      return c.moveToFirst() ? c.getInt(0) : 0;
    }
  }

  int groupCustomOrder(String group) {
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT coalesce(max(customOrder),0) FROM books WHERE grp=?",
                new String[] {group})) {
      return c.moveToFirst() ? c.getInt(0) : 0;
    }
  }

  void saveCustomOrders(Map<String, Integer> orders) {
    if (orders == null || orders.isEmpty()) return;
    SQLiteDatabase database = getWritableDatabase();
    database.beginTransactionNonExclusive();
    try {
      SQLiteStatement stmt = database.compileStatement("UPDATE books SET customOrder=? WHERE grp=?");
      try {
        for (Map.Entry<String, Integer> e : orders.entrySet()) {
          stmt.bindLong(1, e.getValue());
          stmt.bindString(2, e.getKey());
          stmt.executeUpdateDelete();
        }
      } finally {
        stmt.close();
      }
      database.setTransactionSuccessful();
    } finally {
      database.endTransaction();
    }
  }

  /**
   * 사용자 정의 정렬을 사용 중이거나 이미 사용자 정의 순서를 저장해 둔 상태에서
   * 새로 들어온 작품 그룹에 메인 서랍 맨 뒤 순번을 차례대로 부여한다.
   * 기존 작품 중 아직 순번이 0인 항목이 있으면 현재 표시 순서 그대로 먼저 순번을 확정해
   * 기존 배치가 흔들리지 않게 한 뒤 새 작품을 그 뒤에 붙인다.
   */
  int assignCustomOrderToNewGroups(Set<String> preExistingGroups) {
    SharedPreferences prefs = ctx.getSharedPreferences("options", 0);
    boolean customSort = prefs.getInt("sort", Main.SORT_TITLE) == Main.SORT_CUSTOM;
    boolean customDesc = customSort && prefs.getBoolean("sortDesc", false);
    boolean hideTags = prefs.getBoolean("hideVolumeTags", true);
    Map<String, List<Book>> byGroup = new LinkedHashMap<>();
    for (Book b : books()) {
      byGroup.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
    }
    if (byGroup.isEmpty()) return 0;

    int maxOrder = 0;
    try (Cursor c =
        getReadableDatabase().rawQuery("SELECT coalesce(max(customOrder),0) FROM books", null)) {
      if (c.moveToFirst()) maxOrder = c.getInt(0);
    }
    if (!customSort && maxOrder <= 0) return 0;

    List<String> existingUnordered = new ArrayList<>();
    List<String> added = new ArrayList<>();
    Map<String, String> titles = new HashMap<>(byGroup.size() * 2);
    for (Map.Entry<String, List<Book>> e : byGroup.entrySet()) {
      String grp = e.getKey();
      List<Book> list = e.getValue();
      int grpOrder = 0;
      for (Book b : list) {
        if (b.customOrder > grpOrder) grpOrder = b.customOrder;
      }
      if (grpOrder > 0) continue;
      titles.put(grp, Order.bestSeriesTitle(list, hideTags));
      if (preExistingGroups != null && preExistingGroups.contains(grp)) {
        existingUnordered.add(grp);
      } else {
        added.add(grp);
      }
    }
    if (added.isEmpty()) return 0;

    Comparator<String> byTitle =
        (a, b) -> {
          int d = Order.natural(titles.getOrDefault(a, ""), titles.getOrDefault(b, ""));
          return d != 0 ? d : a.compareTo(b);
        };
    existingUnordered.sort(byTitle);
    added.sort(byTitle);

    SQLiteDatabase database = getWritableDatabase();
    database.beginTransactionNonExclusive();
    try {
      SQLiteStatement updateGrp =
          database.compileStatement("UPDATE books SET customOrder=? WHERE grp=?");
      try {
        for (String grp : existingUnordered) {
          int slot = ++maxOrder;
          updateGrp.bindLong(1, slot);
          updateGrp.bindString(2, grp);
          updateGrp.executeUpdateDelete();
        }
        if (customDesc) {
          int shift = added.size();
          database.execSQL(
              "UPDATE books SET customOrder=customOrder+? WHERE customOrder>0",
              new Object[] {shift});
          for (int i = 0; i < shift; i++) {
            updateGrp.bindLong(1, shift - i);
            updateGrp.bindString(2, added.get(i));
            updateGrp.executeUpdateDelete();
          }
        } else {
          for (String grp : added) {
            int slot = ++maxOrder;
            updateGrp.bindLong(1, slot);
            updateGrp.bindString(2, grp);
            updateGrp.executeUpdateDelete();
          }
        }
      } finally {
        updateGrp.close();
      }
      database.setTransactionSuccessful();
    } finally {
      database.endTransaction();
    }
    return added.size();
  }

  void applyComicInfo(Book b, Archive a) {
    applyComicInfo(b, a != null ? a.comicInfo : null);
  }

  void applyComicInfo(Book b, Archive.ComicInfo info) {
    String cs = info != null ? info.series : "";
    String cn = info != null ? info.number : "";
    String wr = info != null ? info.writer : "";
    String gn = info != null ? info.genre : "";
    String sm = info != null ? info.summary : "";
    String pb = info != null ? info.publisher : "";
    String yr = info != null ? info.year : "";
    String mg = info != null ? info.manga : "";
    exec(
        "UPDATE books SET comicSeries=?,comicNumber=?,writer=?,genre=?,summary=?,publisher=?,year=?,manga=? WHERE id=?",
        cs,
        cn,
        wr,
        gn,
        sm,
        pb,
        yr,
        mg,
        b.id);
    if (!cs.isEmpty() && !b.manualGroup) {
      String cleanSeries = Order.cleanComicSeries(cs);
      if (cleanSeries.isEmpty()) cleanSeries = cs;
      String key = Order.seriesKey(cleanSeries);
      if (!key.isEmpty() && !Order.genericKey(key)) {
        String newGroup = "series:" + key;
        if (!newGroup.equals(b.grp) || !cleanSeries.equals(b.series)) {
          copySeriesOptions(b.grp, newGroup);
          int rating = Math.max(b.rating, groupRating(newGroup));
          int customOrder = groupCustomOrder(newGroup);
          if (customOrder == 0) customOrder = b.customOrder;
          exec(
              "UPDATE books SET grp=?,series=?,rating=?,customOrder=? WHERE id=?",
              newGroup,
              cleanSeries,
              rating,
              customOrder,
              b.id);
        }
      }
    }
  }

  static String parentFromUrl(String url) {
    if (url == null || url.isEmpty()) return "";
    int nested = url.indexOf(Archive.NESTED);
    if (nested >= 0) {
      String outer = Order.percentDecode(url.substring(0, nested)).replace('\\', '/');
      int slash = outer.lastIndexOf('/');
      String outerName = slash >= 0 ? outer.substring(slash + 1) : outer;
      String outerSeries = Order.series(outerName);
      if (!outerSeries.isEmpty()) return bundleParent(outerSeries);
      return slash > 0 ? outer.substring(0, slash) : "";
    }
    String decoded = Order.percentDecode(url).replace('\\', '/');
    int slash = decoded.lastIndexOf('/');
    return slash > 0 ? decoded.substring(0, slash) : "";
  }

  /** 업데이트 직후 저장소 연결 없이도 기존 자동 분류 책들의 작품명·그룹을 최신 규칙으로 빠르게 재정리한다. */
  boolean renormalizeBooks() {
    SQLiteDatabase database = getWritableDatabase();
    Map<String, Integer> ratings = new HashMap<>();
    Map<String, Integer> customOrders = new HashMap<>();
    try (Cursor c =
        database.rawQuery(
            "SELECT grp, coalesce(max(rating),0), coalesce(max(customOrder),0) FROM books GROUP BY grp",
            null)) {
      while (c.moveToNext()) {
        String g = c.getString(0);
        if (g != null) {
          ratings.put(g, c.getInt(1));
          customOrders.put(g, c.getInt(2));
        }
      }
    }
    boolean changed = false;
    database.beginTransactionNonExclusive();
    try {
      for (Book b : books()) {
        if (b.manualGroup) continue;
        String targetSeries;
        String targetGroup;
        if (!b.comicSeries.isEmpty()) {
          targetSeries = Order.cleanComicSeries(b.comicSeries);
          if (targetSeries.isEmpty()) targetSeries = b.comicSeries;
          String key = Order.seriesKey(targetSeries);
          targetGroup = !key.isEmpty() && !Order.genericKey(key) ? "series:" + key : b.grp;
        } else {
          Order.Volume v = Order.volume(b.title + ".zip");
          if (!v.title.isEmpty()) {
            targetSeries = v.title;
            String key = Order.seriesKey(targetSeries);
            boolean named = v.number >= 0 || !Order.genericKey(key);
            if (!named) continue;
            targetGroup = "series:" + key;
          } else {
            Order.Volume sv = Order.volume(b.series + ".zip");
            String cleaned =
                !sv.title.isEmpty() && !Order.isGarbageOrVariantFolder(sv.title)
                    ? Order.cleanComicSeries(sv.title)
                    : "";
            if (cleaned.isEmpty()) {
              String fromUrl = Order.resolveFolderSeries(parentFromUrl(b.url));
              if (!fromUrl.isEmpty() && !Order.isGarbageOrVariantFolder(fromUrl)) {
                cleaned = fromUrl;
              }
            }
            if (cleaned.isEmpty()) cleaned = Order.cleanComicSeries(b.series);
            if (cleaned.isEmpty()) continue;
            targetSeries = cleaned;
            String key = Order.seriesKey(cleaned);
            targetGroup =
                !key.isEmpty()
                        && !Order.genericKey(key)
                        && !Order.isGarbageOrVariantFolder(cleaned)
                    ? "series:" + key
                    : b.grp;
          }
        }
        if (!targetGroup.equals(b.grp) || !targetSeries.equals(b.series)) {
          copySeriesOptions(b.grp, targetGroup);
          int rating = Math.max(b.rating, ratings.getOrDefault(targetGroup, 0));
          ratings.put(targetGroup, rating);
          int existingOrder = customOrders.getOrDefault(targetGroup, 0);
          int order =
              !targetGroup.equals(b.grp) && existingOrder > 0 ? existingOrder : b.customOrder;
          if (existingOrder == 0 && order > 0) customOrders.put(targetGroup, order);
          exec(
              "UPDATE books SET grp=?,series=?,rating=?,customOrder=? WHERE id=?",
              targetGroup,
              targetSeries,
              rating,
              order,
              b.id);
          changed = true;
        }
      }
      database.setTransactionSuccessful();
    } finally {
      database.endTransaction();
    }
    return changed;
  }

  void recheckBundles(long source, long token, List<Long> pending) {
    Set<Long> queued = new HashSet<>(pending);
    List<String> ids =
        strings(
            "SELECT id FROM books WHERE source=? AND missing=0 AND bundle=0 AND pages>0 AND"
                + " instr(url,char(10))=0",
            "" + source);
    for (String s : ids) {
      long id = Long.parseLong(s);
      if (queued.contains(id)) continue;
      Book b = get(id);
      try (Archive a = openForScan(b)) {
        applyComicInfo(b, a);
      } catch (Archive.Bundle bundle) {
        exec("UPDATE books SET bundle=1,pages=0,error='' WHERE id=?", id);
        expandBundle(b, bundle.volumes, token, pending);
      } catch (Exception ignored) {
      }
    }
  }

  /** 묶음 ZIP 안의 권 ZIP마다 책을 등록한다. 권 번호만 있는 이름은 바깥 파일 이름을 작품명으로 쓴다. */
  void expandBundle(Book outer, List<org.apache.commons.compress.archivers.zip.ZipArchiveEntry> volumes,
      long token, List<Long> pending) {
    String parent = bundleParent(Order.series(outer.title + ".zip"));
    SQLiteDatabase database = getWritableDatabase();
    database.beginTransactionNonExclusive();
    try {
      for (org.apache.commons.compress.archivers.zip.ZipArchiveEntry e : volumes) {
        String path = e.getName();
        String bare = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        String name = bare.substring(bare.lastIndexOf('/') + 1);
        if (path.endsWith("/")) name += ".zip"; // 권 폴더도 같은 이름 규칙으로 읽는다.
        record(outer.source, Archive.nested(outer.url, path), name, parent, e.getSize(),
            outer.changed, token, pending);
      }
      database.setTransactionSuccessful();
    } finally {
      database.endTransaction();
    }
  }

  static String bundleParent(String outerTitle) {
    return "bundle/" + outerTitle.replace(':', '：').replace('/', '／');
  }

  void reconcileMoved(long source, List<Long> scanned) {
    if (scanned.isEmpty()) return;
    Set<Long> eligible = new HashSet<>(scanned);
    SQLiteDatabase database = getWritableDatabase();
    String sql =
        "SELECT min(CASE WHEN missing=1 THEN id END),min(CASE WHEN missing=0 THEN id END) FROM"
            + " books WHERE source=? AND fingerprint<>'' GROUP BY fingerprint HAVING count(*)=2 AND"
            + " sum(missing)=1";
    database.beginTransactionNonExclusive();
    try (Cursor pairs = database.rawQuery(sql, new String[] {"" + source})) {
      while (pairs.moveToNext()) {
        long old = pairs.getLong(0), fresh = pairs.getLong(1);
        Book b = get(fresh);
        if (!eligible.contains(fresh)
            || b.opened != 0
            || b.fav
            || b.rep
            || !b.cover.isEmpty()
            || !b.shelf.isEmpty()) continue;
        Book prev = get(old);
        if (prev != null && WebDav.isUrl(prev.url) && WebDav.isUrl(b.url)) {
          RemoteBooks.moveCache(ctx, prev.url, b.url);
        }
        exec("DELETE FROM books WHERE id=?", fresh);
        exec(
            "UPDATE books SET url=?,title=?,size=?,changed=?,missing=0,seen=? WHERE id=?",
            b.url,
            b.title,
            b.size,
            b.changed,
            System.currentTimeMillis(),
            old);
        coverFile(fresh).delete();
      }
      database.setTransactionSuccessful();
    } finally {
      database.endTransaction();
    }
  }

  static String reason(Exception e) {
    String m = e.getMessage();
    if (m == null || m.isEmpty()) return e.getClass().getSimpleName();
    if (m.startsWith("Error reading Zip content from") && e.getCause() != null) {
      String cm = e.getCause().getMessage();
      if (cm != null && !cm.isEmpty()) return "ZIP 파일 구조 오류 (" + cm + ")";
      return "ZIP 파일 구조 오류 (" + e.getCause().getClass().getSimpleName() + ")";
    }
    return m;
  }

  void record(
      long src,
      String url,
      String filename,
      String parent,
      long size,
      long changed,
      long token,
      List<Long> pending) {
    record(src, url, filename, parent, size, changed, token, pending, null);
  }

  void record(
      long src,
      String url,
      String filename,
      String parent,
      long size,
      long changed,
      long token,
      List<Long> pending,
      Set<Long> coverIds) {
    if (filename == null || !Archive.isSupportedComicFile(filename, isExtraFormatsEnabled(ctx)))
      return;
    String title = Order.stem(filename), series = Order.legacySeries(filename);
    if (series.isEmpty()) series = title;
    String group = parent + "\n" + series;
    if (parent.equals("single")) group = "single\n" + series;
    if (title.matches("(?i)^(?:vol\\.?\\s*)?\\d+[권巻]?$") && !parent.equals("single")) {
      String folder = Uri.decode(parent).replaceAll("/+$", "").replaceFirst("^.*[:/]", "");
      if (!folder.isEmpty()) {
        series = folder;
        group = parent + "\n" + series;
      }
    }
    String legacyGroup = group, legacySeries = series;
    Order.Volume volume = Order.volume(filename);
    if (!volume.title.isEmpty()) series = volume.title;
    else if (!parent.equals("single")) {
      String resolved = Order.resolveFolderSeries(parent);
      series =
          resolved.isEmpty()
              ? Uri.decode(parent).replaceAll("/+$", "").replaceFirst("^.*[:/]", "")
              : resolved;
    } else series = title;
    String cleanedSeries = Order.cleanSeriesTitle(series);
    if (!cleanedSeries.isEmpty()) series = cleanedSeries;
    boolean inBundle = url.indexOf(Archive.NESTED) >= 0;
    String key = Order.seriesKey(series);
    // 파일 이름에 작품명이 있거나 무의미 폴더를 건너뛰어 작품 폴더를 찾았으면 같은 이름끼리 묶는다.
    boolean named =
        !volume.title.isEmpty()
            ? volume.number >= 0 || !Order.genericKey(key)
            : (inBundle || (!Order.genericKey(key) && !Order.isGarbageOrVariantFolder(series)));
    group = named ? "series:" + key : parent + "\n" + key;
    try (Cursor c =
        getReadableDatabase()
            .rawQuery(
                "SELECT id,size,changed,pages,error,grp,series,manualGroup,bundle,comicSeries,rating"
                    + " FROM books WHERE url=?",
                new String[] {url})) {
      if (c.moveToFirst()) {
        long id = c.getLong(0);
        if (c.getInt(8) == 1 && c.getLong(1) == size && c.getLong(2) == changed) {
          String prefix = url + Archive.NESTED;
          exec(
              "UPDATE books SET seen=?,missing=0 WHERE source=? AND instr(url,?)=1",
              token,
              src,
              prefix);
          // 묶음이 그대로여도 안쪽 권의 표지가 없거나 오류가 있으면 다시 만든다.
          try (Cursor inner =
              getReadableDatabase()
                  .rawQuery(
                      "SELECT id,pages,error FROM books WHERE source=? AND instr(url,?)=1",
                      new String[] {"" + src, prefix})) {
            while (inner.moveToNext()) {
              long child = inner.getLong(0);
              if (inner.getInt(1) == 0
                  || !inner.getString(2).isEmpty()
                  || !coverFile(child).isFile()) pending.add(child);
            }
          }
          exec("UPDATE books SET title=?,seen=?,missing=0 WHERE id=?", title, token, id);
          return;
        }
        int manual = c.getInt(7);
        String oldGroup = c.getString(5);
        String comicSeries = c.getString(9) == null ? "" : c.getString(9);
        int curRating = c.getInt(10);
        if (manual == -1)
          manual = legacyGroup.equals(oldGroup) && legacySeries.equals(c.getString(6)) ? 0 : 1;
        if (manual == 0 && !comicSeries.isEmpty()) {
          String cs = Order.cleanComicSeries(comicSeries);
          if (!cs.isEmpty()) {
            series = cs;
            String ckey = Order.seriesKey(cs);
            if (!ckey.isEmpty() && !Order.genericKey(ckey)) group = "series:" + ckey;
          }
        }
        if (manual == 0 && (!group.equals(oldGroup) || !series.equals(c.getString(6)))) {
          copySeriesOptions(oldGroup, group);
          int rating = Math.max(curRating, groupRating(group));
          int nextOrder = !group.equals(oldGroup) ? groupCustomOrder(group) : 0;
          if (nextOrder > 0) {
            exec(
                "UPDATE books SET grp=?,series=?,rating=?,customOrder=? WHERE id=?",
                group,
                series,
                rating,
                nextOrder,
                id);
          } else {
            exec("UPDATE books SET grp=?,series=?,rating=? WHERE id=?", group, series, rating, id);
          }
        }
        if (c.getInt(7) == -1) exec("UPDATE books SET manualGroup=? WHERE id=?", manual, id);
        boolean timeChanged =
            c.getLong(2) > 0 && changed > 0 && Math.abs(changed - c.getLong(2)) > 2000L;
        boolean contentChanged = c.getLong(1) != size || timeChanged;
        if (contentChanged && WebDav.isUrl(url)) {
          // 원격 ZIP이 같은 이름으로 교체(페이지 추가 등)되었으면 예전 보관함·스트리밍·직링크 캐시를 무조건 비운다.
          RemoteBooks.delete(ctx, RemoteBooks.fileName(url));
          WebDav.Cache.invalidate(ctx, url);
        }
        boolean hasCover =
            coverIds != null ? coverIds.contains(id) : coverFile(id).isFile();
        if (contentChanged
            || c.getInt(3) == 0
            || !c.getString(4).isEmpty()
            || !hasCover) pending.add(id);
        if (contentChanged) {
          exec(
              "UPDATE books SET title=?,size=?,changed=?,seen=?,missing=0,fingerprint='' WHERE id=?",
              title,
              size,
              changed,
              token,
              id);
        } else {
          exec(
              "UPDATE books SET title=?,size=?,changed=?,seen=?,missing=0 WHERE id=?",
              title,
              size,
              changed,
              token,
              id);
        }
        return;
      }
    }
    ContentValues v = new ContentValues();
    v.put("manualGroup", 0);
    v.put("source", src);
    v.put("url", url);
    v.put("title", title);
    v.put("series", series);
    v.put("grp", group);
    v.put("rating", groupRating(group));
    v.put("customOrder", groupCustomOrder(group));
    v.put("size", size);
    v.put("changed", changed);
    v.put("seen", token);
    pending.add(getWritableDatabase().insertOrThrow("books", null, v));
  }

  void copySeriesOptions(String oldGroup, String group) {
    SharedPreferences prefs = ctx.getSharedPreferences("options", 0);
    for (String prefix : new String[] {"solo-", "rtl-"}) {
      String old =
          prefix
              + Base64.encodeToString(
                  oldGroup.getBytes(java.nio.charset.StandardCharsets.UTF_8), 2);
      String key =
          prefix
              + Base64.encodeToString(group.getBytes(java.nio.charset.StandardCharsets.UTF_8), 2);
      if (prefs.contains(old) && !prefs.contains(key))
        prefs.edit().putBoolean(key, prefs.getBoolean(old, false)).apply();
    }
  }

  File coverFile(long id) {
    return new File(covers, id + ".jpg");
  }

  void writeCoverRaw(long id, byte[] jpegBytes) throws IOException {
    if (jpegBytes == null || jpegBytes.length == 0) return;
    File temp = File.createTempFile("thumb-", null, covers);
    try (FileOutputStream out = new FileOutputStream(temp)) {
      out.write(jpegBytes);
    } catch (IOException e) {
      temp.delete();
      throw e;
    }
    if (!temp.renameTo(coverFile(id))) {
      temp.delete();
      throw new IOException("표지 저장 실패");
    }
    bumpCoverVersion(id);
  }

  void writeCover(long id, Bitmap image) throws IOException {
    int w = Math.min(400, image.getWidth()),
        h = Math.max(1, Math.round(image.getHeight() * w / (float) image.getWidth()));
    if (h > 640) {
      w = Math.max(1, Math.round(w * 640f / h));
      h = 640;
    }
    Bitmap thumb = Bitmap.createScaledBitmap(image, w, h, true);
    File temp = File.createTempFile("thumb-", null, covers);
    try (FileOutputStream out = new FileOutputStream(temp)) {
      if (!thumb.compress(Bitmap.CompressFormat.JPEG, 84, out)) throw new IOException("표지 저장 실패");
    } finally {
      if (thumb != image) thumb.recycle();
    }
    if (!temp.renameTo(coverFile(id))) {
      temp.delete();
      throw new IOException("표지 저장 실패");
    }
    bumpCoverVersion(id);
  }
}
