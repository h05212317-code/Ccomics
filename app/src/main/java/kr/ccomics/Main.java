package kr.ccomics;

import android.animation.*;
import android.app.*;
import android.content.*;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.text.*;
import android.text.style.ForegroundColorSpan;
import android.util.LruCache;
import android.view.*;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.*;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

public final class Main extends Activity {
  static final int THUMB_MIN_DP = 76, THUMB_MAX_DP = 220, THUMB_DEFAULT_DP = 133;
  static final int SORT_TITLE = 0, SORT_RECENT = 1, SORT_ADDED = 2, SORT_CUSTOM = 3;
  static final int REMOTE_NONE = 0, REMOTE_CLOUD = 1, REMOTE_CACHED = 2;
  static final int SETTINGS_NONE = 0,
      SETTINGS_LIBRARY = 1,
      SETTINGS_REMOTE = 2,
      SETTINGS_READER = 3,
      SETTINGS_BOOK_MANAGE = 4,
      SETTINGS_VOLUME_PICKER = 5;
  static final String[] SORT_NAMES = {"제목순", "최근 읽은순", "최근 추가순", "사용자 정의"};
  AppUpdates updates;
  Library db;
  SharedPreferences prefs;
  final ExecutorService worker = Executors.newSingleThreadExecutor(),
      readerIO = Executors.newCachedThreadPool(),
      thumbs =
          new ThreadPoolExecutor(
              4,
              4,
              20L,
              TimeUnit.SECONDS,
              new LinkedBlockingDeque<Runnable>() {
                @Override
                public boolean offer(Runnable r) {
                  return offerFirst(r);
                }
              });
  final LruCache<String, Bitmap> coverCache =
      new LruCache<String, Bitmap>(
          Math.min(48 << 20, Math.max(16 << 20, (int) (Runtime.getRuntime().maxMemory() / 8)))) {
        protected int sizeOf(String k, Bitmap b) {
          return b.getAllocationByteCount();
        }
      };
  final Handler handler = new Handler(Looper.getMainLooper());
  FrameLayout frame;
  LinearLayout root;
  TextView scanBanner;
  View downloadPopupScrim;
  TextView downloadPopupSummary, downloadPopupTotalSpeed, downloadPopupCancelAll;
  LinearLayout downloadPopupList;
  boolean downloadPopupOpen;
  final Map<String, DownloadRowHolder> downloadRowHolders = new HashMap<>();
  List<String> downloadPopupOrder = Collections.emptyList();
  LinearLayout readerStatusBar;
  /** 다음·이전 권으로 넘어간 직후 상단에 잠깐 띄우는 안내(예: "다음 권 · 3권"). */
  View volumeHint;
  long volumeHintBookId;
  String volumeHintLabel = "";
  static final int[] VOLUME_HINT_CHOICES_MS = {800, 1200, 1800, 2500};
  static final int VOLUME_HINT_DEFAULT_MS = 1200;

  static int volumeHintMs(SharedPreferences prefs) {
    int v = prefs.getInt("volumeHintMs", VOLUME_HINT_DEFAULT_MS);
    for (int c : VOLUME_HINT_CHOICES_MS) if (c == v) return v;
    return VOLUME_HINT_DEFAULT_MS;
  }
  TextView readerStatusText;
  GridView grid;
  List<CoverItem> gridCovers;
  BaseAdapter gridAdapter;
  boolean gridVolumes;
  ListView shelfList;
  StarSectionAdapter sectionAdapter;
  Drawable cloudIconProto, cachedCloudIconProto;
  int cloudIconThemeHash;
  final Set<Long> retriedCorruptBooks = ConcurrentHashMap.newKeySet();
  boolean openingReady;
  Reader reader;
  View overlay, topBar;
  View readerTitleSlot;
  TextView readerTitleText;
  FrameLayout readerInlineInfoHost, readerStackedInfoHost;
  View readerInfoCard;
  LinearLayout readerInfoSplit, readerInfoSingle;
  View readerInfoDivider;
  View readerInfoLeftLine1, readerInfoRightLine1;
  TextView readerInfoLeftBadge, readerInfoLeftName, readerInfoLeftMeta, readerInfoLeftEmpty;
  TextView readerInfoRightBadge, readerInfoRightName, readerInfoRightMeta, readerInfoRightEmpty;
  TextView readerInfoSingleBadge, readerInfoSingleName, readerInfoSingleMeta;
  boolean readerInfoSplitMode;
  static final String PREF_READER_IMAGE_INFO = "readerImageInfo";
  static final int READER_INFO_INLINE_MIN_DP = 560;
  TextView indicator;
  SeekBar seek;
  List<Library.Book> books = new ArrayList<>();
  Map<String, List<Library.Book>> groups = new LinkedHashMap<>();
  Map<String, SeriesEntry> entries = new LinkedHashMap<>();
  boolean entriesHideTags = true;
  boolean entriesCloudAny = true;

  boolean cloudFillOnAny() {
    return prefs == null || prefs.getBoolean("cloudFillOnAny", true);
  }
  final SpannableString[] starSpans = new SpannableString[6];
  boolean starSpansDark;
  boolean starSpansReady;
  Runnable pendingThumbResize;
  ShelfDragController dragController;
  TouchZoneOverlay touchZoneOverlay;
  SettingsUi settingsUi;
  View settingsOverlay;
  int settingsPage = SETTINGS_NONE;
  boolean settingsDirty;
  Library.Book manageTargetBook;
  boolean manageInDetail;
  static final int REQUEST_BACKUP_EXPORT = 43,
      REQUEST_BACKUP_IMPORT = 44,
      REQUEST_REGRANT_LOCAL = 45;
  long regrantSourceId;
  final Set<Long> autoPrefetchedIds = new HashSet<>();
  boolean silentPrefetchSession;
  String selected = "", shelf = "", query = "", scanMessage = "";
  int filter, gridIndex, gridOffset, volumeIndex, volumeOffset;
  volatile int requestId;
  volatile int downloadCancelEpoch;
  volatile int activeDownloadSession;
  boolean busy, loadingBook, dark, readerImmersive, arrangeMode, resumeDismissed, floatingResumeVisible;
  int bg, ink, muted, surface, accent;

  static final class SeriesEntry {
    final String grp;
    final List<Library.Book> books;
    final Library.Book rep;
    final String displayTitle;
    final String displayTitleLower;
    final String searchBlob;
    final String subtitleWithStar;
    final String subtitleNoStar;
    final int rating;
    int customOrder;
    final long maxOpened;
    final long maxId;
    final boolean hasFav, hasReading, hasDone, isUnread;
    final int remoteState;
    final Set<String> shelves;

    SeriesEntry(
        String grp,
        List<Library.Book> books,
        boolean hideTags,
        Set<String> downloaded,
        boolean cloudFillOnAny) {
      this.grp = grp;
      this.books = books;
      Library.Book first = books.get(0);
      Library.Book foundRep = first;
      int maxRating = 0, maxCustom = 0;
      long opened = 0, added = 0;
      boolean fav = false, reading = false, done = false;
      boolean allDone = !books.isEmpty();
      boolean allExt = !books.isEmpty(), allCached = !books.isEmpty(), anyCached = false;
      Set<String> sh = null;
      StringBuilder blob = new StringBuilder();
      for (int i = 0; i < books.size(); i++) {
        Library.Book b = books.get(i);
        if (b.rep) foundRep = b;
        if (b.rating > maxRating) maxRating = b.rating;
        if (b.customOrder > maxCustom) maxCustom = b.customOrder;
        if (b.opened > opened) opened = b.opened;
        if (b.id > added) added = b.id;
        if (b.fav) fav = true;
        if (b.opened > 0 && !b.done) reading = true;
        if (b.done) done = true;
        else allDone = false;
        if (!Library.external(b)) {
          allExt = false;
          allCached = false;
        } else if (WebDav.isUrl(b.url) && RemoteBooks.has(downloaded, b.url)) {
          anyCached = true;
        } else {
          allCached = false;
        }
        if (!b.shelf.isEmpty()) {
          if (sh == null) sh = new HashSet<>(2);
          sh.add(b.shelf);
        }
        if (i < 4 || books.size() <= 12) {
          if (!b.series.isEmpty()) blob.append(b.series).append('\n');
          if (!b.title.isEmpty()) blob.append(b.title).append('\n');
          if (!b.comicSeries.isEmpty()) blob.append(b.comicSeries).append('\n');
        }
      }
      this.rep = foundRep;
      this.displayTitle = Order.bestSeriesTitle(books, hideTags);
      this.displayTitleLower = this.displayTitle.toLowerCase(Locale.ROOT);
      blob.append(this.displayTitle);
      this.searchBlob = blob.toString().toLowerCase(Locale.ROOT);
      this.rating = Math.max(0, Math.min(5, maxRating));
      this.customOrder = maxCustom;
      this.maxOpened = opened;
      this.maxId = added;
      this.hasFav = fav;
      this.hasReading = reading;
      this.hasDone = done;
      this.isUnread = !allDone && !reading;
      boolean filled = cloudFillOnAny ? anyCached : allCached;
      this.remoteState = !allExt ? REMOTE_NONE : (filled ? REMOTE_CACHED : REMOTE_CLOUD);
      this.shelves = sh == null ? Collections.emptySet() : sh;
      String base = books.size() + "권";
      String favSuffix = fav ? "  ·  즐겨찾기" : "";
      this.subtitleNoStar = base + favSuffix;
      this.subtitleWithStar =
          this.rating > 0 ? base + "  ·  ★" + this.rating + favSuffix : this.subtitleNoStar;
    }

    boolean matches(String shelfFilter, int tabFilter, String qLower) {
      if (!shelfFilter.isEmpty() && !shelves.contains(shelfFilter)) return false;
      if (tabFilter == 1 && !hasReading) return false;
      if (tabFilter == 2 && !hasDone) return false;
      if (tabFilter == 3 && !hasFav) return false;
      if (tabFilter == 4 && !isUnread) return false;
      if (qLower.isEmpty()) return true;
      if (displayTitleLower.contains(qLower) || searchBlob.contains(qLower)) return true;
      for (int i = 0; i < books.size(); i++) {
        Library.Book b = books.get(i);
        if (b.title.toLowerCase(Locale.ROOT).contains(qLower)
            || b.series.toLowerCase(Locale.ROOT).contains(qLower)
            || b.comicSeries.toLowerCase(Locale.ROOT).contains(qLower)) return true;
      }
      return false;
    }
  }

  void configureEdgeToEdge() {
    WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
    if (Build.VERSION.SDK_INT >= 29) {
      getWindow().setStatusBarContrastEnforced(false);
      getWindow().setNavigationBarContrastEnforced(false);
    }
    WindowManager.LayoutParams lp = getWindow().getAttributes();
    lp.layoutInDisplayCutoutMode =
        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
    getWindow().setAttributes(lp);
  }

  void ensureSortDefaults() {
    if (prefs == null) return;
    int ver = prefs.getInt("sortDefaultVersion", 0);
    if (ver < 2) {
      SharedPreferences.Editor ed = prefs.edit();
      if (!prefs.contains("groupByRating")) ed.putBoolean("groupByRating", true);
      int prevSort = prefs.getInt("sort", SORT_TITLE);
      if (ver == 0 || prevSort == 3) {
        // v1.0.15~16에서 3은 별점순이었으므로 별점순 표시하기(ON) + 제목순 ↑로 자연 전환
        ed.putInt("sort", SORT_TITLE).putBoolean("sortDesc", false);
      }
      ed.putInt("sortDefaultVersion", 2).apply();
    }
  }

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    configureEdgeToEdge();
    db = new Library(getApplicationContext());
    prefs = getSharedPreferences("options", 0);
    ensureSortDefaults();
    updates = new AppUpdates(this);
    if (state != null) {
      selected = state.getString("selected", "");
      shelf = state.getString("shelf", "");
      query = state.getString("query", "");
      filter = state.getInt("filter");
      gridIndex = state.getInt("grid");
      gridOffset = state.getInt("offset");
      volumeIndex = state.getInt("volumeIndex");
      volumeOffset = state.getInt("volumeOffset");
      resumeDismissed = state.getBoolean("resumeDismissed");
    }
    frame = new FrameLayout(this);
    setContentView(frame);
    library(false);
    if (prefs.getInt("renormRules", 0) < Library.RENORM_VERSION) {
      worker.execute(
          () -> {
            boolean changed = db.renormalizeBooks();
            prefs.edit().putInt("renormRules", Library.RENORM_VERSION).apply();
            if (changed) runOnUiThread(() -> library(true));
          });
    }
    if (state == null) updates.check(false);
    if (state == null && prefs.getInt("rulesScan", 0) < Library.RULES
        && !db.strings("SELECT id FROM sources").isEmpty()) {
      // 업데이트로 묶음 인식 규칙이 바뀌면 한 번 자동으로 다시 읽는다.
      prefs.edit().putInt("rulesScan", Library.RULES).apply();
      refreshSources(true);
    }
    if (state != null && state.getLong("reading") > 0) {
      Library.Book b = db.get(state.getLong("reading"));
      if (b != null) open(b);
    }
  }

  @Override
  public void onWindowFocusChanged(boolean hasFocus) {
    super.onWindowFocusChanged(hasFocus);
    if (hasFocus && reader != null && overlay == null && settingsPage == SETTINGS_NONE) immersive();
  }

  @Override
  protected void onSaveInstanceState(Bundle b) {
    super.onSaveInstanceState(b);
    remember();
    b.putString("selected", selected);
    b.putString("shelf", shelf);
    b.putString("query", query);
    b.putInt("filter", filter);
    b.putInt("grid", gridIndex);
    b.putInt("offset", gridOffset);
    b.putInt("volumeIndex", volumeIndex);
    b.putInt("volumeOffset", volumeOffset);
    b.putBoolean("resumeDismissed", resumeDismissed);
    if (reader != null) b.putLong("reading", reader.book.id);
  }

  @Override
  public void onConfigurationChanged(Configuration c) {
    super.onConfigurationChanged(c);
    if (reader == null) renderNow(true);
    else {
      if (settingsPage == SETTINGS_READER) refreshSettingsView();
      reader.post(
          () -> {
            if (reader != null) {
              reader.invalidate();
              readerStatus();
            }
          });
    }
  }

  int dp(float n) {
    return Math.round(getResources().getDisplayMetrics().density * n);
  }

  LinearLayout col() {
    LinearLayout v = new LinearLayout(this);
    v.setOrientation(1);
    return v;
  }

  LinearLayout row() {
    LinearLayout v = new LinearLayout(this);
    v.setGravity(Gravity.CENTER_VERTICAL);
    return v;
  }

  void pad(View v, int x, int y) {
    v.setPadding(dp(x), dp(y), dp(x), dp(y));
  }

  void weight(LinearLayout row, View v) {
    row.addView(v, new LinearLayout.LayoutParams(0, -2, 1));
  }

  TextView label(String s, int size, int color, boolean bold) {
    TextView t = new TextView(this);
    t.setText(s);
    t.setTextColor(color);
    t.setTextSize(size);
    t.setIncludeFontPadding(false);
    if (bold) t.setTypeface(Typeface.create("sans-serif-medium", 0));
    return t;
  }

  void one(TextView v) {
    v.setSingleLine();
    v.setEllipsize(TextUtils.TruncateAt.END);
  }

  GradientDrawable shape(int color, int radius) {
    GradientDrawable d = new GradientDrawable();
    d.setColor(color);
    d.setCornerRadius(dp(radius));
    return d;
  }

  TextView action(String s, Runnable click) {
    TextView v = label(s, 14, ink, true);
    v.setGravity(17);
    pad(v, 14, 10);
    v.setMinHeight(dp(44));
    v.setOnClickListener(w -> click.run());
    v.setFocusable(true);
    return v;
  }

  void icon(LinearLayout bar, String symbol, String desc, int color, Runnable click) {
    ToolsIcon v = new ToolsIcon(this, symbol, color, desc);
    bar.addView(v, dp(42), dp(44));
    v.setOnClickListener(w -> click.run());
  }

  void alert(String title, String msg) {
    if (!isDestroyed())
      dialog().setTitle(title).setMessage(msg).setPositiveButton("확인", null).show();
  }

  AlertDialog.Builder dialog() {
    return new AlertDialog.Builder(
        this,
        dark
            ? android.R.style.Theme_Material_Dialog_Alert
            : android.R.style.Theme_Material_Light_Dialog_Alert);
  }

  void choices(String title, String[] items, IntConsumer fn) {
    dialog()
        .setTitle(title)
        .setItems(items, (d, i) -> fn.accept(i))
        .setNegativeButton("닫기", null)
        .show();
  }

  void input(String title, String value, Consumer<String> done) {
    EditText e = new EditText(this);
    e.setSingleLine();
    e.setText(value);
    e.selectAll();
    LinearLayout wrap = col();
    pad(wrap, 24, 8);
    wrap.addView(e);
    dialog()
        .setTitle(title)
        .setView(wrap)
        .setPositiveButton("적용", (d, w) -> done.accept(e.getText().toString().trim()))
        .setNegativeButton("취소", null)
        .show();
  }

  void theme() {
    int choice = prefs.getInt("theme", 0);
    dark = choice == 2 || choice == 0 && (getResources().getConfiguration().uiMode & 48) == 32;
    bg = dark ? 0xff191b1a : 0xfff8f8f5;
    ink = dark ? 0xfff2f1e9 : 0xff222822;
    muted = dark ? 0xffa5aaa4 : 0xff626b63;
    surface = dark ? 0xff292d29 : 0xffe9ece5;
    accent = dark ? 0xffa6c8af : 0xff285c48;
    frame.setBackgroundColor(bg);
    readerImmersive = false;
    getWindow().setStatusBarColor(Color.TRANSPARENT);
    getWindow().setNavigationBarColor(Color.TRANSPARENT);
    WindowInsetsControllerCompat ctrl =
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
    ctrl.show(WindowInsetsCompat.Type.systemBars());
    ctrl.setAppearanceLightStatusBars(!dark);
    ctrl.setAppearanceLightNavigationBars(!dark);
  }

  void remember() {
    AbsListView active = grid != null ? grid : shelfList;
    if (active != null && active.getChildCount() > 0) {
      if (Boolean.TRUE.equals(active.getTag())) {
        volumeIndex = active.getFirstVisiblePosition();
        volumeOffset = active.getChildAt(0).getTop() - active.getPaddingTop();
        return;
      }
      gridIndex = active.getFirstVisiblePosition();
      gridOffset = active.getChildAt(0).getTop() - active.getPaddingTop();
    }
  }

  boolean groupByRating() {
    ensureSortDefaults();
    return prefs.getBoolean("groupByRating", true);
  }

  int currentSort() {
    ensureSortDefaults();
    int s = prefs.getInt("sort", SORT_TITLE);
    return s >= 0 && s < SORT_NAMES.length ? s : SORT_TITLE;
  }

  boolean currentSortDesc() {
    ensureSortDefaults();
    return prefs.getBoolean("sortDesc", false);
  }

  String sortLabel(int sort, boolean desc) {
    int idx = sort >= 0 && sort < SORT_NAMES.length ? sort : SORT_TITLE;
    return SORT_NAMES[idx] + " " + (desc ? "↓" : "↑");
  }

  static final int CACHE_SORT_SIZE = 0, CACHE_SORT_RECENT = 1, CACHE_SORT_NAME = 2;
  static final String[] CACHE_SORT_NAMES = {"용량 큰 순", "최근 저장순", "이름순"};

  static final class RemoteCacheEntry {
    final RemoteBooks.Item item;
    final Library.Book primaryBook;
    final List<Library.Book> matchedBooks;
    final String grp;
    final String seriesTitle;
    final String fullTitle;
    final String shortTitle;
    final String subtitle;
    final boolean allDone;
    final boolean isBundle;
    final boolean missing;

    RemoteCacheEntry(
        RemoteBooks.Item item,
        Library.Book primaryBook,
        List<Library.Book> matchedBooks,
        String grp,
        String seriesTitle,
        String fullTitle,
        String shortTitle,
        String subtitle,
        boolean allDone,
        boolean isBundle,
        boolean missing) {
      this.item = item;
      this.primaryBook = primaryBook;
      this.matchedBooks = matchedBooks;
      this.grp = grp;
      this.seriesTitle = seriesTitle;
      this.fullTitle = fullTitle;
      this.shortTitle = shortTitle;
      this.subtitle = subtitle;
      this.allDone = allDone;
      this.isBundle = isBundle;
      this.missing = missing;
    }
  }

  static final class RemoteCacheGroup {
    final String grp;
    final String title;
    final List<RemoteCacheEntry> items;
    final Library.Book coverBook;
    final long totalBytes;
    final long latestModified;
    final int completeCount;
    final int partialCount;
    final boolean orphan;

    RemoteCacheGroup(
        String grp,
        String title,
        List<RemoteCacheEntry> items,
        Library.Book coverBook,
        long totalBytes,
        long latestModified,
        int completeCount,
        int partialCount,
        boolean orphan) {
      this.grp = grp;
      this.title = title;
      this.items = items;
      this.coverBook = coverBook;
      this.totalBytes = totalBytes;
      this.latestModified = latestModified;
      this.completeCount = completeCount;
      this.partialCount = partialCount;
      this.orphan = orphan;
    }
  }

  /** 원격 보관함 파일들을 DB 책 정보와 매칭해 시리즈별로 묶고 정렬한다. */
  List<RemoteCacheGroup> buildRemoteCacheGroups(int sortMode) {
    List<RemoteBooks.Item> raw = RemoteBooks.list(this);
    if (raw.isEmpty()) return Collections.emptyList();
    boolean hideTags = prefs != null && prefs.getBoolean("hideVolumeTags", true);
    List<Library.Book> remoteBooks = db != null ? db.allRemoteBooks() : Collections.emptyList();
    Map<String, List<Library.Book>> nestedByFile = new HashMap<>();
    Map<String, List<Library.Book>> directByFile = new HashMap<>();
    Map<String, List<Library.Book>> remoteByGroup = new HashMap<>();
    for (Library.Book b : remoteBooks) {
      String fn = RemoteBooks.fileName(b.url);
      if (b.url.indexOf(Archive.NESTED) >= 0) {
        nestedByFile.computeIfAbsent(fn, k -> new ArrayList<>()).add(b);
      } else {
        directByFile.computeIfAbsent(fn, k -> new ArrayList<>()).add(b);
      }
      if (!b.grp.isEmpty()) remoteByGroup.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
    }

    Map<String, List<RemoteCacheEntry>> grouped = new LinkedHashMap<>();
    for (RemoteBooks.Item item : raw) {
      List<Library.Book> nested = nestedByFile.get(item.fileName);
      List<Library.Book> direct = directByFile.get(item.fileName);
      boolean isBundle = nested != null && !nested.isEmpty();
      List<Library.Book> matched;
      Library.Book primary = null;
      if (isBundle) {
        matched = new ArrayList<>(nested);
        Order.sortBooks(matched);
        for (Library.Book b : matched) {
          if (b.rep) {
            primary = b;
            break;
          }
        }
        if (primary == null) {
          for (Library.Book b : matched) {
            if (!b.missing) {
              primary = b;
              break;
            }
          }
        }
        if (primary == null) primary = matched.get(0);
      } else if (direct != null && !direct.isEmpty()) {
        matched = new ArrayList<>(direct);
        Order.sortBooks(matched);
        for (Library.Book b : matched) {
          if (!b.missing) {
            primary = b;
            break;
          }
        }
        if (primary == null) primary = matched.get(0);
      } else {
        matched = Collections.emptyList();
      }

      String grp;
      String seriesTitle;
      String fullTitle;
      String shortTitle;
      boolean missing = false;
      boolean allDone = false;

      if (primary != null) {
        grp = primary.grp.isEmpty() ? ("book:" + primary.id) : primary.grp;
        SeriesEntry se = entries.get(grp);
        if (se != null) {
          seriesTitle = se.displayTitle;
        } else {
          List<Library.Book> sameGrp = remoteByGroup.get(grp);
          seriesTitle =
              sameGrp != null && !sameGrp.isEmpty()
                  ? Order.bestSeriesTitle(sameGrp, hideTags)
                  : Order.shelfTitle(primary.series, hideTags);
        }
        if (seriesTitle.isEmpty()) seriesTitle = Order.shelfTitle(primary.title, hideTags);

        if (isBundle) {
          String outerTitle =
              direct != null && !direct.isEmpty()
                  ? Order.shelfTitle(direct.get(0).title, hideTags)
                  : seriesTitle;
          if (outerTitle.isEmpty()) outerTitle = seriesTitle;
          fullTitle = outerTitle + " (묶음 · " + matched.size() + "권)";
          shortTitle =
              outerTitle.equals(seriesTitle)
                  ? "묶음 파일 · " + matched.size() + "권"
                  : outerTitle + " (" + matched.size() + "권)";
        } else {
          fullTitle = Order.volumeDisplayTitle(seriesTitle, primary.title, primary.comicNumber, hideTags);
          if (fullTitle.isEmpty()) fullTitle = Order.shelfTitle(primary.title, hideTags);
          String vol = Order.volumeLabel(primary.title, primary.comicNumber);
          shortTitle = !vol.isEmpty() ? vol : fullTitle;
        }

        missing = true;
        for (Library.Book b : matched) {
          if (!b.missing) {
            missing = false;
            break;
          }
        }
        if (item.complete && !matched.isEmpty()) {
          allDone = true;
          for (Library.Book b : matched) {
            if (!b.done) {
              allDone = false;
              break;
            }
          }
        }
      } else {
        grp = "__orphan__";
        seriesTitle = "연결되지 않은 캐시";
        String shortHash =
            item.fileName.length() > 16 ? item.fileName.substring(0, 12) + "…" : item.fileName;
        fullTitle = "알 수 없는 파일 (" + shortHash + ")";
        shortTitle = item.fileName;
      }

      String status;
      if (!item.complete) {
        status = item.percent > 0 ? "미완료 " + item.percent + "%" : "받기 중단됨";
      } else if (primary == null) {
        status = "서재 기록 없음";
      } else if (missing) {
        status = WebDav.isPikPak(primary.url) ? "PikPak에서 사라짐" : "PC에서 사라짐";
      } else if (allDone) {
        status = "완독";
      } else if (isBundle) {
        int doneCount = 0;
        for (Library.Book b : matched) if (b.done) doneCount++;
        status = doneCount > 0 ? "묶음 · " + doneCount + "/" + matched.size() + "권 완독" : "묶음 저장됨";
      } else if (primary.opened > 0 && primary.pages > 0) {
        status = (primary.page + 1) + "/" + primary.pages + "p";
      } else {
        status = "읽지 않음";
      }
      String subtitle = RemoteBooks.formatSize(item.bytes) + "  ·  " + status;

      RemoteCacheEntry entry =
          new RemoteCacheEntry(
              item,
              primary,
              matched,
              grp,
              seriesTitle,
              fullTitle,
              shortTitle,
              subtitle,
              allDone,
              isBundle,
              missing);
      grouped.computeIfAbsent(grp, k -> new ArrayList<>()).add(entry);
    }

    List<RemoteCacheGroup> result = new ArrayList<>(grouped.size());
    for (Map.Entry<String, List<RemoteCacheEntry>> e : grouped.entrySet()) {
      String grp = e.getKey();
      List<RemoteCacheEntry> list = e.getValue();
      boolean orphan = "__orphan__".equals(grp);
      list.sort(
          (a, b) -> {
            if (a.primaryBook != null && b.primaryBook != null) {
              int c = Order.compareBooks(a.primaryBook, b.primaryBook);
              if (c != 0) return c;
            }
            return Order.natural(a.shortTitle, b.shortTitle);
          });
      long bytes = 0, latest = 0;
      int completeCount = 0, partialCount = 0;
      for (RemoteCacheEntry entry : list) {
        bytes += entry.item.bytes;
        latest = Math.max(latest, entry.item.modified);
        if (entry.item.complete) completeCount++;
        else partialCount++;
      }
      SeriesEntry se = entries.get(grp);
      Library.Book coverBook = se != null ? se.rep : list.get(0).primaryBook;
      String title = list.get(0).seriesTitle;
      result.add(
          new RemoteCacheGroup(
              grp, title, list, coverBook, bytes, latest, completeCount, partialCount, orphan));
    }

    sortRemoteCacheGroups(result, sortMode);
    return result;
  }

  static void sortRemoteCacheGroups(List<RemoteCacheGroup> result, int sortMode) {
    result.sort(
        (a, b) -> {
          if (sortMode == CACHE_SORT_NAME) {
            if (a.orphan != b.orphan) return a.orphan ? 1 : -1;
            int c = Order.natural(a.title, b.title);
            return c != 0 ? c : Long.compare(b.totalBytes, a.totalBytes);
          }
          if (sortMode == CACHE_SORT_RECENT) {
            int c = Long.compare(b.latestModified, a.latestModified);
            return c != 0 ? c : Long.compare(b.totalBytes, a.totalBytes);
          }
          int c = Long.compare(b.totalBytes, a.totalBytes);
          if (c != 0) return c;
          return Order.natural(a.title, b.title);
        });
  }

  int deleteRemoteCacheFiles(Collection<String> fileNames) {
    DownloadService.cancelByFileNames(this, fileNames);
    int removed = RemoteBooks.deleteAll(this, fileNames);
    if (removed > 0) refreshRemoteEntries();
    return removed;
  }

  void clearAllRemoteCache() {
    if (loadingBook || DownloadService.isRunning()) abortActiveDownload();
    RemoteBooks.clear(this);
    refreshRemoteEntries();
  }

  /** 받아 둔 PC 원격 책(오프라인 저장본)을 작품·권별로 확인하고 개별·시리즈·완독·전체 삭제한다. */
  void remoteStorage() {
    AlertDialog.Builder builder = dialog();
    LinearLayout rootBox = col();
    pad(rootBox, 18, 8);

    TextView summaryView = label("", 14, ink, true);
    rootBox.addView(summaryView);

    TextView captionView =
        label("PC가 꺼져 있거나 PikPak이 일반 상태여도 바로 열립니다. 지워도 원본은 유지됩니다.", 12, muted, false);
    captionView.setPadding(0, dp(3), 0, dp(10));
    rootBox.addView(captionView);

    HorizontalScrollView chipScroll = new HorizontalScrollView(builder.getContext());
    chipScroll.setHorizontalScrollBarEnabled(false);
    LinearLayout chipRow = row();
    chipScroll.addView(chipRow);
    LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(-1, -2);
    chipLp.bottomMargin = dp(8);
    rootBox.addView(chipScroll, chipLp);

    View topDivider = new View(this);
    topDivider.setBackgroundColor(surface);
    rootBox.addView(topDivider, new LinearLayout.LayoutParams(-1, dp(1)));

    ScrollView scroll = new ScrollView(builder.getContext());
    LinearLayout listBox = col();
    scroll.addView(listBox);
    LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(-1, -2, 1);
    rootBox.addView(scroll, scrollLp);

    final int[] sortMode = {CACHE_SORT_SIZE};
    final Set<String> expanded = new HashSet<>();
    final Set<String> checked = new LinkedHashSet<>();
    final List<RemoteCacheGroup> currentGroups = new ArrayList<>();
    final AlertDialog[] holder = new AlertDialog[1];
    final int danger = dark ? 0xffff7b7b : 0xffc62828;

    Runnable[] rebuildRef = new Runnable[1];
    Runnable[] renderOnlyRef = new Runnable[1];
    final int[] loadGen = {0};
    Runnable updateButtons =
        () -> {
          AlertDialog dlg = holder[0];
          if (dlg == null) return;
          Button pos = dlg.getButton(DialogInterface.BUTTON_POSITIVE);
          if (pos == null) return;
          if (currentGroups.isEmpty()) {
            pos.setVisibility(View.GONE);
            return;
          }
          pos.setVisibility(View.VISIBLE);
          if (checked.isEmpty()) {
            pos.setText("모두 지우기");
            pos.setTextColor(danger);
          } else {
            long selBytes = 0;
            for (RemoteCacheGroup g : currentGroups)
              for (RemoteCacheEntry e : g.items)
                if (checked.contains(e.item.fileName)) selBytes += e.item.bytes;
            pos.setText("선택 삭제 (" + checked.size() + " · " + RemoteBooks.formatSize(selBytes) + ")");
            pos.setTextColor(danger);
          }
        };

    java.util.function.BiFunction<String, Boolean, TextView> makeChip =
        (text, highlight) -> {
          TextView chip = label(text, 12, highlight ? accent : ink, true);
          pad(chip, 11, 7);
          chip.setBackground(shape(surface, 16));
          LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
          lp.rightMargin = dp(8);
          chip.setLayoutParams(lp);
          return chip;
        };

    java.util.function.Consumer<RemoteCacheEntry> confirmDeleteEntry =
        entry ->
            dialog()
                .setTitle("보관함에서 삭제")
                .setMessage(
                    entry.fullTitle
                        + " ("
                        + RemoteBooks.formatSize(entry.item.bytes)
                        + ")을 휴대폰 보관함에서 지웁니다.\n다시 읽으려면 원격 폴더에서 다시 받아야 합니다.")
                .setPositiveButton(
                    "삭제",
                    (d, w) -> {
                      checked.remove(entry.item.fileName);
                      deleteRemoteCacheFiles(Collections.singletonList(entry.item.fileName));
                      toast("보관함에서 삭제했습니다.");
                      rebuildRef[0].run();
                    })
                .setNegativeButton("취소", null)
                .show();

    java.util.function.Consumer<RemoteCacheGroup> confirmDeleteGroup =
        group ->
            dialog()
                .setTitle("작품 캐시 비우기")
                .setMessage(
                    "\""
                        + group.title
                        + "\" 보관함 "
                        + group.items.size()
                        + "개 ("
                        + RemoteBooks.formatSize(group.totalBytes)
                        + ")을 휴대폰에서 지웁니다.")
                .setPositiveButton(
                    "비우기",
                    (d, w) -> {
                      List<String> files = new ArrayList<>(group.items.size());
                      for (RemoteCacheEntry e : group.items) {
                        files.add(e.item.fileName);
                        checked.remove(e.item.fileName);
                      }
                      deleteRemoteCacheFiles(files);
                      toast("\"" + group.title + "\" 보관함을 비웠습니다.");
                      rebuildRef[0].run();
                    })
                .setNegativeButton("취소", null)
                .show();

    renderOnlyRef[0] =
        () -> {
          sortRemoteCacheGroups(currentGroups, sortMode[0]);

          Set<String> validFiles = new HashSet<>();
          int completeCount = 0, partialCount = 0;
          long totalBytes = 0;
          List<String> doneFiles = new ArrayList<>();
          long doneBytes = 0;
          List<String> partialFiles = new ArrayList<>();
          long partialBytes = 0;
          for (RemoteCacheGroup g : currentGroups) {
            totalBytes += g.totalBytes;
            completeCount += g.completeCount;
            partialCount += g.partialCount;
            for (RemoteCacheEntry e : g.items) {
              validFiles.add(e.item.fileName);
              if (e.allDone) {
                doneFiles.add(e.item.fileName);
                doneBytes += e.item.bytes;
              }
              if (!e.item.complete) {
                partialFiles.add(e.item.fileName);
                partialBytes += e.item.bytes;
              }
            }
          }
          checked.retainAll(validFiles);

          if (currentGroups.isEmpty()) {
            summaryView.setText("받아 둔 책이 없습니다.");
            chipScroll.setVisibility(View.GONE);
          } else {
            StringBuilder sum = new StringBuilder();
            if (completeCount > 0) sum.append("받아 둔 책 ").append(completeCount).append("권");
            if (partialCount > 0) {
              if (sum.length() > 0) sum.append("  ·  ");
              sum.append("미완료 ").append(partialCount).append("건");
            }
            sum.append("  ·  ").append(RemoteBooks.formatSize(totalBytes));
            summaryView.setText(sum.toString());
            chipScroll.setVisibility(View.VISIBLE);
          }

          chipRow.removeAllViews();
          if (!currentGroups.isEmpty()) {
            TextView sortChip =
                makeChip.apply("정렬: " + CACHE_SORT_NAMES[sortMode[0]] + " ▾", false);
            sortChip.setOnClickListener(
                v -> {
                  sortMode[0] = (sortMode[0] + 1) % CACHE_SORT_NAMES.length;
                  renderOnlyRef[0].run();
                });
            chipRow.addView(sortChip);

            if (!doneFiles.isEmpty()) {
              long fDoneBytes = doneBytes;
              TextView doneChip =
                  makeChip.apply(
                      "완독 비우기 (" + doneFiles.size() + " · " + RemoteBooks.formatSize(fDoneBytes) + ")",
                      true);
              doneChip.setOnClickListener(
                  v ->
                      dialog()
                          .setTitle("완독 책 비우기")
                          .setMessage(
                              "완독한 책 "
                                  + doneFiles.size()
                                  + "권 ("
                                  + RemoteBooks.formatSize(fDoneBytes)
                                  + ")을 보관함에서 지웁니다.")
                          .setPositiveButton(
                              "비우기",
                              (d, w) -> {
                                checked.removeAll(doneFiles);
                                deleteRemoteCacheFiles(doneFiles);
                                toast("완독 책 " + doneFiles.size() + "권을 비웠습니다.");
                                rebuildRef[0].run();
                              })
                          .setNegativeButton("취소", null)
                          .show());
              chipRow.addView(doneChip);
            }

            if (!partialFiles.isEmpty()) {
              long fPartialBytes = partialBytes;
              TextView partChip =
                  makeChip.apply(
                      "미완료 정리 ("
                          + partialFiles.size()
                          + " · "
                          + RemoteBooks.formatSize(fPartialBytes)
                          + ")",
                      false);
              partChip.setOnClickListener(
                  v ->
                      dialog()
                          .setTitle("미완료 파일 정리")
                          .setMessage(
                              "받다가 중단된 파일 "
                                  + partialFiles.size()
                                  + "건 ("
                                  + RemoteBooks.formatSize(fPartialBytes)
                                  + ")을 지웁니다.")
                          .setPositiveButton(
                              "정리",
                              (d, w) -> {
                                checked.removeAll(partialFiles);
                                deleteRemoteCacheFiles(partialFiles);
                                toast("미완료 파일 " + partialFiles.size() + "건을 정리했습니다.");
                                rebuildRef[0].run();
                              })
                          .setNegativeButton("취소", null)
                          .show());
              chipRow.addView(partChip);
            }
          }

          listBox.removeAllViews();
          if (currentGroups.isEmpty()) {
            TextView empty =
                label(
                    "보관함에 저장된 원격 책이 없습니다.\nPC·PikPak 원격 책을 열거나 미리 받으면 이곳에 저장됩니다.",
                    13,
                    muted,
                    false);
            empty.setGravity(Gravity.CENTER);
            pad(empty, 8, 28);
            listBox.addView(empty, -1, -2);
            updateButtons.run();
            return;
          }

          for (int gi = 0; gi < currentGroups.size(); gi++) {
            RemoteCacheGroup group = currentGroups.get(gi);
            if (gi > 0) {
              View div = new View(this);
              div.setBackgroundColor(surface);
              listBox.addView(div, new LinearLayout.LayoutParams(-1, dp(1)));
            }

            boolean isExpanded = expanded.contains(group.grp);
            LinearLayout headerRow = row();
            pad(headerRow, 2, 10);
            headerRow.setMinimumHeight(dp(58));

            ImageView thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackground(shape(surface, 4));
            thumb.setClipToOutline(true);
            if (group.coverBook != null) loadCover(thumb, group.coverBook);
            else thumb.setImageResource(R.drawable.book_blank);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(34), dp(48));
            tlp.rightMargin = dp(10);
            headerRow.addView(thumb, tlp);

            LinearLayout meta = col();
            TextView titleView = label(group.title, 15, ink, true);
            titleView.setMaxLines(2);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            meta.addView(titleView);
            String subText =
                group.items.size()
                    + (group.orphan ? "개  ·  " : "권  ·  ")
                    + RemoteBooks.formatSize(group.totalBytes)
                    + (isExpanded ? "  ·  접기 ▴" : "  ·  목록 보기 ▾");
            TextView subView = label(subText, 12, muted, false);
            subView.setPadding(0, dp(3), 0, 0);
            one(subView);
            meta.addView(subView);
            weight(headerRow, meta);

            TextView clearGrpBtn = label("비우기", 13, danger, true);
            pad(clearGrpBtn, 10, 10);
            clearGrpBtn.setMinimumHeight(dp(44));
            clearGrpBtn.setGravity(Gravity.CENTER);
            clearGrpBtn.setOnClickListener(v -> confirmDeleteGroup.accept(group));
            headerRow.addView(clearGrpBtn);

            headerRow.setOnClickListener(
                v -> {
                  if (expanded.contains(group.grp)) expanded.remove(group.grp);
                  else expanded.add(group.grp);
                  renderOnlyRef[0].run();
                });
            listBox.addView(headerRow, -1, -2);

            if (isExpanded) {
              LinearLayout subList = col();
              subList.setBackground(shape(surface, 8));
              subList.setPadding(dp(6), dp(4), dp(4), dp(4));
              LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
              slp.bottomMargin = dp(8);
              for (int ei = 0; ei < group.items.size(); ei++) {
                RemoteCacheEntry entry = group.items.get(ei);
                LinearLayout volRow = row();
                pad(volRow, 2, 6);
                volRow.setMinimumHeight(dp(46));

                CheckBox cb = new CheckBox(builder.getContext());
                cb.setChecked(checked.contains(entry.item.fileName));
                cb.setOnCheckedChangeListener(
                    (btn, isChecked) -> {
                      if (isChecked) checked.add(entry.item.fileName);
                      else checked.remove(entry.item.fileName);
                      updateButtons.run();
                    });
                volRow.addView(cb, new LinearLayout.LayoutParams(-2, -2));

                LinearLayout vmeta = col();
                TextView vTitle = label(entry.shortTitle, 14, ink, true);
                one(vTitle);
                vmeta.addView(vTitle);
                TextView vSub =
                    label(
                        entry.subtitle,
                        12,
                        !entry.item.complete || entry.missing || group.orphan ? danger : muted,
                        false);
                vSub.setPadding(0, dp(2), 0, 0);
                one(vSub);
                vmeta.addView(vSub);
                weight(volRow, vmeta);

                TextView delBtn = label("삭제", 12, danger, true);
                pad(delBtn, 8, 8);
                delBtn.setMinimumHeight(dp(40));
                delBtn.setGravity(Gravity.CENTER);
                delBtn.setOnClickListener(v -> confirmDeleteEntry.accept(entry));
                volRow.addView(delBtn);

                volRow.setOnClickListener(v -> cb.setChecked(!cb.isChecked()));
                subList.addView(volRow, -1, -2);
              }
              listBox.addView(subList, slp);
            }
          }
          updateButtons.run();
        };

    rebuildRef[0] =
        () -> {
          final int gen = ++loadGen[0];
          final int modeSnapshot = sortMode[0];
          if (currentGroups.isEmpty()) {
            summaryView.setText("보관함 확인 중…");
            chipScroll.setVisibility(View.GONE);
          }
          worker.execute(
              () -> {
                List<RemoteCacheGroup> loaded = buildRemoteCacheGroups(modeSnapshot);
                runOnUiThread(
                    () -> {
                      if (isDestroyed() || gen != loadGen[0]) return;
                      currentGroups.clear();
                      currentGroups.addAll(loaded);
                      renderOnlyRef[0].run();
                    });
              });
        };

    rebuildRef[0].run();

    AlertDialog dlg =
        builder
            .setTitle("원격 보관함")
            .setView(rootBox)
            .setPositiveButton("모두 지우기", null)
            .setNegativeButton("닫기", null)
            .create();
    holder[0] = dlg;
    dlg.setOnShowListener(
        di -> {
          updateButtons.run();
          Button pos = dlg.getButton(DialogInterface.BUTTON_POSITIVE);
          if (pos != null) {
            pos.setOnClickListener(
                v -> {
                  if (currentGroups.isEmpty()) return;
                  if (!checked.isEmpty()) {
                    List<String> toDelete = new ArrayList<>(checked);
                    long selBytes = 0;
                    for (RemoteCacheGroup g : currentGroups)
                      for (RemoteCacheEntry e : g.items)
                        if (checked.contains(e.item.fileName)) selBytes += e.item.bytes;
                    dialog()
                        .setTitle("선택 항목 삭제")
                        .setMessage(
                            "선택한 "
                                + toDelete.size()
                                + "개 ("
                                + RemoteBooks.formatSize(selBytes)
                                + ")을 휴대폰 보관함에서 지웁니다.")
                        .setPositiveButton(
                            "삭제",
                            (d2, w2) -> {
                              checked.clear();
                              deleteRemoteCacheFiles(toDelete);
                              toast(toDelete.size() + "개 항목을 보관함에서 삭제했습니다.");
                              rebuildRef[0].run();
                            })
                        .setNegativeButton("취소", null)
                        .show();
                  } else {
                    long[] u = RemoteBooks.usage(this);
                    dialog()
                        .setTitle("보관함 비우기")
                        .setMessage(
                            "보관함 전체 ("
                                + RemoteBooks.formatSize(u[1])
                                + ")을 휴대폰에서 지웁니다. 다시 읽으려면 원격 폴더에서 다시 받아야 합니다.")
                        .setPositiveButton(
                            "지우기",
                            (d2, w2) -> {
                              checked.clear();
                              clearAllRemoteCache();
                              toast("원격 보관함을 비웠습니다.");
                              rebuildRef[0].run();
                            })
                        .setNegativeButton("취소", null)
                        .show();
                  }
                });
          }
        });
    dlg.show();
  }

  static final int SOURCE_ON = 0, SOURCE_CACHED_ONLY = 1, SOURCE_HIDDEN = 2;

  /** 기존 전역 PC 원격 폴더 스위치(개별 설정이 없는 예전 원격 폴더의 기본값으로 사용). */
  boolean remoteOn() {
    return prefs.getBoolean("remoteOn", true);
  }

  int sourceMode(long sourceId, String url) {
    if (!WebDav.isUrl(url)) return SOURCE_ON;
    String key = "sourceMode-" + sourceId;
    if (prefs.contains(key)) {
      int v = prefs.getInt(key, SOURCE_ON);
      return v >= SOURCE_ON && v <= SOURCE_HIDDEN ? v : SOURCE_ON;
    }
    return remoteOn() ? SOURCE_ON : SOURCE_HIDDEN;
  }

  void setSourceMode(long sourceId, int mode) {
    prefs.edit().putInt("sourceMode-" + sourceId, mode).apply();
  }

  static String sourceModeLabel(int mode) {
    if (mode == SOURCE_CACHED_ONLY) return "보관본만";
    if (mode == SOURCE_HIDDEN) return "숨김";
    return "켜짐";
  }

  boolean showShelfCount() {
    return prefs.getBoolean("showShelfCount", false);
  }

  boolean showFloatingResume() {
    return prefs.getBoolean("showFloatingResume", true);
  }

  int countAccentColor() {
    return dark ? 0xffff5286 : 0xffff2e6e;
  }

  int remoteCachedColor() {
    return dark ? 0xff4ea3ff : 0xff2580eb;
  }

  boolean showUnreadFilter() {
    return prefs != null && prefs.getBoolean("showUnreadFilter", false);
  }

  String filterLabel() {
    String[] labels = {"전체", "읽는 중", "완독", "즐겨찾기", "안 읽음"};
    int effective = filter == 4 && !showUnreadFilter() ? 0 : filter;
    String f = labels[Math.max(0, Math.min(labels.length - 1, effective))];
    if (shelf.isEmpty()) return f;
    return effective == 0 ? shelf : shelf + " · " + f;
  }

  void showLibraryMenu() {
    AlertDialog.Builder builder = dialog();
    ScrollView scroll = new ScrollView(builder.getContext());
    LinearLayout box = col();
    pad(box, 20, 8);
    scroll.addView(box);

    int[] counts = new int[5];
    for (SeriesEntry e : entries.values()) {
      if (!shelf.isEmpty() && !e.shelves.contains(shelf)) continue;
      counts[0]++;
      if (e.hasReading) counts[1]++;
      if (e.hasDone) counts[2]++;
      if (e.hasFav) counts[3]++;
      if (e.isUnread) counts[4]++;
    }

    final AlertDialog[] holder = new AlertDialog[1];
    TextView filterHdr = label("보기", 12, muted, true);
    pad(filterHdr, 0, 6);
    box.addView(filterHdr);

    String[] filterNames = {"전체", "읽는 중", "완독", "즐겨찾기", "안 읽음"};
    int[] filterOrder = showUnreadFilter() ? new int[] {0, 4, 1, 2, 3} : new int[] {0, 1, 2, 3};
    for (int idx : filterOrder) {
      boolean active = filter == idx;
      LinearLayout item = row();
      pad(item, 4, 11);
      item.setMinimumHeight(dp(44));
      TextView name =
          label((active ? "✓  " : "") + filterNames[idx], 15, active ? accent : ink, active);
      weight(item, name);
      item.addView(label(String.valueOf(counts[idx]), 14, active ? countAccentColor() : muted, true));
      item.setOnClickListener(
          v -> {
            detachDownloadAutoOpen();
            filter = idx;
            selected = "";
            gridIndex = gridOffset = 0;
            if (holder[0] != null) holder[0].dismiss();
            renderNow(false);
          });
      box.addView(item, -1, -2);
    }

    View divider = new View(this);
    divider.setBackgroundColor(surface);
    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, dp(1));
    dlp.setMargins(0, dp(6), 0, dp(6));
    box.addView(divider, dlp);

    TextView shelfHdr = label("책장", 12, muted, true);
    pad(shelfHdr, 0, 6);
    box.addView(shelfHdr);

    List<String> shelfNames = new ArrayList<>();
    shelfNames.add("전체 책장");
    shelfNames.addAll(db.strings("SELECT name FROM shelves ORDER BY name"));
    for (int i = 0; i < shelfNames.size(); i++) {
      final int idx = i;
      final String targetShelf = i == 0 ? "" : shelfNames.get(i);
      boolean active = shelf.equals(targetShelf);
      int scount = 0;
      for (SeriesEntry e : entries.values()) {
        if (targetShelf.isEmpty() || e.shelves.contains(targetShelf)) scount++;
      }
      LinearLayout item = row();
      pad(item, 4, 11);
      item.setMinimumHeight(dp(44));
      TextView name =
          label((active ? "✓  " : "") + shelfNames.get(i), 15, active ? accent : ink, active);
      one(name);
      weight(item, name);
      item.addView(label(String.valueOf(scount), 14, active ? countAccentColor() : muted, true));
      item.setOnClickListener(
          v -> {
            detachDownloadAutoOpen();
            shelf = targetShelf;
            selected = "";
            gridIndex = gridOffset = 0;
            if (holder[0] != null) holder[0].dismiss();
            renderNow(false);
          });
      box.addView(item, -1, -2);
    }

    TextView newShelfBtn = label("+ 새 책장 만들기", 14, accent, true);
    pad(newShelfBtn, 4, 12);
    newShelfBtn.setMinimumHeight(dp(44));
    newShelfBtn.setGravity(Gravity.CENTER_VERTICAL);
    newShelfBtn.setOnClickListener(
        v -> {
          if (holder[0] != null) holder[0].dismiss();
          createOrRenameShelf(true);
        });
    box.addView(newShelfBtn, -1, -2);

    if (!shelf.isEmpty()) {
      TextView renameBtn = label("현재 책장 이름 변경", 14, muted, true);
      pad(renameBtn, 4, 10);
      renameBtn.setMinimumHeight(dp(44));
      renameBtn.setGravity(Gravity.CENTER_VERTICAL);
      renameBtn.setOnClickListener(
          v -> {
            if (holder[0] != null) holder[0].dismiss();
            createOrRenameShelf(false);
          });
      box.addView(renameBtn, -1, -2);

      final String delTarget = shelf;
      TextView deleteBtn = label("현재 책장 삭제", 14, dark ? 0xffff7b7b : 0xffc62828, true);
      pad(deleteBtn, 4, 10);
      deleteBtn.setMinimumHeight(dp(44));
      deleteBtn.setGravity(Gravity.CENTER_VERTICAL);
      deleteBtn.setOnClickListener(
          v -> {
            if (holder[0] != null) holder[0].dismiss();
            confirmDeleteShelf(delTarget);
          });
      box.addView(deleteBtn, -1, -2);
    }

    holder[0] = builder.setTitle("보기 및 책장").setView(scroll).setNegativeButton("닫기", null).show();
  }

  void confirmDeleteShelf(String targetShelf) {
    if (targetShelf == null || targetShelf.isEmpty() || db == null) return;
    dialog()
        .setTitle("책장 삭제")
        .setMessage(
            "'"
                + targetShelf
                + "' 책장을 삭제하시겠습니까?\n책장에 들어 있던 작품은 삭제되지 않고 전체 책장으로 이동합니다.")
        .setPositiveButton(
            "삭제",
            (d, w) -> {
              db.deleteShelf(targetShelf);
              if (targetShelf.equals(shelf)) shelf = "";
              selected = "";
              library(false);
              if (settingsPage != SETTINGS_NONE) refreshSettingsView();
              toast("'" + targetShelf + "' 책장을 삭제했습니다.");
            })
        .setNegativeButton("취소", null)
        .show();
  }

  void markReadUpTo(Library.Book targetBook) {
    if (targetBook == null || db == null) return;
    List<Library.Book> group = groups.get(targetBook.grp);
    if (group == null || group.isEmpty()) return;
    List<Library.Book> sorted = new ArrayList<>(group);
    Order.sortBooks(sorted);
    int idx = -1;
    for (int i = 0; i < sorted.size(); i++) {
      if (sorted.get(i).id == targetBook.id) {
        idx = i;
        break;
      }
    }
    if (idx < 0) return;
    List<Long> ids = new ArrayList<>(idx + 1);
    for (int i = 0; i <= idx; i++) {
      Library.Book item = sorted.get(i);
      item.done = true;
      ids.add(item.id);
    }
    db.markBooksDone(ids);
    rebuildEntry(targetBook.grp);
    settingsDirty = true;
    refreshSettingsView();
    toast("1~" + (idx + 1) + "권(총 " + ids.size() + "권)을 완독 처리했습니다.");
  }

  void confirmResetSeriesReadState(Library.Book targetBook) {
    if (targetBook == null || db == null) return;
    List<Library.Book> group = groups.getOrDefault(targetBook.grp, Collections.singletonList(targetBook));
    String name = seriesDisplayName(targetBook.grp, group);
    dialog()
        .setTitle("시리즈 전체 미독 초기화")
        .setMessage(
            "'" + name + "' 전체(" + group.size() + "권)의 완독 상태와 읽던 페이지를 초기화하시겠습니까?")
        .setPositiveButton(
            "초기화",
            (d, w) -> {
              db.resetSeriesReadState(targetBook.grp);
              for (Library.Book item : group) {
                item.done = false;
                item.opened = 0L;
                item.page = 0;
              }
              rebuildEntry(targetBook.grp);
              settingsDirty = true;
              refreshSettingsView();
              toast("시리즈 전체를 미독 상태로 초기화했습니다.");
            })
        .setNegativeButton("취소", null)
        .show();
  }

  void createOrRenameShelf(boolean create) {
    input(
        create ? "새 책장" : "책장 이름 변경",
        create ? "" : shelf,
        s -> {
          if (s.isEmpty()) return;
          if (!create && db.strings("SELECT name FROM shelves WHERE name=?", s).size() > 0) {
            toast("같은 이름의 책장이 있습니다.");
            return;
          }
          if (create) db.exec("INSERT OR IGNORE INTO shelves VALUES(?)", s);
          else {
            db.exec("UPDATE shelves SET name=? WHERE name=?", s, shelf);
            db.exec("UPDATE books SET shelf=? WHERE shelf=?", s, shelf);
          }
          shelf = s;
          selected = "";
          library(false);
        });
  }

  static String stars(int rating) {
    int r = Math.max(0, Math.min(5, rating));
    StringBuilder sb = new StringBuilder(5);
    for (int i = 0; i < 5; i++) sb.append(i < r ? '★' : '☆');
    return sb.toString();
  }

  SpannableString styledStars(int rating) {
    int r = Math.max(0, Math.min(5, rating));
    if (!starSpansReady || starSpansDark != dark) {
      int gold = dark ? 0xfff2c14e : 0xffc88a12;
      for (int i = 0; i <= 5; i++) {
        SpannableString s = new SpannableString(stars(i));
        if (i > 0) s.setSpan(new ForegroundColorSpan(gold), 0, i, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (i < 5) s.setSpan(new ForegroundColorSpan(muted), i, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        starSpans[i] = s;
      }
      starSpansDark = dark;
      starSpansReady = true;
    }
    return starSpans[r];
  }

  static final String PREF_COVER_FILL = "coverFill";

  boolean coverFill() {
    return prefs != null && prefs.getBoolean(PREF_COVER_FILL, false);
  }

  ImageView.ScaleType coverScaleType() {
    return coverFill() ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER;
  }

  void setCoverFill(boolean fill) {
    if (prefs != null) prefs.edit().putBoolean(PREF_COVER_FILL, fill).apply();
    applyCoverScaleType();
  }

  void applyCoverScaleType() {
    ImageView.ScaleType st = coverScaleType();
    if (grid != null) {
      for (int i = 0; i < grid.getChildCount(); i++) {
        View child = grid.getChildAt(i);
        if (child != null && child.getTag() instanceof TileHolder) {
          ((TileHolder) child.getTag()).img.setScaleType(st);
        }
      }
      if (gridAdapter != null) gridAdapter.notifyDataSetChanged();
    }
    if (shelfList != null) {
      for (int i = 0; i < shelfList.getChildCount(); i++) {
        View child = shelfList.getChildAt(i);
        if (child != null && child.getTag() instanceof TileHolder[]) {
          for (TileHolder h : (TileHolder[]) child.getTag()) {
            h.img.setScaleType(st);
          }
        }
      }
      if (sectionAdapter != null) sectionAdapter.notifyDataSetChanged();
    }
  }

  int coverWidthDp() {
    if (prefs.contains("thumbWidthDp")) {
      return Math.max(
          THUMB_MIN_DP, Math.min(THUMB_MAX_DP, prefs.getInt("thumbWidthDp", THUMB_DEFAULT_DP)));
    }
    int pref = Math.max(0, Math.min(2, prefs.getInt("size", 1)));
    return new int[] {100, 133, 165}[pref];
  }

  void applyThumbWidth(int widthDp) {
    applyThumbWidth(widthDp, true);
  }

  void applyThumbWidth(int widthDp, boolean persist) {
    int clamped = Math.max(THUMB_MIN_DP, Math.min(THUMB_MAX_DP, widthDp));
    if (persist) prefs.edit().putInt("thumbWidthDp", clamped).apply();
    if (grid != null) {
      int px = dp(clamped);
      if (grid.getRequestedColumnWidth() != px) {
        grid.setColumnWidth(px);
        if (grid.getAdapter() instanceof BaseAdapter) {
          ((BaseAdapter) grid.getAdapter()).notifyDataSetChanged();
        }
        grid.requestLayout();
      }
    }
    if (sectionAdapter != null) {
      sectionAdapter.setThumbWidthDp(clamped);
    }
  }

  void showThumbSizeSlider() {
    int initial = coverWidthDp();
    final int[] latest = {initial};
    LinearLayout box = col();
    pad(box, 20, 12);
    LinearLayout header = row();
    TextView title = label("표지 크기", 16, ink, true);
    weight(header, title);
    TextView value = label(initial + "dp", 14, accent, true);
    header.addView(value);
    box.addView(header);

    LinearLayout sliderRow = row();
    pad(sliderRow, 0, 10);
    sliderRow.addView(label("작게", 12, muted, false));
    SeekBar bar = new SeekBar(this);
    bar.setContentDescription("표지 크기 조절 바");
    bar.setMax(THUMB_MAX_DP - THUMB_MIN_DP);
    bar.setProgress(initial - THUMB_MIN_DP);
    LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(0, dp(44), 1);
    sp.setMargins(dp(10), 0, dp(10), 0);
    sliderRow.addView(bar, sp);
    sliderRow.addView(label("크게", 12, muted, false));
    box.addView(sliderRow);

    bar.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          public void onProgressChanged(SeekBar s, int progress, boolean user) {
            int w = THUMB_MIN_DP + progress;
            latest[0] = w;
            value.setText(w + "dp");
            if (pendingThumbResize != null) handler.removeCallbacks(pendingThumbResize);
            pendingThumbResize =
                () -> {
                  pendingThumbResize = null;
                  if (!isDestroyed()) applyThumbWidth(latest[0], false);
                };
            handler.post(pendingThumbResize);
          }

          public void onStartTrackingTouch(SeekBar s) {}

          public void onStopTrackingTouch(SeekBar s) {
            if (pendingThumbResize != null) {
              handler.removeCallbacks(pendingThumbResize);
              pendingThumbResize = null;
            }
            applyThumbWidth(latest[0], true);
          }
        });

    AlertDialog dlg =
        dialog()
            .setView(box)
            .setNeutralButton(
                "기본 크기",
                (d, w) -> {
                  latest[0] = THUMB_DEFAULT_DP;
                  applyThumbWidth(THUMB_DEFAULT_DP, true);
                })
            .setPositiveButton("완료", null)
            .create();
    dlg.setOnDismissListener(
        d -> {
          if (pendingThumbResize != null) {
            handler.removeCallbacks(pendingThumbResize);
            pendingThumbResize = null;
          }
          prefs.edit().putInt("thumbWidthDp", latest[0]).apply();
        });
    Window win = dlg.getWindow();
    if (win != null) {
      win.setGravity(Gravity.BOTTOM);
      win.setDimAmount(0.12f);
    }
    dlg.show();
  }

  void pickSort() {
    int current = currentSort();
    boolean desc = currentSortDesc();
    boolean byRating = groupByRating();
    AlertDialog.Builder builder = dialog();
    LinearLayout box = col();
    pad(box, 20, 6);

    Switch ratingToggle = new Switch(builder.getContext());
    ratingToggle.setText("별점순 표시하기");
    ratingToggle.setTextSize(15);
    ratingToggle.setTextColor(ink);
    ratingToggle.setMinHeight(dp(48));
    ratingToggle.setSwitchPadding(dp(10));
    ratingToggle.setChecked(byRating);
    box.addView(ratingToggle, -1, -2);

    View divider = new View(this);
    divider.setBackgroundColor(surface);
    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, dp(1));
    dlp.setMargins(0, dp(4), 0, dp(6));
    box.addView(divider, dlp);

    TextView sortHeader = label("정렬 기준  ·  " + sortLabel(current, desc), 13, muted, true);
    pad(sortHeader, 0, 4);
    box.addView(sortHeader);

    RadioGroup group = new RadioGroup(builder.getContext());
    box.addView(group, -1, -2);
    final RadioButton[] buttons = new RadioButton[SORT_NAMES.length];
    final int[] activeSort = {current};
    final boolean[] activeDesc = {desc};
    for (int i = 0; i < SORT_NAMES.length; i++) {
      final int idx = i;
      boolean itemDesc = i == current ? desc : (i == SORT_RECENT || i == SORT_ADDED);
      RadioButton rb = new RadioButton(builder.getContext());
      rb.setId(View.generateViewId());
      rb.setTextColor(ink);
      rb.setTextSize(15);
      rb.setMinHeight(dp(46));
      rb.setText(
          i == current
              ? SORT_NAMES[i] + "  " + (itemDesc ? "↓" : "↑") + "  (현재 · 다시 누르면 전환)"
              : SORT_NAMES[i] + "  " + (itemDesc ? "↓" : "↑"));
      group.addView(rb, -1, -2);
      buttons[i] = rb;
      if (i == current) group.check(rb.getId());
    }

    AlertDialog dlg =
        builder
            .setTitle("정렬 및 표시")
            .setView(box)
            .setNeutralButton(
                desc ? "오름차순 ↑" : "내림차순 ↓",
                (d, w) -> {
                  prefs.edit().putBoolean("sortDesc", !activeDesc[0]).apply();
                  gridIndex = gridOffset = 0;
                  renderNow(false);
                })
            .setNegativeButton("닫기", null)
            .create();

    ratingToggle.setOnCheckedChangeListener(
        (v, on) -> {
          prefs.edit().putBoolean("groupByRating", on).apply();
          gridIndex = gridOffset = 0;
          renderNow(false);
        });

    for (int i = 0; i < buttons.length; i++) {
      final int idx = i;
      buttons[i].setOnClickListener(
          v -> {
            boolean nextDesc =
                idx == activeSort[0] ? !activeDesc[0] : (idx == SORT_RECENT || idx == SORT_ADDED);
            if (idx != SORT_CUSTOM) arrangeMode = false;
            prefs.edit().putInt("sort", idx).putBoolean("sortDesc", nextDesc).apply();
            gridIndex = gridOffset = 0;
            dlg.dismiss();
            renderNow(false);
          });
    }
    dlg.show();
  }

  final ExecutorService snapshots = Executors.newSingleThreadExecutor();
  int snapshotId;

  /** 메모리 캐시된 서재 데이터로 SQLite 조회 없이 즉시 다시 그린다. */
  void renderNow(boolean keep) {
    if (isDestroyed() || reader != null) return;
    if (keep) remember();
    renderLibrary();
  }

  void ensureEntries() {
    boolean hideTags = prefs.getBoolean("hideVolumeTags", true);
    boolean cloudAny = cloudFillOnAny();
    if (entries.size() == groups.size()
        && entriesHideTags == hideTags
        && entriesCloudAny == cloudAny) {
      boolean same = true;
      for (Map.Entry<String, List<Library.Book>> e : groups.entrySet()) {
        SeriesEntry se = entries.get(e.getKey());
        if (se == null || se.books != e.getValue()) {
          same = false;
          break;
        }
      }
      if (same) return;
    }
    Set<String> downloaded = RemoteBooks.downloadedNames(this);
    Map<String, SeriesEntry> built = new LinkedHashMap<>(groups.size() * 2);
    for (Map.Entry<String, List<Library.Book>> e : groups.entrySet()) {
      if (!e.getValue().isEmpty()) {
        built.put(
            e.getKey(),
            new SeriesEntry(e.getKey(), e.getValue(), hideTags, downloaded, cloudAny));
      }
    }
    entries = built;
    entriesHideTags = hideTags;
    entriesCloudAny = cloudAny;
  }

  void refreshRemoteEntries() {
    Set<String> downloaded = RemoteBooks.downloadedNames(this);
    boolean hideTags = prefs.getBoolean("hideVolumeTags", true);
    boolean cloudAny = cloudFillOnAny();
    Map<String, SeriesEntry> built = new LinkedHashMap<>(groups.size() * 2);
    for (Map.Entry<String, List<Library.Book>> e : groups.entrySet()) {
      if (!e.getValue().isEmpty()) {
        built.put(
            e.getKey(),
            new SeriesEntry(e.getKey(), e.getValue(), hideTags, downloaded, cloudAny));
      }
    }
    entries = built;
    entriesHideTags = hideTags;
    entriesCloudAny = cloudAny;
    if (isDestroyed() || reader != null) return;
    if (settingsPage == SETTINGS_NONE && !arrangeMode) {
      if (sectionAdapter != null) {
        for (StarSection sec : sectionAdapter.sections) {
          for (CoverItem item : sec.items) {
            SeriesEntry se = built.get(item.book.grp);
            if (se != null) item.remoteState = se.remoteState;
          }
        }
        sectionAdapter.notifyDataSetChanged();
        return;
      }
      if (grid != null && gridAdapter != null && gridCovers != null) {
        for (CoverItem item : gridCovers) {
          if (gridVolumes) {
            item.remoteState =
                !Library.external(item.book)
                    ? REMOTE_NONE
                    : (WebDav.isUrl(item.book.url) && RemoteBooks.has(downloaded, item.book.url)
                        ? REMOTE_CACHED
                        : REMOTE_CLOUD);
          } else {
            SeriesEntry se = built.get(item.book.grp);
            if (se != null) item.remoteState = se.remoteState;
          }
        }
        gridAdapter.notifyDataSetChanged();
        return;
      }
    }
    renderNow(true);
  }

  void rebuildEntry(String grp) {
    List<Library.Book> group = groups.get(grp);
    if (group == null || group.isEmpty()) entries.remove(grp);
    else
      entries.put(
          grp,
          new SeriesEntry(
              grp,
              group,
              prefs.getBoolean("hideVolumeTags", true),
              RemoteBooks.downloadedNames(this),
              cloudFillOnAny()));
  }

  static final class DownloadRowHolder {
    final LinearLayout root;
    final TextView idx, title, speed, pct, badge, meta, cancelBtn;
    final View barFill, barEmpty;

    DownloadRowHolder(
        LinearLayout root,
        TextView idx,
        TextView title,
        TextView speed,
        TextView pct,
        TextView badge,
        TextView meta,
        TextView cancelBtn,
        View barFill,
        View barEmpty) {
      this.root = root;
      this.idx = idx;
      this.title = title;
      this.speed = speed;
      this.pct = pct;
      this.badge = badge;
      this.meta = meta;
      this.cancelBtn = cancelBtn;
      this.barFill = barFill;
      this.barEmpty = barEmpty;
    }
  }

  String effectiveBannerText() {
    if (!scanMessage.isEmpty()) return scanMessage;
    if (arrangeMode) return "배치 모드 · 꾹 눌러 드래그";
    return "";
  }

  void styleScanBanner(String text) {
    if (scanBanner == null) return;
    if (text == null || text.isEmpty()) {
      scanBanner.setVisibility(View.GONE);
      scanBanner.setClickable(false);
      return;
    }
    boolean dlActive = DownloadService.isRunning();
    String shown = dlActive && !text.endsWith("▾") ? text + " ▾" : text;
    scanBanner.setText(shown);
    scanBanner.setClickable(dlActive);
    GradientDrawable pillBg = new GradientDrawable();
    int alpha = dlActive ? (dark ? 0x26 : 0x1a) : (dark ? 0x1c : 0x12);
    pillBg.setColor((accent & 0x00ffffff) | (alpha << 24));
    pillBg.setCornerRadius(dp(13));
    if (dlActive) {
      pillBg.setStroke(dp(1), (accent & 0x00ffffff) | ((dark ? 0x55 : 0x44) << 24));
    }
    scanBanner.setBackground(pillBg);
    scanBanner.setPadding(dp(10), dp(4), dp(dlActive ? 9 : 10), dp(4));
    scanBanner.setVisibility(View.VISIBLE);
  }

  void updateScanBanner() {
    if (reader != null) {
      updateReaderStatusBanner();
      return;
    }
    hideReaderStatusBanner();
    styleScanBanner(effectiveBannerText());
    if (downloadPopupOpen) refreshDownloadQueuePopup();
  }

  void toggleDownloadQueuePopup() {
    if (downloadPopupOpen && downloadPopupScrim != null) {
      hideDownloadQueuePopup();
    } else {
      showDownloadQueuePopup();
    }
  }

  void hideDownloadQueuePopup() {
    downloadPopupOpen = false;
    if (downloadPopupScrim != null && frame != null) {
      frame.removeView(downloadPopupScrim);
    }
    downloadPopupScrim = null;
    downloadPopupSummary = null;
    downloadPopupTotalSpeed = null;
    downloadPopupCancelAll = null;
    downloadPopupList = null;
    downloadRowHolders.clear();
    downloadPopupOrder = Collections.emptyList();
  }

  void showDownloadQueuePopup() {
    if (frame == null || reader != null) return;
    DownloadService.QueueSnapshot snap = DownloadService.snapshot();
    if (snap == null || snap.items.isEmpty()) {
      hideDownloadQueuePopup();
      return;
    }
    if (downloadPopupScrim != null) frame.removeView(downloadPopupScrim);
    downloadRowHolders.clear();
    downloadPopupOrder = Collections.emptyList();
    downloadPopupOpen = true;

    int cardBg = dark ? 0xff222623 : 0xffffffff;
    int cardStroke = dark ? 0xff323834 : 0xffe2e6de;
    int dividerCol = dark ? 0xff2d332f : 0xffecefe8;
    int danger = dark ? 0xffff7b7b : 0xffc62828;

    FrameLayout scrim = new FrameLayout(this);
    scrim.setTag("download_queue_scrim");
    scrim.setBackgroundColor(dark ? 0x66000000 : 0x44000000);
    scrim.setClickable(true);
    scrim.setOnClickListener(v -> hideDownloadQueuePopup());

    LinearLayout card = col();
    card.setTag("download_queue_card");
    card.setClickable(true);
    GradientDrawable cardBgDr = new GradientDrawable();
    cardBgDr.setColor(cardBg);
    cardBgDr.setCornerRadius(dp(20));
    cardBgDr.setStroke(dp(1), cardStroke);
    card.setBackground(cardBgDr);
    card.setElevation(dp(16));
    card.setClipToOutline(true);

    LinearLayout header = col();
    header.setPadding(dp(18), dp(15), dp(14), dp(12));
    LinearLayout topRow = row();
    TextView titleView = label("다운로드 목록", 16, ink, true);
    weight(topRow, titleView);

    TextView cancelAll = label("전체 취소", 12, danger, true);
    cancelAll.setPadding(dp(11), dp(6), dp(11), dp(6));
    GradientDrawable cancelBg = new GradientDrawable();
    cancelBg.setColor((danger & 0x00ffffff) | ((dark ? 0x28 : 0x18) << 24));
    cancelBg.setCornerRadius(dp(12));
    cancelAll.setBackground(cancelBg);
    cancelAll.setOnClickListener(
        v -> {
          if (DownloadService.isRunning()) {
            dialog()
                .setTitle("다운로드 전체 취소")
                .setMessage("진행 중인 다운로드와 대기 목록을 모두 취소할까요?")
                .setPositiveButton(
                    "전체 취소",
                    (d, w) -> {
                      cancelLoadingBook();
                      hideDownloadQueuePopup();
                    })
                .setNegativeButton("계속 받기", null)
                .show();
          } else {
            hideDownloadQueuePopup();
          }
        });
    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
    clp.rightMargin = dp(6);
    topRow.addView(cancelAll, clp);

    TextView closeBtn = label("✕", 15, muted, true);
    closeBtn.setGravity(Gravity.CENTER);
    closeBtn.setOnClickListener(v -> hideDownloadQueuePopup());
    topRow.addView(closeBtn, dp(32), dp(32));
    header.addView(topRow, -1, -2);

    LinearLayout subRow = row();
    subRow.setPadding(0, dp(5), dp(4), 0);
    TextView summary = label("", 12, muted, false);
    one(summary);
    weight(subRow, summary);
    TextView totalSpeed = label("", 13, accent, true);
    one(totalSpeed);
    LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(-2, -2);
    splp.leftMargin = dp(8);
    subRow.addView(totalSpeed, splp);
    header.addView(subRow, -1, -2);
    card.addView(header, -1, -2);

    View div = new View(this);
    div.setBackgroundColor(dividerCol);
    card.addView(div, new LinearLayout.LayoutParams(-1, dp(1)));

    int screenW = getResources().getDisplayMetrics().widthPixels;
    int screenH = getResources().getDisplayMetrics().heightPixels;
    int screenWdp = getResources().getConfiguration().screenWidthDp;
    boolean wide = screenWdp >= 600;
    int maxListH = Math.max(dp(180), Math.min(dp(420), (int) (screenH * 0.56f)));

    ScrollView scroll =
        new ScrollView(this) {
          @Override
          protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxSpec = View.MeasureSpec.makeMeasureSpec(maxListH, View.MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, maxSpec);
          }
        };
    scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
    LinearLayout listBox = col();
    listBox.setPadding(0, dp(4), 0, dp(8));
    scroll.addView(listBox, new FrameLayout.LayoutParams(-1, -2));
    card.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

    int safeTop = 0;
    WindowInsetsCompat wi = ViewCompat.getRootWindowInsets(frame);
    if (wi != null) {
      Insets safe =
          Insets.max(
              wi.getInsets(
                  WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()),
              wi.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()));
      safeTop = safe.top;
    }
    int cardW = wide ? Math.min(dp(430), screenW - dp(32)) : Math.max(dp(260), screenW - dp(24));
    FrameLayout.LayoutParams cardLp =
        new FrameLayout.LayoutParams(
            cardW, -2, Gravity.TOP | (wide ? Gravity.START : Gravity.CENTER_HORIZONTAL));
    cardLp.topMargin = safeTop + dp(52);
    if (wide) cardLp.leftMargin = dp(16);
    scrim.addView(card, cardLp);
    frame.addView(scrim, new FrameLayout.LayoutParams(-1, -1));

    downloadPopupScrim = scrim;
    downloadPopupSummary = summary;
    downloadPopupTotalSpeed = totalSpeed;
    downloadPopupCancelAll = cancelAll;
    downloadPopupList = listBox;
    refreshDownloadQueuePopup();
  }

  private DownloadRowHolder createDownloadRow(DownloadService.ItemSnapshot item, boolean addDivider) {
    int dividerCol = dark ? 0xff2b312d : 0xfff0f2ec;
    int trackCol = dark ? 0xff2e3430 : 0xffe8ece4;
    LinearLayout wrap = col();
    if (addDivider) {
      View line = new View(this);
      line.setBackgroundColor(dividerCol);
      LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(-1, dp(1));
      llp.leftMargin = dp(16);
      llp.rightMargin = dp(16);
      wrap.addView(line, llp);
    }
    LinearLayout rowBox = col();
    rowBox.setPadding(dp(16), dp(11), dp(14), dp(11));

    LinearLayout line1 = row();
    TextView idx = label("", 11, muted, true);
    idx.setMinWidth(dp(22));
    LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(-2, -2);
    ilp.rightMargin = dp(4);
    line1.addView(idx, ilp);

    TextView title = label("", 14, ink, true);
    one(title);
    weight(line1, title);

    TextView speed = label("", 12, accent, true);
    one(speed);
    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-2, -2);
    rlp.leftMargin = dp(8);
    line1.addView(speed, rlp);

    TextView pct = label("", 12, ink, true);
    one(pct);
    LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
    plp.leftMargin = dp(7);
    line1.addView(pct, plp);

    TextView badge = label("", 11, muted, true);
    one(badge);
    badge.setPadding(dp(8), dp(2), dp(8), dp(2));
    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, -2);
    blp.leftMargin = dp(8);
    line1.addView(badge, blp);

    TextView cancelBtn = label("✕", 12, muted, true);
    cancelBtn.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(dp(26), dp(26));
    xlp.leftMargin = dp(4);
    line1.addView(cancelBtn, xlp);
    rowBox.addView(line1, -1, -2);

    LinearLayout barTrack = new LinearLayout(this);
    barTrack.setOrientation(LinearLayout.HORIZONTAL);
    barTrack.setWeightSum(100f);
    GradientDrawable trackBg = new GradientDrawable();
    trackBg.setColor(trackCol);
    trackBg.setCornerRadius(dp(2));
    barTrack.setBackground(trackBg);
    barTrack.setClipToOutline(true);
    View fill = new View(this);
    GradientDrawable fillBg = new GradientDrawable();
    fillBg.setColor(accent);
    fillBg.setCornerRadius(dp(2));
    fill.setBackground(fillBg);
    View empty = new View(this);
    barTrack.addView(fill, new LinearLayout.LayoutParams(0, -1, 0f));
    barTrack.addView(empty, new LinearLayout.LayoutParams(0, -1, 100f));
    LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, dp(4));
    barLp.topMargin = dp(7);
    rowBox.addView(barTrack, barLp);

    TextView meta = label("", 11, muted, false);
    one(meta);
    meta.setPadding(0, dp(5), 0, 0);
    rowBox.addView(meta, -1, -2);

    wrap.addView(rowBox, -1, -2);
    return new DownloadRowHolder(wrap, idx, title, speed, pct, badge, meta, cancelBtn, fill, empty);
  }

  void refreshDownloadQueuePopup() {
    if (!downloadPopupOpen || downloadPopupList == null) return;
    DownloadService.QueueSnapshot snap = DownloadService.snapshot();
    if (snap == null || snap.items.isEmpty()) {
      hideDownloadQueuePopup();
      return;
    }
    int danger = dark ? 0xffff7b7b : 0xffc62828;
    StringBuilder sum = new StringBuilder();
    if (snap.activeCount > 0) sum.append("받는 중 ").append(snap.activeCount);
    if (snap.queuedCount > 0) {
      if (sum.length() > 0) sum.append("  ·  ");
      sum.append("대기 ").append(snap.queuedCount);
    }
    if (snap.doneCount > 0 || sum.length() == 0) {
      if (sum.length() > 0) sum.append("  ·  ");
      sum.append("완료 ").append(snap.doneCount);
    }
    if (snap.failedCount > 0) sum.append("  ·  실패 ").append(snap.failedCount);
    downloadPopupSummary.setText(sum.toString());

    if (snap.running && !snap.totalSpeedText.isEmpty()) {
      downloadPopupTotalSpeed.setText(
          (snap.activeCount > 1 ? "총 " : "") + snap.totalSpeedText);
      downloadPopupTotalSpeed.setVisibility(View.VISIBLE);
    } else if (!snap.running) {
      downloadPopupTotalSpeed.setText("완료됨");
      downloadPopupTotalSpeed.setVisibility(View.VISIBLE);
    } else {
      downloadPopupTotalSpeed.setVisibility(View.GONE);
    }

    if (snap.running) {
      downloadPopupCancelAll.setText("전체 취소");
      downloadPopupCancelAll.setTextColor(danger);
      GradientDrawable bg = new GradientDrawable();
      bg.setColor((danger & 0x00ffffff) | ((dark ? 0x28 : 0x18) << 24));
      bg.setCornerRadius(dp(12));
      downloadPopupCancelAll.setBackground(bg);
    } else {
      downloadPopupCancelAll.setText("닫기");
      downloadPopupCancelAll.setTextColor(accent);
      GradientDrawable bg = new GradientDrawable();
      bg.setColor((accent & 0x00ffffff) | ((dark ? 0x24 : 0x16) << 24));
      bg.setCornerRadius(dp(12));
      downloadPopupCancelAll.setBackground(bg);
    }

    List<String> keys = new ArrayList<>(snap.items.size());
    for (DownloadService.ItemSnapshot it : snap.items) keys.add(it.outerUrl);
    if (!keys.equals(downloadPopupOrder)) {
      downloadPopupList.removeAllViews();
      downloadRowHolders.clear();
      for (int i = 0; i < snap.items.size(); i++) {
        DownloadService.ItemSnapshot it = snap.items.get(i);
        DownloadRowHolder h = createDownloadRow(it, i > 0);
        downloadPopupList.addView(h.root, -1, -2);
        downloadRowHolders.put(it.outerUrl, h);
      }
      downloadPopupOrder = keys;
    }

    for (int i = 0; i < snap.items.size(); i++) {
      DownloadService.ItemSnapshot it = snap.items.get(i);
      DownloadRowHolder h = downloadRowHolders.get(it.outerUrl);
      if (h == null) continue;
      h.idx.setText("#" + (i + 1));
      h.title.setText(it.title.isEmpty() ? "원격 책" : it.title);

      int pctVal = Math.max(0, Math.min(100, it.percent));
      LinearLayout.LayoutParams flp = (LinearLayout.LayoutParams) h.barFill.getLayoutParams();
      LinearLayout.LayoutParams elp = (LinearLayout.LayoutParams) h.barEmpty.getLayoutParams();
      if (flp.weight != pctVal) {
        flp.weight = pctVal;
        elp.weight = 100f - pctVal;
        h.barFill.setLayoutParams(flp);
        h.barEmpty.setLayoutParams(elp);
      }
      GradientDrawable fillDr = new GradientDrawable();
      fillDr.setCornerRadius(dp(2));
      if (it.state == DownloadService.STATE_FAILED) fillDr.setColor(danger);
      else if (it.state == DownloadService.STATE_DONE)
        fillDr.setColor((accent & 0x00ffffff) | 0x99000000);
      else fillDr.setColor(accent);
      h.barFill.setBackground(fillDr);

      if (it.state == DownloadService.STATE_DOWNLOADING) {
        h.title.setAlpha(1f);
        h.speed.setText(it.speedText.isEmpty() ? "연결 중" : it.speedText);
        h.speed.setVisibility(View.VISIBLE);
        h.pct.setText(pctVal + "%");
        h.pct.setVisibility(View.VISIBLE);
        h.badge.setVisibility(View.GONE);
        h.cancelBtn.setText("✕");
        h.cancelBtn.setTextColor(muted);
        h.cancelBtn.setVisibility(View.VISIBLE);
        final String targetUrl = it.url;
        h.cancelBtn.setOnClickListener(
            v -> {
              DownloadService.cancelItem(Main.this, targetUrl);
              refreshDownloadQueuePopup();
            });
        String sizePart =
            it.totalBytes > 0
                ? RemoteBooks.formatSize(it.doneBytes) + " / " + RemoteBooks.formatSize(it.totalBytes)
                : "파일 정보 확인 중…";
        h.meta.setText(sizePart + " · 받는 중");
        h.meta.setTextColor(muted);
      } else if (it.state == DownloadService.STATE_QUEUED) {
        h.title.setAlpha(0.92f);
        h.speed.setVisibility(View.GONE);
        h.pct.setVisibility(View.GONE);
        h.badge.setText("대기 중");
        h.badge.setTextColor(muted);
        GradientDrawable bbg = new GradientDrawable();
        bbg.setColor(dark ? 0xff2b312d : 0xffeef1ea);
        bbg.setCornerRadius(dp(9));
        h.badge.setBackground(bbg);
        h.badge.setVisibility(View.VISIBLE);
        h.cancelBtn.setText("✕");
        h.cancelBtn.setTextColor(muted);
        h.cancelBtn.setVisibility(View.VISIBLE);
        final String targetUrl = it.url;
        h.cancelBtn.setOnClickListener(
            v -> {
              DownloadService.cancelItem(Main.this, targetUrl);
              refreshDownloadQueuePopup();
            });
        h.meta.setText(pctVal > 0 ? "이어받기 대기 · " + pctVal + "%" : "순서 대기 중");
        h.meta.setTextColor(muted);
      } else if (it.state == DownloadService.STATE_DONE) {
        h.title.setAlpha(0.72f);
        h.speed.setVisibility(View.GONE);
        h.pct.setVisibility(View.GONE);
        h.badge.setText("✓ 완료");
        h.badge.setTextColor(accent);
        GradientDrawable bbg = new GradientDrawable();
        bbg.setColor((accent & 0x00ffffff) | ((dark ? 0x28 : 0x1a) << 24));
        bbg.setCornerRadius(dp(9));
        h.badge.setBackground(bbg);
        h.badge.setVisibility(View.VISIBLE);
        h.cancelBtn.setVisibility(View.GONE);
        h.meta.setText(
            (it.totalBytes > 0 ? RemoteBooks.formatSize(it.totalBytes) + " · " : "") + "저장 완료");
        h.meta.setTextColor(muted);
      } else {
        h.title.setAlpha(0.85f);
        h.speed.setVisibility(View.GONE);
        h.pct.setVisibility(View.GONE);
        h.badge.setText("실패");
        h.badge.setTextColor(danger);
        GradientDrawable bbg = new GradientDrawable();
        bbg.setColor((danger & 0x00ffffff) | ((dark ? 0x28 : 0x18) << 24));
        bbg.setCornerRadius(dp(9));
        h.badge.setBackground(bbg);
        h.badge.setVisibility(View.VISIBLE);
        h.cancelBtn.setText("↻");
        h.cancelBtn.setTextColor(accent);
        h.cancelBtn.setVisibility(View.VISIBLE);
        final String retryUrl = it.url;
        h.cancelBtn.setOnClickListener(
            v -> {
              DownloadService.setListener(downloadListener);
              if (DownloadService.retryItem(Main.this, retryUrl)) {
                activeDownloadSession = DownloadService.activeSessionId();
                loadingBook = true;
                refreshDownloadQueuePopup();
              }
            });
        h.meta.setText(it.errorText.isEmpty() ? "다운로드 실패" : it.errorText);
        h.meta.setTextColor(danger);
      }
    }
  }

  /** 읽기 화면에서 다음·이전 권을 내려받거나 여는 동안 상단에 진행 배너와 취소 버튼을 띄운다. */
  void updateReaderStatusBanner() {
    if (frame == null || reader == null) {
      hideReaderStatusBanner();
      return;
    }
    boolean waitingInReader =
        loadingBook && (DownloadService.isWaitingToOpen() || !DownloadService.isRunning());
    if (scanMessage.isEmpty() || !waitingInReader) {
      hideReaderStatusBanner();
      return;
    }
    if (readerStatusBar == null) {
      LinearLayout bar = row();
      bar.setClickable(true);
      GradientDrawable bgPill = new GradientDrawable();
      bgPill.setColor(0xe61c211e);
      bgPill.setCornerRadius(dp(18));
      bgPill.setStroke(dp(1), 0x33ffffff);
      bar.setBackground(bgPill);
      bar.setPadding(dp(14), dp(8), dp(8), dp(8));
      bar.setElevation(dp(6));
      TextView msg = label("", 13, 0xfff2f1e9, true);
      one(msg);
      msg.setMaxWidth(dp(280));
      weight(bar, msg);
      TextView cancelBtn = label("취소", 12, 0xffff8a80, true);
      cancelBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
      cancelBtn.setOnClickListener(v -> cancelLoadingBook());
      bar.addView(cancelBtn);
      int safeTop = 0;
      WindowInsetsCompat wi = ViewCompat.getRootWindowInsets(frame);
      if (wi != null) {
        Insets safe =
            Insets.max(
                wi.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()),
                wi.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()));
        safeTop = safe.top;
      }
      FrameLayout.LayoutParams lp =
          new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
      lp.topMargin = Math.max(dp(18), safeTop + dp(10));
      lp.leftMargin = dp(16);
      lp.rightMargin = dp(16);
      frame.addView(bar, lp);
      readerStatusBar = bar;
      readerStatusText = msg;
    }
    readerStatusText.setText(scanMessage);
    readerStatusBar.setVisibility(View.VISIBLE);
  }

  void hideReaderStatusBanner() {
    if (readerStatusBar != null) {
      if (frame != null) frame.removeView(readerStatusBar);
      readerStatusBar = null;
      readerStatusText = null;
    }
  }

  void library(boolean keep) {
    if (isDestroyed() || reader != null) return;
    if (keep) remember();
    int token = ++snapshotId;
    boolean hideTags = prefs.getBoolean("hideVolumeTags", true);
    boolean cloudAny = cloudFillOnAny();
    snapshots.execute(
        () -> {
          List<Library.Book> all = db.books();
          Set<String> downloaded = RemoteBooks.downloadedNames(this);
          List<Library.Source> remoteSrcs = db.remoteSources();
          Map<Long, Integer> sourceModes = new HashMap<>(remoteSrcs.size() * 2);
          for (Library.Source s : remoteSrcs) sourceModes.put(s.id, sourceMode(s.id, s.url));
          int fallbackMode = remoteOn() ? SOURCE_ON : SOURCE_HIDDEN;
          all.removeIf(
              x -> {
                if (!WebDav.isUrl(x.url)) return false;
                int mode = sourceModes.getOrDefault(x.source, fallbackMode);
                if (mode == SOURCE_HIDDEN) return true;
                return mode == SOURCE_CACHED_ONLY && !RemoteBooks.has(downloaded, x.url);
              });
          final List<Library.Book> visible = Order.deduplicateBooks(all, downloaded);
          Map<String, List<Library.Book>> sorted = new LinkedHashMap<>();
          for (int i = 0; i < visible.size(); i++) {
            Library.Book b = visible.get(i);
            sorted.computeIfAbsent(b.grp, k -> new ArrayList<>()).add(b);
          }
          Map<String, SeriesEntry> built = new LinkedHashMap<>(sorted.size() * 2);
          for (Map.Entry<String, List<Library.Book>> e : sorted.entrySet()) {
            List<Library.Book> group = e.getValue();
            Order.sortBooks(group);
            built.put(
                e.getKey(), new SeriesEntry(e.getKey(), group, hideTags, downloaded, cloudAny));
          }
          runOnUiThread(
              () -> {
                if (isDestroyed() || token != snapshotId) return;
                books = visible;
                groups = sorted;
                entries = built;
                entriesHideTags = hideTags;
                entriesCloudAny = cloudAny;
                if (reader == null) renderLibrary();
              });
        });
  }

  void renderLibrary() {
    int savedSettingsScroll = currentSettingsScrollY();
    settingsOverlay = null;
    if (dragController != null) {
      dragController.cancel();
      dragController = null;
    }
    grid = null;
    gridCovers = null;
    gridAdapter = null;
    gridVolumes = false;
    shelfList = null;
    sectionAdapter = null;
    scanBanner = null;
    boolean reopenDownloadPopup = downloadPopupOpen;
    downloadPopupScrim = null;
    downloadPopupSummary = null;
    downloadPopupTotalSpeed = null;
    downloadPopupCancelAll = null;
    downloadPopupList = null;
    downloadRowHolders.clear();
    downloadPopupOrder = Collections.emptyList();
    theme();
    ensureEntries();
    if (!groups.containsKey(selected)) selected = "";
    if (!selected.isEmpty() || currentSort() != SORT_CUSTOM) arrangeMode = false;
    frame.removeAllViews();
    root = col();
    ViewCompat.setOnApplyWindowInsetsListener(
        root,
        (view, windowInsets) -> {
          Insets safe =
              windowInsets.getInsets(
                  WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
          view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
          return windowInsets;
        });
    frame.addView(root, -1, -1);
    ViewCompat.requestApplyInsets(frame);
    LinearLayout bar = row();
    pad(bar, 10, 2);
    root.addView(bar, -1, dp(48));
    boolean showFilters = selected.isEmpty();
    View leftLead;
    if (!showFilters) {
      ToolsIcon backBtn = new ToolsIcon(this, "back", ink, "책장으로");
      bar.addView(backBtn, dp(44), dp(44));
      backBtn.setOnClickListener(
          w -> {
            detachDownloadAutoOpen();
            selected = "";
            renderNow(false);
          });
      leftLead = backBtn;
    } else {
      LinearLayout menuBtn = row();
      menuBtn.setMinimumHeight(dp(44));
      menuBtn.setPadding(dp(4), 0, dp(4), 0);
      menuBtn.setFocusable(true);
      menuBtn.setContentDescription("보기 및 책장 선택");
      TextView pill = label(filterLabel(), 14, bg, true);
      one(pill);
      pill.setGravity(Gravity.CENTER);
      pill.setMaxWidth(dp(168));
      pill.setPadding(dp(13), 0, dp(13), 0);
      pill.setBackground(shape(ink, 15));
      menuBtn.addView(pill, new LinearLayout.LayoutParams(-2, dp(30)));
      ToolsIcon chev = new ToolsIcon(this, "chevron_down", ink, "메뉴 열기");
      LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(22), dp(30));
      clp.leftMargin = dp(2);
      menuBtn.addView(chev, clp);
      menuBtn.setOnClickListener(w -> showLibraryMenu());
      bar.addView(menuBtn, new LinearLayout.LayoutParams(-2, dp(44)));
      leftLead = menuBtn;
    }
    FrameLayout statusSlot = new FrameLayout(this);
    scanBanner = label("", 12, accent, true);
    one(scanBanner);
    scanBanner.setOnClickListener(
        v -> {
          if (DownloadService.isRunning() || DownloadService.snapshot() != null) {
            toggleDownloadQueuePopup();
          }
        });
    FrameLayout.LayoutParams bannerLp =
        new FrameLayout.LayoutParams(-2, -2, Gravity.START | Gravity.CENTER_VERTICAL);
    bannerLp.leftMargin = dp(6);
    bannerLp.rightMargin = dp(6);
    statusSlot.addView(scanBanner, bannerLp);
    bar.addView(statusSlot, new LinearLayout.LayoutParams(0, dp(36), 1));
    styleScanBanner(effectiveBannerText());
    boolean showArrange = showFilters && currentSort() == SORT_CUSTOM;
    leftLead.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
    int iconW = showArrange ? 40 : 42;
    int available =
        dp(getResources().getConfiguration().screenWidthDp - 20 - (showArrange ? iconW : 0))
            - leftLead.getMeasuredWidth();
    boolean showSearch = available >= dp(iconW * 4), showAdd = available >= dp(iconW * 3);
    if (showSearch) icon(bar, "search", "책 검색", ink, this::searchLibrary);
    if (showFilters) {
      int curSort = currentSort();
      boolean curDesc = currentSortDesc();
      icon(
          bar,
          curDesc ? "sort_desc" : "sort_asc",
          "정렬 · " + sortLabel(curSort, curDesc),
          ink,
          this::pickSort);
    }
    if (showArrange) {
      ToolsIcon arrBtn =
          new ToolsIcon(
              this,
              arrangeMode ? "check" : "arrange",
              arrangeMode ? bg : ink,
              arrangeMode ? "배치 완료" : "배치 모드");
      if (arrangeMode) arrBtn.setBackground(shape(accent, 22));
      bar.addView(arrBtn, dp(42), dp(44));
      arrBtn.setOnClickListener(
          w -> {
            arrangeMode = !arrangeMode;
            renderNow(true);
          });
    }
    if (showAdd) icon(bar, "add", "책 추가", ink, this::addMenu);
    icon(bar, "settings", "설정", ink, this::settings);
    FrameLayout body = new FrameLayout(this);
    root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
    LinearLayout pane = col();
    SwipeRefreshLayout pull = new SwipeRefreshLayout(this);
    body.addView(pull, -1, -1);
    pull.addView(pane, -1, -1);
    pull.setColorSchemeColors(accent);
    pull.setProgressBackgroundColorSchemeColor(surface);
    pull.setEnabled(!arrangeMode);
    pull.setOnChildScrollUpCallback(
        (parent, child) ->
            (grid != null && grid.canScrollVertically(-1))
                || (shelfList != null && shelfList.canScrollVertically(-1)));
    pull.setOnRefreshListener(
        () -> {
          if (!refreshSources(true)) pull.setRefreshing(false);
        });
    pull.setRefreshing(!scanning.isEmpty());
    floatingResumeVisible = false;
    if (selected.isEmpty()) libraryPane(pane, body);
    else detailPane(pane);
    if (settingsPage == SETTINGS_LIBRARY
        || settingsPage == SETTINGS_REMOTE
        || settingsPage == SETTINGS_BOOK_MANAGE
        || settingsPage == SETTINGS_VOLUME_PICKER) {
      showSettingsPage(settingsPage, savedSettingsScroll);
    } else if (reopenDownloadPopup) {
      showDownloadQueuePopup();
    }
  }

  void searchLibrary() {
    input(
        "책 검색",
        query,
        s -> {
          query = s;
          selected = "";
          gridIndex = gridOffset = 0;
          renderNow(false);
        });
  }

  int groupRating(String grp) {
    SeriesEntry e = entries.get(grp);
    if (e != null) return e.rating;
    List<Library.Book> g = groups.get(grp);
    if (g != null) {
      int r = 0;
      for (Library.Book b : g) r = Math.max(r, b.rating);
      return Math.max(0, Math.min(5, r));
    }
    return db != null ? db.groupRating(grp) : 0;
  }

  String seriesDisplayName(String grp, List<Library.Book> group) {
    SeriesEntry e = entries.get(grp);
    if (e != null) return e.displayTitle;
    return Order.bestSeriesTitle(group, prefs.getBoolean("hideVolumeTags", true));
  }

  String volumeTitle(Library.Book b) {
    SeriesEntry e = entries.get(b.grp);
    String seriesName =
        e != null
            ? e.displayTitle
            : (groups.containsKey(b.grp)
                ? Order.bestSeriesTitle(groups.get(b.grp), prefs.getBoolean("hideVolumeTags", true))
                : shelfTitle(b.series));
    return Order.volumeDisplayTitle(
        seriesName, b.title, b.comicNumber, prefs.getBoolean("hideVolumeTags", true));
  }

  void libraryPane(LinearLayout pane, FrameLayout host) {
    Library.Book recent = null;
    if (!arrangeMode && filter == 0 && query.isEmpty() && showFloatingResume() && !resumeDismissed) {
      for (int i = 0; i < books.size(); i++) {
        Library.Book b = books.get(i);
        boolean inProgress = !b.done || (b.pages > 1 && b.page < b.pages - 1);
        if (b.opened > 0
            && inProgress
            && (recent == null || b.opened > recent.opened)
            && (shelf.isEmpty() || shelf.equals(b.shelf))) recent = b;
      }
    }
    List<SeriesEntry> list = new ArrayList<>(entries.size());
    String q = query.toLowerCase(Locale.ROOT);
    for (SeriesEntry entry : entries.values()) {
      if (entry.matches(shelf, filter, q)) list.add(entry);
    }
    int sort = currentSort();
    boolean desc = currentSortDesc();
    boolean byRating = groupByRating();
    list.sort(
        (a, b) -> {
          int n;
          if (sort == SORT_TITLE) {
            n = Order.natural(a.displayTitle, b.displayTitle);
            return desc ? -n : n;
          } else if (sort == SORT_CUSTOM) {
            int oa = a.customOrder > 0 ? a.customOrder : Integer.MAX_VALUE;
            int ob = b.customOrder > 0 ? b.customOrder : Integer.MAX_VALUE;
            n = Integer.compare(oa, ob);
            if (n == 0) n = Order.natural(a.displayTitle, b.displayTitle);
            return desc ? -n : n;
          } else {
            long oa = sort == SORT_RECENT ? a.maxOpened : a.maxId;
            long ob = sort == SORT_RECENT ? b.maxOpened : b.maxId;
            n = Long.compare(oa, ob);
            if (desc) n = -n;
            return n == 0 ? Order.natural(a.displayTitle, b.displayTitle) : n;
          }
        });
    if (!query.isEmpty()) {
      LinearLayout searchBar = row();
      pad(searchBar, 18, 2);
      searchBar.setMinimumHeight(dp(38));
      TextView qText = label("‘" + query + "’ 검색 결과", 13, muted, true);
      one(qText);
      searchBar.addView(qText);
      TextView qCount = label(String.valueOf(list.size()), 14, countAccentColor(), true);
      LinearLayout.LayoutParams qcp = new LinearLayout.LayoutParams(-2, -2);
      qcp.leftMargin = dp(6);
      if (showShelfCount()) searchBar.addView(qCount, qcp);
      View sp = new View(this);
      searchBar.addView(sp, new LinearLayout.LayoutParams(0, 0, 1));
      TextView clearBtn =
          action(
              "검색 해제",
              () -> {
                query = "";
                renderNow(true);
              });
      clearBtn.setMinHeight(dp(36));
      pad(clearBtn, 8, 4);
      searchBar.addView(clearBtn);
      pane.addView(searchBar, -1, LinearLayout.LayoutParams.WRAP_CONTENT);
    }
    if (list.isEmpty()) {
      LinearLayout empty = col();
      empty.setGravity(Gravity.CENTER);
      pad(empty, 20, 12);
      pane.addView(empty, -1, -1);
      TextView msg = label(books.isEmpty() ? "첫 만화를 책장에 담으세요" : "표시할 작품이 없습니다", 20, ink, true);
      pad(msg, 0, 18);
      empty.addView(msg);
      if (books.isEmpty()) {
        TextView btn = action("책 추가", this::addMenu);
        btn.setTextColor(bg);
        btn.setBackground(shape(ink, 24));
        empty.addView(btn);
      }
      return;
    }
    floatingResumeVisible = recent != null;
    if (byRating) {
      @SuppressWarnings("unchecked")
      List<CoverItem>[] buckets = new List[6];
      for (int i = 0; i < list.size(); i++) {
        SeriesEntry e = list.get(i);
        if (buckets[e.rating] == null) buckets[e.rating] = new ArrayList<>();
        buckets[e.rating].add(new CoverItem(e.rep, e.displayTitle, e.subtitleNoStar, e.remoteState));
      }
      List<StarSection> sections = new ArrayList<>(6);
      for (int r = 5; r >= 0; r--) {
        if (buckets[r] != null && !buckets[r].isEmpty()) {
          sections.add(new StarSection(r, buckets[r]));
        }
      }
      starSectionList(pane, sections, true);
    } else {
      LinearLayout flatHeader = row();
      pad(flatHeader, 18, 4);
      View leftSpace = new View(this);
      flatHeader.addView(leftSpace, new LinearLayout.LayoutParams(0, 0, 1));
      TextView sortText = label(sortLabel(sort, desc), 13, muted, true);
      sortText.setOnClickListener(v -> pickSort());
      flatHeader.addView(sortText);
      TextView countText = label(String.valueOf(list.size()), 14, countAccentColor(), true);
      LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
      clp.leftMargin = dp(7);
      if (showShelfCount()) flatHeader.addView(countText, clp);
      pane.addView(flatHeader, -1, LinearLayout.LayoutParams.WRAP_CONTENT);

      List<CoverItem> covers = new ArrayList<>(list.size());
      for (int i = 0; i < list.size(); i++) {
        SeriesEntry e = list.get(i);
        covers.add(new CoverItem(e.rep, e.displayTitle, e.subtitleWithStar, e.remoteState));
      }
      if (sort == SORT_CUSTOM) {
        List<StarSection> flat = new ArrayList<>(1);
        flat.add(new StarSection(-1, covers));
        starSectionList(pane, flat, false);
      } else {
        coverGrid(pane, covers, false);
      }
    }
    if (recent != null) addFloatingResume(host, recent);
  }

  void addFloatingResume(FrameLayout host, final Library.Book recent) {
    final LinearLayout bar = row();
    GradientDrawable bgShape = new GradientDrawable();
    bgShape.setCornerRadius(dp(18));
    if (dark) {
      bgShape.setColor(0xf22d322e);
      bgShape.setStroke(dp(1), 0x2cf2f1e9);
    } else {
      bgShape.setColor(0xee222822);
    }
    bar.setBackground(bgShape);
    bar.setElevation(dp(8));
    bar.setPadding(dp(14), dp(11), dp(14), dp(11));

    ImageView small = new ImageView(this);
    small.setScaleType(ImageView.ScaleType.CENTER_CROP);
    small.setBackgroundColor(0x28ffffff);
    small.setOutlineProvider(
        new ViewOutlineProvider() {
          @Override
          public void getOutline(View view, Outline outline) {
            outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(5));
          }
        });
    small.setClipToOutline(true);
    bar.addView(small, dp(34), dp(46));
    loadCover(small, recent);

    LinearLayout tx = col();
    tx.setPadding(dp(12), 0, dp(10), 0);
    weight(bar, tx);
    LinearLayout meta = row();
    meta.addView(label("이어 읽기", 11, 0xffa6c8af, true));
    meta.addView(label("  ·  " + (recent.page + 1) + " / " + recent.pages, 11, 0xb8f2f1e9, false));
    tx.addView(meta);
    TextView name = label(volumeTitle(recent), 14, 0xfff5f5f0, true);
    one(name);
    name.setPadding(0, dp(3), 0, 0);
    tx.addView(name);

    ToolsIcon play = new ToolsIcon(this, "play", 0xfff5f5f0, "이어 읽기");
    play.setBackground(shape(0x24ffffff, 15));
    bar.addView(play, dp(30), dp(30));

    boolean wide = getResources().getConfiguration().screenWidthDp >= 520;
    FrameLayout.LayoutParams lp =
        new FrameLayout.LayoutParams(
            wide ? dp(372) : FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
    lp.setMargins(dp(16), 0, dp(16), dp(14));
    host.addView(bar, lp);

    final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
    final int dismissDist = dp(76);
    final float flingVelocity = dp(420);
    bar.setOnTouchListener(
        new View.OnTouchListener() {
          float downRawX, downRawY;
          boolean dragging, dismissed;
          VelocityTracker vt;

          void recycleTracker() {
            if (vt != null) {
              vt.recycle();
              vt = null;
            }
          }

          @Override
          public boolean onTouch(View v, MotionEvent e) {
            if (dismissed) return true;
            switch (e.getActionMasked()) {
              case MotionEvent.ACTION_DOWN:
                downRawX = e.getRawX();
                downRawY = e.getRawY();
                dragging = false;
                recycleTracker();
                vt = VelocityTracker.obtain();
                vt.addMovement(e);
                return true;
              case MotionEvent.ACTION_MOVE:
                if (vt != null) vt.addMovement(e);
                float dx = e.getRawX() - downRawX;
                float dy = e.getRawY() - downRawY;
                if (!dragging && Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                  dragging = true;
                  ViewParent p = v.getParent();
                  if (p != null) p.requestDisallowInterceptTouchEvent(true);
                }
                if (dragging) {
                  v.setTranslationX(dx);
                  v.setAlpha(Math.max(0.15f, 1f - Math.abs(dx) / dp(180)));
                }
                return true;
              case MotionEvent.ACTION_UP:
                float upDx = e.getRawX() - downRawX;
                float vx = 0f;
                if (vt != null) {
                  vt.addMovement(e);
                  vt.computeCurrentVelocity(1000);
                  vx = vt.getXVelocity();
                }
                recycleTracker();
                if (!dragging) {
                  open(recent);
                  return true;
                }
                boolean fastFling =
                    Math.abs(vx) >= flingVelocity && Math.abs(upDx) > dp(24) && (vx * upDx > 0);
                if (Math.abs(upDx) >= dismissDist || fastFling) {
                  dismissed = true;
                  resumeDismissed = true;
                  floatingResumeVisible = false;
                  float targetX =
                      (upDx >= 0 ? 1f : -1f) * Math.max(dp(380), host.getWidth() + dp(40));
                  v.animate()
                      .translationX(targetX)
                      .alpha(0f)
                      .setDuration(180)
                      .setInterpolator(new DecelerateInterpolator())
                      .withEndAction(
                          () -> {
                            host.removeView(v);
                            if (shelfList != null) shelfList.setPadding(0, dp(2), 0, dp(22));
                            if (grid != null && !Boolean.TRUE.equals(grid.getTag()))
                              grid.setPadding(dp(18), dp(3), dp(18), dp(22));
                          })
                      .start();
                } else {
                  v.animate().translationX(0f).alpha(1f).setDuration(160).start();
                }
                return true;
              case MotionEvent.ACTION_CANCEL:
                recycleTracker();
                if (dragging) v.animate().translationX(0f).alpha(1f).setDuration(160).start();
                return true;
            }
            return false;
          }
        });
  }

  static final class CoverItem {
    final Library.Book book;
    final String title;
    final CharSequence subtitle;
    int remoteState;

    CoverItem(Library.Book book, String title, CharSequence subtitle) {
      this(book, title, subtitle, REMOTE_NONE);
    }

    CoverItem(Library.Book book, String title, CharSequence subtitle, int remoteState) {
      this.book = book;
      this.title = title;
      this.subtitle = subtitle;
      this.remoteState = remoteState;
    }
  }

  static final class StarSection {
    final int rating;
    final List<CoverItem> items;

    StarSection(int rating, List<CoverItem> items) {
      this.rating = rating;
      this.items = items;
    }
  }

  static final class SectionRow {
    final boolean header;
    final int rating, count, secIndex, startItemIndex;
    final List<CoverItem> items;

    SectionRow(int secIndex, int rating, int count) {
      this.header = true;
      this.secIndex = secIndex;
      this.startItemIndex = -1;
      this.rating = rating;
      this.count = count;
      this.items = Collections.emptyList();
    }

    SectionRow(int secIndex, int startItemIndex, List<CoverItem> items) {
      this.header = false;
      this.secIndex = secIndex;
      this.startItemIndex = startItemIndex;
      this.rating = -1;
      this.count = items.size();
      this.items = items;
    }
  }

  static final class TileHolder {
    final LinearLayout root;
    final ImageView img;
    final TextView name, sub;
    CoverItem item;
    int secIndex = -1, itemIndex = -1;
    int boundRemoteState = -1, boundRemoteThemeHash;
    ObjectAnimator wiggle;

    TileHolder(LinearLayout root, ImageView img, TextView name, TextView sub) {
      this.root = root;
      this.img = img;
      this.name = name;
      this.sub = sub;
    }

    void stopWiggle() {
      if (wiggle != null) {
        wiggle.cancel();
        wiggle = null;
      }
      if (root.getRotation() != 0f) root.setRotation(0f);
    }

    void syncWiggle(boolean active, long seed) {
      if (!active) {
        stopWiggle();
        return;
      }
      if (wiggle != null && wiggle.isRunning()) return;
      stopWiggle();
      float deg = (seed % 2 == 0) ? 1.55f : -1.55f;
      wiggle = ObjectAnimator.ofFloat(root, View.ROTATION, -deg, deg);
      wiggle.setDuration(130 + (Math.abs(seed) % 35));
      wiggle.setRepeatCount(ValueAnimator.INFINITE);
      wiggle.setRepeatMode(ValueAnimator.REVERSE);
      wiggle.setInterpolator(new AccelerateDecelerateInterpolator());
      wiggle.setStartDelay(Math.abs(seed * 29) % 110);
      wiggle.start();
    }
  }

  /**
   * 사용자 정의 정렬에서 작품을 드래그해 순서를 바꾼다.
   * 별점순 표시하기가 켜져 있으면 같은 별점 섹션 안에서만 이동할 수 있다.
   */
  boolean reorderCustomSection(int fromSec, int fromIdx, int toSec, int toIdx) {
    if (sectionAdapter == null) return false;
    if (fromSec != toSec) return false;
    if (fromSec < 0 || fromSec >= sectionAdapter.sections.size()) return false;
    StarSection sec = sectionAdapter.sections.get(fromSec);
    if (fromIdx < 0
        || fromIdx >= sec.items.size()
        || toIdx < 0
        || toIdx >= sec.items.size()
        || fromIdx == toIdx) return false;
    CoverItem moved = sec.items.remove(fromIdx);
    sec.items.add(toIdx, moved);
    persistSectionCustomOrder(sec);
    sectionAdapter.rebuildRowsOnly();
    sectionAdapter.notifyDataSetChanged();
    return true;
  }

  void persistSectionCustomOrder(StarSection sec) {
    // 아직 customOrder가 0이거나 중복된 슬롯이 있으면 전체 시리즈에 1..N 고유 슬롯을 먼저 부여한다.
    List<SeriesEntry> all = new ArrayList<>(entries.values());
    boolean needsInit = false;
    Set<Integer> seenOrders = new HashSet<>(all.size() * 2);
    for (int i = 0; i < all.size(); i++) {
      int order = all.get(i).customOrder;
      if (order <= 0 || !seenOrders.add(order)) {
        needsInit = true;
        break;
      }
    }
    Map<String, Integer> dbUpdates = new LinkedHashMap<>();
    if (needsInit) {
      all.sort(
          (a, b) -> {
            int oa = a.customOrder > 0 ? a.customOrder : Integer.MAX_VALUE;
            int ob = b.customOrder > 0 ? b.customOrder : Integer.MAX_VALUE;
            int d = Integer.compare(oa, ob);
            return d == 0 ? Order.natural(a.displayTitle, b.displayTitle) : d;
          });
      for (int i = 0; i < all.size(); i++) {
        SeriesEntry e = all.get(i);
        int pos = i + 1;
        if (e.customOrder != pos) {
          e.customOrder = pos;
          for (Library.Book b : e.books) b.customOrder = pos;
          dbUpdates.put(e.grp, pos);
        }
      }
    }
    // 이 섹션이 보유한 슬롯 번호들만 새 시각 순서대로 재배정해 다른 별점 섹션의 순서를 보존한다.
    int count = sec.items.size();
    int[] slots = new int[count];
    for (int i = 0; i < count; i++) {
      SeriesEntry e = entries.get(sec.items.get(i).book.grp);
      slots[i] = e != null && e.customOrder > 0 ? e.customOrder : (i + 1);
    }
    Arrays.sort(slots);
    boolean desc = currentSortDesc();
    for (int i = 0; i < count; i++) {
      int assigned = desc ? slots[count - 1 - i] : slots[i];
      String grp = sec.items.get(i).book.grp;
      SeriesEntry e = entries.get(grp);
      if (e != null) {
        e.customOrder = assigned;
        for (Library.Book b : e.books) b.customOrder = assigned;
      }
      dbUpdates.put(grp, assigned);
    }
    if (!dbUpdates.isEmpty() && db != null) {
      final Map<String, Integer> batch = new LinkedHashMap<>(dbUpdates);
      worker.execute(() -> db.saveCustomOrders(batch));
    }
  }

  final class StarSectionAdapter extends BaseAdapter {
    final List<StarSection> sections;
    final boolean showHeaders;
    final List<SectionRow> rows = new ArrayList<>();
    final int padH = dp(18), padTop = dp(6), padBottom = dp(12), spacing = dp(14);
    int widthDp;
    int availablePx;
    int cols = 3;
    int tileWidthPx;
    int coverHeightPx;
    int fitCoverHeightPx;
    long draggedBookId = -1;

    StarSectionAdapter(
        List<StarSection> sections, boolean showHeaders, int widthDp, int availablePx) {
      this.sections = sections;
      this.showHeaders = showHeaders;
      this.widthDp = widthDp;
      this.availablePx = availablePx;
      rebuild();
    }

    void setThumbWidthDp(int newWidthDp) {
      if (this.widthDp == newWidthDp) return;
      this.widthDp = newWidthDp;
      int oldCols = cols;
      int oldCoverH = coverHeightPx;
      fitCoverHeightPx = 0;
      rebuild();
      if (cols != oldCols || Math.abs(coverHeightPx - oldCoverH) >= 2) {
        notifyDataSetChanged();
      }
    }

    void setAvailableWidth(int newAvailablePx) {
      if (newAvailablePx <= 0 || this.availablePx == newAvailablePx) return;
      this.availablePx = newAvailablePx;
      fitCoverHeightPx = 0;
      rebuild();
      notifyDataSetChanged();
    }

    int effectiveCoverHeightPx() {
      return fitCoverHeightPx > 0 && fitCoverHeightPx < coverHeightPx ? fitCoverHeightPx : coverHeightPx;
    }

    int effectiveSidePaddingPx() {
      int h = effectiveCoverHeightPx();
      if (h >= coverHeightPx) return 0;
      return Math.max(0, (tileWidthPx - (int) (h / 1.42f)) / 2);
    }

    void fitTwoRows(ListView listView) {
      if (listView.getWidth() <= 0 || listView.getHeight() <= 0) return;
      if (sections.size() > 1 || rows.size() > 3) {
        if (fitCoverHeightPx != 0) {
          fitCoverHeightPx = 0;
          notifyDataSetChanged();
        }
        return;
      }
      int bookRows = 0;
      int headerRows = 0;
      for (SectionRow r : rows) {
        if (r.header) headerRows++;
        else bookRows++;
      }
      int target = 0;
      if (bookRows > 0 && bookRows <= 2 && sections.size() <= 1) {
        int headerH = 0;
        int maxExtraH = 0;
        for (int i = 0; i < listView.getChildCount(); i++) {
          View child = listView.getChildAt(i);
          if (Integer.valueOf(0).equals(child.getTag())) {
            headerH += child.getHeight();
          } else if (child.getTag() instanceof TileHolder[]) {
            TileHolder[] hs = (TileHolder[]) child.getTag();
            for (TileHolder h : hs) {
              if (h != null && h.item != null && h.img.getHeight() > 0) {
                maxExtraH = Math.max(maxExtraH, child.getHeight() - h.img.getHeight());
              }
            }
          }
        }
        if (maxExtraH <= 0 || (headerRows > 0 && headerH <= 0)) return;
        int avail = listView.getHeight() - listView.getPaddingTop() - listView.getPaddingBottom() - headerH;
        int need = bookRows * (coverHeightPx + maxExtraH);
        if (need > avail && avail > 0) {
          int fit = avail / bookRows - maxExtraH;
          target = Math.max(dp(80), Math.min(coverHeightPx, fit));
          if (target >= coverHeightPx) target = 0;
        }
      }
      if (target != fitCoverHeightPx) {
        fitCoverHeightPx = target;
        notifyDataSetChanged();
        if (bookRows <= 2 && sections.size() <= 1) listView.setSelectionFromTop(0, 0);
      }
    }

    void rebuild() {
      int usable = Math.max(dp(120), availablePx - padH * 2);
      int desired = dp(widthDp);
      cols = Math.max(1, (usable + spacing) / Math.max(1, desired + spacing));
      tileWidthPx = Math.max(dp(60), (usable - spacing * (cols - 1)) / cols);
      coverHeightPx = (int) (tileWidthPx * 1.42f);
      rebuildRowsOnly();
    }

    void rebuildRowsOnly() {
      rows.clear();
      for (int s = 0; s < sections.size(); s++) {
        StarSection sec = sections.get(s);
        if (showHeaders) rows.add(new SectionRow(s, sec.rating, sec.items.size()));
        for (int i = 0; i < sec.items.size(); i += cols) {
          rows.add(
              new SectionRow(
                  s, i, new ArrayList<>(sec.items.subList(i, Math.min(i + cols, sec.items.size())))));
        }
      }
    }

    public int getViewTypeCount() {
      return 2;
    }

    public int getItemViewType(int pos) {
      return rows.get(pos).header ? 0 : 1;
    }

    public int getCount() {
      return rows.size();
    }

    public Object getItem(int pos) {
      return rows.get(pos);
    }

    public long getItemId(int pos) {
      return pos;
    }

    public boolean isEnabled(int pos) {
      return false;
    }

    public View getView(int pos, View recycled, ViewGroup parent) {
      SectionRow rowData = rows.get(pos);
      if (rowData.header) {
        LinearLayout hdr =
            recycled instanceof LinearLayout && Integer.valueOf(0).equals(recycled.getTag())
                ? (LinearLayout) recycled
                : col();
        if (hdr.getChildCount() == 0) {
          hdr.setTag(0);
          View divider = new View(Main.this);
          divider.setBackgroundColor(surface);
          LinearLayout.LayoutParams dpLine = new LinearLayout.LayoutParams(-1, dp(1));
          dpLine.setMargins(padH, padTop, padH, dp(8));
          hdr.addView(divider, dpLine);
          LinearLayout line = row();
          pad(line, 18, 4);
          TextView starText = label("", 18, ink, true);
          weight(line, starText);
          TextView sortText = label("", 13, muted, true);
          sortText.setPadding(dp(6), dp(4), dp(7), dp(4));
          sortText.setOnClickListener(v -> pickSort());
          line.addView(sortText);
          TextView countText = label("", 14, countAccentColor(), true);
          line.addView(countText);
          hdr.addView(line);
        }
        hdr.getChildAt(0).setVisibility(pos == 0 ? View.GONE : View.VISIBLE);
        LinearLayout line = (LinearLayout) hdr.getChildAt(1);
        ((TextView) line.getChildAt(0)).setText(styledStars(rowData.rating));
        TextView sortText = (TextView) line.getChildAt(1);
        if (pos == 0) {
          sortText.setText(sortLabel(currentSort(), currentSortDesc()));
          sortText.setVisibility(View.VISIBLE);
        } else {
          sortText.setVisibility(View.GONE);
        }
        TextView countText = (TextView) line.getChildAt(2);
        countText.setTextColor(countAccentColor());
        countText.setText(String.valueOf(rowData.count));
        countText.setVisibility(showShelfCount() ? View.VISIBLE : View.GONE);
        return hdr;
      }
      LinearLayout rowView;
      TileHolder[] holders;
      if (recycled instanceof LinearLayout && recycled.getTag() instanceof TileHolder[]) {
        rowView = (LinearLayout) recycled;
        holders = (TileHolder[]) rowView.getTag();
      } else {
        rowView = row();
        rowView.setGravity(Gravity.TOP);
        rowView.setPadding(padH, padTop, padH, padBottom);
        rowView.setClipChildren(false);
        rowView.setClipToPadding(false);
        holders = null;
      }
      if (holders == null || holders.length != cols) {
        if (holders != null) for (TileHolder old : holders) old.stopWiggle();
        rowView.removeAllViews();
        holders = new TileHolder[cols];
        for (int c = 0; c < cols; c++) {
          LinearLayout tile = col();
          ImageView img = new ImageView(Main.this);
          img.setBackgroundColor(surface);
          img.setScaleType(coverScaleType());
          tile.addView(img, new LinearLayout.LayoutParams(-1, coverHeightPx));
          TextView name = label("", 15, ink, true);
          one(name);
          name.setPadding(0, dp(8), 0, dp(3));
          tile.addView(name);
          TextView sub = label("", 12, muted, false);
          one(sub);
          tile.addView(sub);
          TileHolder h = new TileHolder(tile, img, name, sub);
          tile.setOnClickListener(
              v -> {
                if (arrangeMode || h.item == null) return;
                remember();
                detachDownloadAutoOpen();
                volumeIndex = volumeOffset = 0;
                selected = h.item.book.grp;
                renderNow(false);
              });
          tile.setOnLongClickListener(
              v -> {
                if (arrangeMode || h.item == null) return false;
                manage(h.item.book);
                return true;
              });
          LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
          if (c > 0) lp.leftMargin = spacing;
          rowView.addView(tile, lp);
          holders[c] = h;
        }
        rowView.setTag(holders);
      }
      for (int c = 0; c < cols; c++) {
        TileHolder h = holders[c];
        if (c < rowData.items.size()) {
          CoverItem item = rowData.items.get(c);
          h.item = item;
          h.secIndex = rowData.secIndex;
          h.itemIndex = rowData.startItemIndex + c;
          if (h.root.getVisibility() != View.VISIBLE) h.root.setVisibility(View.VISIBLE);
          h.root.setClickable(!arrangeMode);
          h.root.setLongClickable(!arrangeMode);
          int coverH = effectiveCoverHeightPx();
          int side = effectiveSidePaddingPx();
          if (h.root.getPaddingLeft() != side) h.root.setPadding(side, 0, side, 0);
          ViewGroup.LayoutParams lp = h.img.getLayoutParams();
          if (lp.height != coverH) {
            lp.height = coverH;
            h.img.setLayoutParams(lp);
          }
          ImageView.ScaleType st = coverScaleType();
          if (h.img.getScaleType() != st) h.img.setScaleType(st);
          loadCover(h.img, item.book);
          h.name.setText(item.title);
          h.sub.setText(item.subtitle);
          remoteMark(h, item.remoteState);
          boolean isDragged = arrangeMode && item.book.id == draggedBookId;
          h.root.setAlpha(isDragged ? 0.16f : 1f);
          h.syncWiggle(arrangeMode && !isDragged, item.book.id + c);
        } else {
          h.item = null;
          h.secIndex = -1;
          h.itemIndex = -1;
          h.stopWiggle();
          if (h.root.getVisibility() != View.INVISIBLE) h.root.setVisibility(View.INVISIBLE);
        }
      }
      return rowView;
    }
  }

  /** 갤럭시 앱 서랍 스타일 꾹 눌러 드래그 배치 컨트롤러 (흔들림 + 부유 고스트 + 가장자리 자동 스크롤 + 슬라이드 스왑). */
  final class ShelfDragController implements View.OnTouchListener {
    final ListView listView;
    final StarSectionAdapter adapter;
    final int touchSlop = ViewConfiguration.get(Main.this).getScaledTouchSlop();
    final DecelerateInterpolator decel = new DecelerateInterpolator();
    final int[] loc = new int[2];
    final int[] frameLoc = new int[2];
    boolean dragging;
    int dragSec = -1, dragIdx = -1;
    long dragBookId = -1;
    float downX, downY, downRawX, downRawY, lastRawX, lastRawY;
    float ghostStartX, ghostStartY;
    ImageView ghost;
    Bitmap ghostBitmap;
    Runnable longPressTask;
    int autoScrollSpeed;
    final Runnable autoScrollTask =
        new Runnable() {
          public void run() {
            if (!dragging || autoScrollSpeed == 0) return;
            listView.scrollListBy(autoScrollSpeed);
            checkSwap(lastRawX, lastRawY);
            handler.postDelayed(this, 16);
          }
        };

    ShelfDragController(ListView listView, StarSectionAdapter adapter) {
      this.listView = listView;
      this.adapter = adapter;
    }

    TileHolder findTileAt(float rawX, float rawY) {
      listView.getLocationOnScreen(loc);
      int listLeft = loc[0], listTop = loc[1];
      for (int i = 0; i < listView.getChildCount(); i++) {
        View child = listView.getChildAt(i);
        if (!(child.getTag() instanceof TileHolder[])) continue;
        int rowLeft = listLeft + child.getLeft();
        int rowTop = listTop + child.getTop();
        TileHolder[] holders = (TileHolder[]) child.getTag();
        for (int c = 0; c < holders.length; c++) {
          TileHolder h = holders[c];
          if (h.item == null || h.root.getVisibility() != View.VISIBLE) continue;
          int left = rowLeft + h.root.getLeft();
          int top = rowTop + h.root.getTop();
          int right = rowLeft + h.root.getRight();
          int bottom = rowTop + h.root.getBottom();
          if (rawX >= left && rawX <= right && rawY >= top && rawY <= bottom) {
            return h;
          }
        }
      }
      return null;
    }

    /**
     * 드래그 중 현재 손가락 좌표가 같은 섹션(dragSec)의 어느 슬롯에 해당하는지 계산한다.
     * - 애니메이션 중인 translationX/Y가 아닌 고정 레이아웃 좌표로 판정해 앞→뒤 이동 시 되튕김(핑퐁)을 막는다.
     * - 마지막 줄의 빈 칸, 행 좌우 여백, 마지막 줄 아래 여백으로 끌어도 맨 뒤(secSize - 1)로 이동한다.
     */
    int findDropIndex(float rawX, float rawY) {
      if (dragSec < 0 || dragSec >= adapter.sections.size()) return -1;
      int secSize = adapter.sections.get(dragSec).items.size();
      if (secSize <= 1) return -1;

      listView.getLocationOnScreen(loc);
      int listLeft = loc[0], listTop = loc[1];

      boolean sawDragSec = false;
      int firstSecRowTop = Integer.MAX_VALUE;
      int firstSecRowIdx = -1;
      int lastSecRowBottom = Integer.MIN_VALUE;
      int lastSecRowLastIdx = -1;
      int prevOtherSecBottom = Integer.MIN_VALUE;
      int nextOtherSecTop = Integer.MAX_VALUE;

      int nearestRowDist = Integer.MAX_VALUE;
      View nearestRow = null;
      int nearestRowLeft = 0;

      for (int i = 0; i < listView.getChildCount(); i++) {
        View child = listView.getChildAt(i);
        if (!(child.getTag() instanceof TileHolder[])) continue;
        TileHolder[] holders = (TileHolder[]) child.getTag();
        int rowSec = -1;
        int rowFirstIdx = -1;
        int rowLastIdx = -1;
        for (int c = 0; c < holders.length; c++) {
          if (holders[c].item != null) {
            if (rowSec < 0) {
              rowSec = holders[c].secIndex;
              rowFirstIdx = holders[c].itemIndex;
            }
            rowLastIdx = holders[c].itemIndex;
          }
        }
        if (rowSec < 0) continue;

        int rowLeft = listLeft + child.getLeft();
        int rowTop = listTop + child.getTop();
        int rowBottom = rowTop + child.getHeight();

        if (rowSec != dragSec) {
          if (!sawDragSec) {
            if (rowBottom > prevOtherSecBottom) prevOtherSecBottom = rowBottom;
          } else if (rowTop < nextOtherSecTop) {
            nextOtherSecTop = rowTop;
          }
          continue;
        }

        sawDragSec = true;
        if (rowTop < firstSecRowTop) {
          firstSecRowTop = rowTop;
          firstSecRowIdx = rowFirstIdx;
        }
        if (rowBottom > lastSecRowBottom) {
          lastSecRowBottom = rowBottom;
          lastSecRowLastIdx = rowLastIdx;
        }

        if (rawY >= rowTop && rawY <= rowBottom) {
          return resolveColumnDropIndex(holders, rowLeft, rawX, rowFirstIdx, rowLastIdx, secSize);
        }

        int dist = rawY < rowTop ? Math.round(rowTop - rawY) : Math.round(rawY - rowBottom);
        if (dist < nearestRowDist) {
          nearestRowDist = dist;
          nearestRow = child;
          nearestRowLeft = rowLeft;
        }
      }

      if (!sawDragSec) return -1;
      // 마지막 줄이 화면에 보이고 손가락이 그 아래(다음 섹션 타일 전까지)로 내려간 경우 → 섹션 맨 뒤
      if (lastSecRowLastIdx == secSize - 1
          && rawY > lastSecRowBottom
          && (nextOtherSecTop == Integer.MAX_VALUE || rawY < nextOtherSecTop)) {
        return secSize - 1;
      }
      // 첫 줄이 화면에 보이고 손가락이 그 위(이전 섹션 타일 아래)로 올라간 경우 → 섹션 맨 앞
      if (firstSecRowIdx == 0
          && rawY < firstSecRowTop
          && (prevOtherSecBottom == Integer.MIN_VALUE || rawY > prevOtherSecBottom)) {
        return 0;
      }
      // 섹션 내부 행 사이 미세 간격에 걸린 경우 가장 가까운 행으로 스냅
      if (nearestRow != null && rawY >= firstSecRowTop && rawY <= lastSecRowBottom) {
        TileHolder[] holders = (TileHolder[]) nearestRow.getTag();
        int rowFirstIdx = -1, rowLastIdx = -1;
        for (TileHolder h : holders) {
          if (h.item != null) {
            if (rowFirstIdx < 0) rowFirstIdx = h.itemIndex;
            rowLastIdx = h.itemIndex;
          }
        }
        if (rowFirstIdx >= 0) {
          return resolveColumnDropIndex(
              holders, nearestRowLeft, rawX, rowFirstIdx, rowLastIdx, secSize);
        }
      }
      return -1;
    }

    private int resolveColumnDropIndex(
        TileHolder[] holders,
        int rowLeft,
        float rawX,
        int rowFirstIdx,
        int rowLastIdx,
        int secSize) {
      int bestIdx = -1;
      float bestDist = Float.MAX_VALUE;
      int firstSlotLeft = Integer.MAX_VALUE;
      int lastOccupiedRight = Integer.MIN_VALUE;

      for (int c = 0; c < holders.length; c++) {
        TileHolder h = holders[c];
        int left = rowLeft + h.root.getLeft();
        int right = rowLeft + h.root.getRight();
        if (left < firstSlotLeft) firstSlotLeft = left;
        if (h.item != null && right > lastOccupiedRight) lastOccupiedRight = right;
        int slotIdx = h.item != null ? h.itemIndex : secSize - 1;
        if (rawX >= left && rawX <= right) {
          return slotIdx;
        }
        float center = (left + right) * 0.5f;
        float dist = Math.abs(rawX - center);
        if (dist < bestDist) {
          bestDist = dist;
          bestIdx = slotIdx;
        }
      }
      if (rawX < firstSlotLeft) return rowFirstIdx;
      if (rawX > lastOccupiedRight) return rowLastIdx == secSize - 1 ? secSize - 1 : rowLastIdx;
      return bestIdx;
    }

    void startDrag(TileHolder hit) {
      if (hit == null || hit.item == null || hit.root.getWidth() <= 0 || hit.root.getHeight() <= 0)
        return;
      dragging = true;
      dragSec = hit.secIndex;
      dragIdx = hit.itemIndex;
      dragBookId = hit.item.book.id;
      listView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
      hit.stopWiggle();
      int w = hit.root.getWidth(), h = hit.root.getHeight();
      ghostBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
      Canvas canvas = new Canvas(ghostBitmap);
      hit.root.draw(canvas);
      View rowParent = (View) hit.root.getParent();
      if (rowParent != null) {
        rowParent.getLocationOnScreen(loc);
        loc[0] += hit.root.getLeft();
        loc[1] += hit.root.getTop();
      } else {
        hit.root.getLocationOnScreen(loc);
      }
      frame.getLocationOnScreen(frameLoc);
      ghostStartX = loc[0] - frameLoc[0];
      ghostStartY = loc[1] - frameLoc[1];
      ghost = new ImageView(Main.this);
      ghost.setImageBitmap(ghostBitmap);
      ghost.setElevation(dp(14));
      ghost.setTranslationX(ghostStartX);
      ghost.setTranslationY(ghostStartY);
      frame.addView(ghost, new FrameLayout.LayoutParams(w, h, Gravity.TOP | Gravity.START));
      ghost.animate().scaleX(1.07f).scaleY(1.07f).alpha(0.92f).setDuration(110).start();
      adapter.draggedBookId = dragBookId;
      hit.root.setAlpha(0.16f);
      listView.requestDisallowInterceptTouchEvent(true);
    }

    void checkSwap(float rawX, float rawY) {
      int targetIdx = findDropIndex(rawX, rawY);
      if (targetIdx < 0 || targetIdx == dragIdx) return;

      // 스왑 전 화면에 보이는 타일 좌표 기록 (부드러운 슬라이드 이동 애니메이션용)
      listView.getLocationOnScreen(loc);
      int prevListLeft = loc[0], prevListTop = loc[1];
      Map<Long, float[]> oldPos = new HashMap<>();
      for (int i = 0; i < listView.getChildCount(); i++) {
        View child = listView.getChildAt(i);
        if (!(child.getTag() instanceof TileHolder[])) continue;
        int rowLeft = prevListLeft + child.getLeft();
        int rowTop = prevListTop + child.getTop();
        for (TileHolder h : (TileHolder[]) child.getTag()) {
          if (h.item == null || h.root.getVisibility() != View.VISIBLE) continue;
          float curX = rowLeft + h.root.getLeft() + h.root.getTranslationX();
          float curY = rowTop + h.root.getTop() + h.root.getTranslationY();
          oldPos.put(h.item.book.id, new float[] {curX, curY});
        }
      }

      StarSection sec = adapter.sections.get(dragSec);
      CoverItem moved = sec.items.remove(dragIdx);
      sec.items.add(targetIdx, moved);
      dragIdx = targetIdx;
      adapter.rebuildRowsOnly();
      adapter.notifyDataSetChanged();
      listView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);

      listView
          .getViewTreeObserver()
          .addOnPreDrawListener(
              new ViewTreeObserver.OnPreDrawListener() {
                public boolean onPreDraw() {
                  listView.getViewTreeObserver().removeOnPreDrawListener(this);
                  listView.getLocationOnScreen(loc);
                  int curListLeft = loc[0], curListTop = loc[1];
                  for (int i = 0; i < listView.getChildCount(); i++) {
                    View child = listView.getChildAt(i);
                    if (!(child.getTag() instanceof TileHolder[])) continue;
                    int rowLeft = curListLeft + child.getLeft();
                    int rowTop = curListTop + child.getTop();
                    for (TileHolder h : (TileHolder[]) child.getTag()) {
                      if (h.item == null || h.root.getVisibility() != View.VISIBLE) continue;
                      h.root.animate().cancel();
                      h.root.setTranslationX(0f);
                      h.root.setTranslationY(0f);
                      if (h.item.book.id == dragBookId) continue;
                      float[] prev = oldPos.get(h.item.book.id);
                      if (prev == null) continue;
                      float layoutX = rowLeft + h.root.getLeft();
                      float layoutY = rowTop + h.root.getTop();
                      float dx = prev[0] - layoutX;
                      float dy = prev[1] - layoutY;
                      if (Math.abs(dx) > 1f || Math.abs(dy) > 1f) {
                        h.root.setTranslationX(dx);
                        h.root.setTranslationY(dy);
                        h.root
                            .animate()
                            .translationX(0f)
                            .translationY(0f)
                            .setDuration(180)
                            .setInterpolator(decel)
                            .start();
                      }
                    }
                  }
                  return true;
                }
              });
    }

    void updateAutoScroll(float rawY) {
      listView.getLocationOnScreen(loc);
      float yInList = rawY - loc[1];
      int edge = dp(68);
      int nextSpeed = 0;
      if (yInList < edge) {
        float ratio = Math.max(0.2f, 1f - Math.max(0f, yInList) / edge);
        nextSpeed = -Math.round(dp(11) * ratio);
      } else if (yInList > listView.getHeight() - edge) {
        float ratio =
            Math.max(0.2f, 1f - Math.max(0f, listView.getHeight() - yInList) / edge);
        nextSpeed = Math.round(dp(11) * ratio);
      }
      boolean wasScrolling = autoScrollSpeed != 0;
      autoScrollSpeed = nextSpeed;
      if (nextSpeed != 0 && !wasScrolling) {
        handler.postDelayed(autoScrollTask, 16);
      } else if (nextSpeed == 0 && wasScrolling) {
        handler.removeCallbacks(autoScrollTask);
      }
    }

    void finishDrag() {
      cancelPending();
      if (!dragging) return;
      dragging = false;
      if (dragSec >= 0 && dragSec < adapter.sections.size()) {
        persistSectionCustomOrder(adapter.sections.get(dragSec));
      }
      final ImageView dropping = ghost;
      final Bitmap bmp = ghostBitmap;
      ghost = null;
      ghostBitmap = null;
      TileHolder dest = null;
      for (int i = 0; i < listView.getChildCount(); i++) {
        View child = listView.getChildAt(i);
        if (!(child.getTag() instanceof TileHolder[])) continue;
        for (TileHolder h : (TileHolder[]) child.getTag()) {
          if (h.item != null && h.item.book.id == dragBookId) {
            dest = h;
            break;
          }
        }
      }
      if (dropping != null && dest != null) {
        View rowParent = (View) dest.root.getParent();
        if (rowParent != null) {
          rowParent.getLocationOnScreen(loc);
          loc[0] += dest.root.getLeft();
          loc[1] += dest.root.getTop();
        } else {
          dest.root.getLocationOnScreen(loc);
        }
        frame.getLocationOnScreen(frameLoc);
        float tx = loc[0] - frameLoc[0];
        float ty = loc[1] - frameLoc[1];
        dropping
            .animate()
            .translationX(tx)
            .translationY(ty)
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(140)
            .setInterpolator(decel)
            .withEndAction(
                () -> {
                  frame.removeView(dropping);
                  if (bmp != null) bmp.recycle();
                  adapter.draggedBookId = -1;
                  adapter.notifyDataSetChanged();
                })
            .start();
      } else {
        if (dropping != null) frame.removeView(dropping);
        if (bmp != null) bmp.recycle();
        adapter.draggedBookId = -1;
        adapter.notifyDataSetChanged();
      }
      dragSec = dragIdx = -1;
      dragBookId = -1;
    }

    void cancelPending() {
      if (longPressTask != null) {
        handler.removeCallbacks(longPressTask);
        longPressTask = null;
      }
      autoScrollSpeed = 0;
      handler.removeCallbacks(autoScrollTask);
    }

    void cancel() {
      cancelPending();
      dragging = false;
      if (ghost != null) {
        ghost.animate().cancel();
        frame.removeView(ghost);
        ghost = null;
      }
      if (ghostBitmap != null) {
        ghostBitmap.recycle();
        ghostBitmap = null;
      }
      adapter.draggedBookId = -1;
      for (int i = 0; i < listView.getChildCount(); i++) {
        View child = listView.getChildAt(i);
        if (child.getTag() instanceof TileHolder[]) {
          for (TileHolder h : (TileHolder[]) child.getTag()) {
            h.stopWiggle();
            h.root.animate().cancel();
            h.root.setTranslationX(0f);
            h.root.setTranslationY(0f);
          }
        }
      }
    }

    public boolean onTouch(View v, MotionEvent e) {
      int action = e.getActionMasked();
      switch (action) {
        case MotionEvent.ACTION_DOWN:
          cancelPending();
          downX = e.getX();
          downY = e.getY();
          downRawX = lastRawX = e.getRawX();
          downRawY = lastRawY = e.getRawY();
          final TileHolder hit = findTileAt(downRawX, downRawY);
          if (hit != null) {
            longPressTask =
                () -> {
                  longPressTask = null;
                  if (arrangeMode && !isDestroyed()) startDrag(hit);
                };
            handler.postDelayed(longPressTask, 200);
          }
          return false;
        case MotionEvent.ACTION_MOVE:
          lastRawX = e.getRawX();
          lastRawY = e.getRawY();
          if (!dragging) {
            if (longPressTask != null
                && Math.hypot(e.getX() - downX, e.getY() - downY) > touchSlop) {
              cancelPending();
            }
            return false;
          }
          if (ghost != null) {
            ghost.setTranslationX(ghostStartX + (lastRawX - downRawX));
            ghost.setTranslationY(ghostStartY + (lastRawY - downRawY));
          }
          updateAutoScroll(lastRawY);
          checkSwap(lastRawX, lastRawY);
          return true;
        case MotionEvent.ACTION_UP:
        case MotionEvent.ACTION_CANCEL:
          if (dragging) {
            finishDrag();
            return true;
          }
          cancelPending();
          return false;
      }
      return false;
    }
  }

  void starSectionList(LinearLayout pane, List<StarSection> sections, boolean showHeaders) {
    shelfList = new ListView(this);
    shelfList.setTag(false);
    shelfList.setDivider(null);
    shelfList.setDividerHeight(0);
    shelfList.setSelector(new ColorDrawable(Color.TRANSPARENT));
    shelfList.setClipToPadding(false);
    shelfList.setClipChildren(false);
    shelfList.setPadding(0, dp(2), 0, dp(floatingResumeVisible ? 96 : 22));
    int initialWidth = dp(getResources().getConfiguration().screenWidthDp);
    sectionAdapter = new StarSectionAdapter(sections, showHeaders, coverWidthDp(), initialWidth);
    shelfList.setAdapter(sectionAdapter);
    if (arrangeMode) {
      dragController = new ShelfDragController(shelfList, sectionAdapter);
      shelfList.setOnTouchListener(dragController);
    }
    final ListView listView = shelfList;
    final StarSectionAdapter adapter = sectionAdapter;
    listView.addOnLayoutChangeListener(
        (v, left, top, right, bottom, ol, ot, or, ob) -> {
          int w = right - left;
          if (w > 0 && w != or - ol) adapter.setAvailableWidth(w);
          handler.post(() -> adapter.fitTwoRows(listView));
        });
    pane.addView(listView, -1, -1);
    listView.setSelectionFromTop(gridIndex, gridOffset);
  }

  int gridTileWidth(GridView g) {
    int desired = g.getRequestedColumnWidth() > 0 ? g.getRequestedColumnWidth() : dp(coverWidthDp());
    int width = g.getWidth() - g.getPaddingLeft() - g.getPaddingRight();
    if (width <= 0) return g.getColumnWidth() > 0 ? g.getColumnWidth() : desired;
    int spacing = dp(14);
    int cols = Math.max(1, (width + spacing) / Math.max(1, desired + spacing));
    return Math.max(dp(60), (width - spacing * (cols - 1)) / cols);
  }

  /**
   * 책이 두 줄 이하인데 화면 높이를 조금 넘어 스크롤이 생기면, 표지 높이를 필요한 만큼만 줄여 두 줄이 딱 들어가게 한다. 세 줄
   * 이상은 원래 크기로 두고 스크롤한다. 계산값이 바뀔 때만 다시 그린다.
   */
  void fitTwoRows(GridView g, int count, BaseAdapter adapter, int[] fitCoverH) {
    if (g.getWidth() <= 0 || g.getHeight() <= 0 || count == 0) return;
    int cols = g.getNumColumns();
    if (cols <= 0) return;
    int rows = (count + cols - 1) / cols;
    int target = 0;
    if (rows <= 2) {
      int maxTextH = 0;
      for (int i = 0; i < g.getChildCount(); i++) {
        View child = g.getChildAt(i);
        if (child != null && child.getTag() instanceof TileHolder) {
          TileHolder h = (TileHolder) child.getTag();
          if (h.img.getHeight() > 0) {
            maxTextH = Math.max(maxTextH, child.getHeight() - h.img.getHeight());
          }
        }
      }
      if (maxTextH <= 0) return;
      int natural = (int) (gridTileWidth(g) * 1.42f);
      int avail = g.getHeight() - g.getPaddingTop() - g.getPaddingBottom();
      int spacing = g.getVerticalSpacing();
      int need = rows * (natural + maxTextH) + (rows - 1) * spacing;
      if (need > avail && avail > 0) {
        int fit = (avail - (rows - 1) * spacing) / rows - maxTextH;
        target = Math.max(dp(80), Math.min(natural, fit));
        if (target >= natural) target = 0;
      }
    }
    if (target != fitCoverH[0]) {
      fitCoverH[0] = target;
      adapter.notifyDataSetChanged();
      if (rows <= 2) g.setSelectionFromTop(0, 0);
    }
  }

  void coverGrid(LinearLayout pane, List<CoverItem> list, boolean volumes) {
    final int[] fitCoverH = {0};
    grid = new GridView(this);
    grid.setTag(volumes);
    grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
    grid.setHorizontalSpacing(dp(14));
    grid.setVerticalSpacing(dp(18));
    grid.setPadding(dp(18), dp(3), dp(18), dp(!volumes && floatingResumeVisible ? 96 : 22));
    grid.setClipToPadding(false);
    final GridView g = grid;
    pane.addView(g, -1, -1);
    int width = coverWidthDp();
    g.setColumnWidth(dp(width));
    g.setNumColumns(GridView.AUTO_FIT);
    BaseAdapter adapter =
        new BaseAdapter() {
          public int getCount() {
            return list.size();
          }

          public Object getItem(int p) {
            return list.get(p);
          }

          public long getItemId(int p) {
            return list.get(p).book.id;
          }

          public View getView(int pos, View recycled, ViewGroup parent) {
            TileHolder h;
            if (recycled instanceof LinearLayout && recycled.getTag() instanceof TileHolder) {
              h = (TileHolder) recycled.getTag();
            } else {
              LinearLayout tile = col();
              ImageView img = new ImageView(Main.this);
              img.setBackgroundColor(surface);
              img.setScaleType(coverScaleType());
              tile.addView(img, new LinearLayout.LayoutParams(-1, (int) (dp(coverWidthDp()) * 1.42f)));
              TextView name = label("", 15, ink, true);
              one(name);
              name.setPadding(0, dp(8), 0, dp(3));
              tile.addView(name);
              TextView sub = label("", 12, muted, false);
              one(sub);
              tile.addView(sub);
              h = new TileHolder(tile, img, name, sub);
              tile.setTag(h);
            }
            CoverItem item = list.get(pos);
            int tileW = gridTileWidth(g);
            int coverH = (int) (tileW * 1.42f);
            int side = 0;
            if (fitCoverH[0] > 0 && fitCoverH[0] < coverH) {
              // 두 줄이 한 화면에 다 들어가도록 표지를 같은 비율로 줄이고 칸 가운데에 둔다.
              coverH = fitCoverH[0];
              side = Math.max(0, (tileW - (int) (coverH / 1.42f)) / 2);
            }
            if (h.root.getPaddingLeft() != side) h.root.setPadding(side, 0, side, 0);
            ViewGroup.LayoutParams lp = h.img.getLayoutParams();
            if (lp.height != coverH) {
              lp.height = coverH;
              h.img.setLayoutParams(lp);
            }
            ImageView.ScaleType st = coverScaleType();
            if (h.img.getScaleType() != st) h.img.setScaleType(st);
            loadCover(h.img, item.book);
            h.name.setText(item.title);
            h.sub.setText(item.subtitle);
            remoteMark(h, item.remoteState);
            return h.root;
          }
        };
    gridCovers = list;
    gridAdapter = adapter;
    gridVolumes = volumes;
    g.setAdapter(adapter);
    g.addOnLayoutChangeListener(
        (v, l, t, r, b, ol, ot, or, ob) ->
            handler.post(() -> fitTwoRows(g, list.size(), adapter, fitCoverH)));
    g.setOnItemClickListener(
        (p, v, pos, id) -> {
          remember();
          Library.Book book = list.get(pos).book;
          if (volumes) {
            open(book);
            return;
          }
          detachDownloadAutoOpen();
          volumeIndex = volumeOffset = 0;
          selected = book.grp;
          renderNow(false);
        });
    g.setOnItemLongClickListener(
        (p, v, pos, id) -> {
          manage(list.get(pos).book);
          return true;
        });
    g.setSelectionFromTop(volumes ? volumeIndex : gridIndex, volumes ? volumeOffset : gridOffset);
  }

  void loadCover(ImageView image, Library.Book b) {
    String key = b.id + "-" + db.coverVersion(b.id);
    if (key.equals(image.getTag()) && image.getDrawable() != null) return;
    image.setTag(key);
    Bitmap cached = coverCache.get(key);
    if (cached != null) {
      image.setImageBitmap(cached);
      return;
    }
    image.setImageResource(R.drawable.book_blank);
    final long id = b.id;
    thumbs.execute(
        () -> {
          // 스크롤로 이미 다른 책에 재사용된 뷰는 디코딩 자체를 건너뛴다.
          if (!key.equals(image.getTag())) return;
          File file = db.coverFile(id);
          if (!file.isFile()) return;
          BitmapFactory.Options opts = new BitmapFactory.Options();
          opts.inPreferredConfig = Bitmap.Config.RGB_565;
          Bitmap bitmap = BitmapFactory.decodeFile(file.toString(), opts);
          if (bitmap != null) {
            coverCache.put(key, bitmap);
            if (!key.equals(image.getTag())) return;
            runOnUiThread(
                () -> {
                  if (key.equals(image.getTag())) image.setImageBitmap(bitmap);
                });
          }
        });
  }

  /** 직전 바인딩된 원격 상태·테마가 같으면 Drawable 재할당과 requestLayout()을 생략한다. */
  void remoteMark(TileHolder h, int remoteState) {
    int themeHash = (muted * 31) ^ remoteCachedColor();
    if (h.boundRemoteState == remoteState && h.boundRemoteThemeHash == themeHash) return;
    remoteMark(h.sub, remoteState);
    h.boundRemoteState = remoteState;
    h.boundRemoteThemeHash = themeHash;
  }

  /** 기기 밖(PC 원격·Windows 공유) 책이면 아래 줄 오른쪽에 구름 아이콘을 붙인다. 보관함에 받아 둔 책은 파랗게 채운다. */
  void remoteMark(TextView sub, int remoteState) {
    if (remoteState == REMOTE_NONE) {
      if (sub.getCompoundDrawablesRelative()[2] != null)
        sub.setCompoundDrawablesRelative(null, null, null, null);
      return;
    }
    int themeHash = (muted * 31) ^ remoteCachedColor();
    if (cloudIconThemeHash != themeHash || cloudIconProto == null || cachedCloudIconProto == null) {
      int size = dp(13);
      Drawable c = getDrawable(R.drawable.icon_remote).mutate();
      c.setTint(muted);
      c.setBounds(0, 0, size, size);
      Drawable f = getDrawable(R.drawable.icon_remote_filled).mutate();
      f.setTint(remoteCachedColor());
      f.setBounds(0, 0, size, size);
      cloudIconProto = c;
      cachedCloudIconProto = f;
      cloudIconThemeHash = themeHash;
    }
    Drawable proto = remoteState == REMOTE_CACHED ? cachedCloudIconProto : cloudIconProto;
    Drawable.ConstantState cs = proto.getConstantState();
    Drawable d = cs != null ? cs.newDrawable(getResources()) : proto;
    int size = dp(13);
    d.setBounds(0, 0, size, size);
    sub.setCompoundDrawablePadding(dp(4));
    sub.setCompoundDrawablesRelative(null, null, d, null);
  }

  String shelfTitle(String title) {
    return Order.shelfTitle(title, prefs.getBoolean("hideVolumeTags", true));
  }

  void detailPane(LinearLayout pane) {
    List<Library.Book> volumes = groups.get(selected);
    String name = seriesDisplayName(selected, volumes);
    boolean hideTags = prefs.getBoolean("hideVolumeTags", true);
    Set<String> downloaded = RemoteBooks.downloadedNames(this);
    LinearLayout title = row();
    pad(title, 16, 10);
    pane.addView(title);
    TextView t = label(name, 23, ink, true);
    t.setMaxLines(2);
    weight(title, t);
    title.addView(label(volumes.size() + "권", 13, muted, true));
    List<CoverItem> covers = new ArrayList<>(volumes.size());
    for (int i = 0; i < volumes.size(); i++) {
      Library.Book b = volumes.get(i);
      String status =
          b.missing
              ? "파일 위치 확인 필요"
              : !b.error.isEmpty()
                  ? "파일 확인 필요"
                  : b.done
                      ? "완독"
                      : b.opened > 0
                          ? (b.page + 1) + " / " + b.pages + "페이지"
                          : b.pages > 0 ? b.pages + "페이지" : "색인 대기";
      // 권 표기는 제목 줄에서 빼서 아래 줄 앞에 제목과 같은 굵기·색으로 붙인다.
      String display = Order.volumeDisplayTitle(name, b.title, b.comicNumber, hideTags);
      String vol = Order.volumeLabel(b.title, b.comicNumber);
      if (hideTags && !vol.isEmpty()) {
        int at = display.indexOf(" " + vol);
        if (at >= 0) display = (display.substring(0, at) + display.substring(at + vol.length() + 1)).trim();
        if (display.isEmpty()) display = name;
      }
      android.text.SpannableStringBuilder sub = new android.text.SpannableStringBuilder();
      if (!vol.isEmpty()) {
        sub.append(vol);
        sub.setSpan(new android.text.style.ForegroundColorSpan(ink), 0, vol.length(), 33);
        sub.setSpan(
            new android.text.style.TypefaceSpan("sans-serif-medium"), 0, vol.length(), 33);
        sub.append("  ");
      }
      sub.append(status);
      int remoteState =
          !Library.external(b)
              ? REMOTE_NONE
              : (WebDav.isUrl(b.url) && RemoteBooks.has(downloaded, b.url)
                  ? REMOTE_CACHED
                  : REMOTE_CLOUD);
      covers.add(new CoverItem(b, display, sub, remoteState));
    }
    coverGrid(pane, covers, true);
  }

  void pick(String title, String key, String[] labels, Runnable after) {
    int def = key.equals("size") ? 1 : key.equals("tapEffect") ? 2 : 0;
    dialog()
        .setTitle(title)
        .setSingleChoiceItems(
            labels,
            prefs.getInt(key, def),
            (d, i) -> {
              prefs.edit().putInt(key, i).apply();
              d.dismiss();
              after.run();
            })
        .setNegativeButton("닫기", null)
        .show();
  }

  void addMenu() {
    choices(
        "책 추가",
        new String[] {
          "기기 폴더 연결",
          "ZIP · CBZ 파일 선택",
          "Windows 공유 폴더 연결",
          "PC 원격 폴더 연결 (외부에서도)",
          "PikPak 폴더 연결 (PC 꺼져도 사용)"
        },
        i -> {
          if (i == 2) {
            smb();
            return;
          }
          if (i == 3) {
            remote();
            return;
          }
          if (i == 4) {
            pikpak();
            return;
          }
          Intent in =
              new Intent(i == 0 ? Intent.ACTION_OPEN_DOCUMENT_TREE : Intent.ACTION_OPEN_DOCUMENT);
          if (i == 1) {
            in.setType("*/*");
            in.addCategory(Intent.CATEGORY_OPENABLE);
            in.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
          }
          in.addFlags(
              Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
          startActivityForResult(in, 41 + i);
        });
  }

  protected void onActivityResult(int code, int result, Intent data) {
    super.onActivityResult(code, result, data);
    if (code == AppUpdates.ALLOW_INSTALL) {
      updates.afterPermission();
      return;
    }
    if (result != RESULT_OK || data == null) return;
    if (code == REQUEST_BACKUP_EXPORT) {
      Uri uri = data.getData();
      if (uri != null) performBackupExport(uri);
      return;
    }
    if (code == REQUEST_BACKUP_IMPORT) {
      Uri uri = data.getData();
      if (uri != null) performBackupImport(uri);
      return;
    }
    if (code == REQUEST_REGRANT_LOCAL) {
      Uri uri = data.getData();
      long targetId = regrantSourceId;
      regrantSourceId = 0L;
      if (uri != null) {
        try {
          getContentResolver()
              .takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
          if (targetId > 0 && db != null) {
            Library.Source existing = db.source(targetId);
            if (existing != null && !existing.url.equals(uri.toString())) {
              if (db.strings("SELECT id FROM sources WHERE url=?", uri.toString()).isEmpty()) {
                db.exec("UPDATE sources SET url=? WHERE id=?", uri.toString(), targetId);
              }
            }
            refreshSettingsView();
            toast("폴더 접근 권한을 다시 승인했습니다.");
            scan(Collections.singletonList(targetId));
          }
        } catch (Exception e) {
          alert("권한 재승인 실패", Library.reason(e));
        }
      }
      return;
    }
    if (code < 41 || code > 42) return;
    ArrayList<Uri> uris = new ArrayList<>();
    if (data.getClipData() != null) {
      for (int i = 0; i < data.getClipData().getItemCount(); i++)
        uris.add(data.getClipData().getItemAt(i).getUri());
    } else if (data.getData() != null) uris.add(data.getData());
    List<Long> ids = new ArrayList<>();
    try {
      for (Uri uri : uris) {
        getContentResolver()
            .takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ids.add(db.register(uri.toString(), "", ""));
      }
      scan(ids);
    } catch (Exception e) {
      alert("파일 등록", Library.reason(e));
    }
  }

  void startBackupExport() {
    String date =
        new java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
    Intent in = new Intent(Intent.ACTION_CREATE_DOCUMENT);
    in.addCategory(Intent.CATEGORY_OPENABLE);
    in.setType("application/json");
    in.putExtra(Intent.EXTRA_TITLE, "ccomics-backup-" + date + ".json");
    try {
      startActivityForResult(in, REQUEST_BACKUP_EXPORT);
    } catch (Exception e) {
      alert("백업 내보내기 실패", Library.reason(e));
    }
  }

  void startBackupImport() {
    Intent in = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    in.addCategory(Intent.CATEGORY_OPENABLE);
    in.setType("*/*");
    in.putExtra(
        Intent.EXTRA_MIME_TYPES,
        new String[] {"application/json", "text/plain", "application/octet-stream"});
    try {
      startActivityForResult(in, REQUEST_BACKUP_IMPORT);
    } catch (Exception e) {
      alert("백업 복원 실패", Library.reason(e));
    }
  }

  void performBackupExport(Uri uri) {
    if (db == null) return;
    toast("서재 백업을 내보내는 중…");
    worker.execute(
        () -> {
          try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException("선택한 위치에 파일을 쓸 수 없습니다.");
            LibraryBackup.ExportResult res = LibraryBackup.exportToStream(this, db, prefs, out);
            runOnUiThread(
                () -> {
                  if (isDestroyed()) return;
                  alert(
                      "서재 백업 완료",
                      "작품 기록 "
                          + res.books
                          + "권 · 책장 "
                          + res.shelves
                          + "개 · 책갈피 "
                          + res.marks
                          + "개를 JSON 파일로 저장했습니다.");
                });
          } catch (Exception e) {
            runOnUiThread(
                () -> {
                  if (!isDestroyed()) alert("백업 내보내기 실패", Library.reason(e));
                });
          }
        });
  }

  void performBackupImport(Uri uri) {
    if (db == null) return;
    toast("서재 백업을 복원하는 중…");
    worker.execute(
        () -> {
          try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("선택한 백업 파일을 열 수 없습니다.");
            LibraryBackup.ImportResult res = LibraryBackup.importFromStream(this, db, prefs, in);
            runOnUiThread(
                () -> {
                  if (isDestroyed()) return;
                  settingsDirty = true;
                  library(false);
                  if (settingsPage != SETTINGS_NONE) refreshSettingsView();
                  String msg =
                      "복원 완료: 책 "
                          + res.restoredBooks
                          + "권 · 책갈피 "
                          + res.restoredMarks
                          + "개 · 책장 "
                          + res.restoredShelves
                          + "개"
                          + (res.restoredSeriesOptions > 0
                              ? " · 작품별 읽기 설정 " + res.restoredSeriesOptions + "건"
                              : "")
                          + (res.unmatchedBooks > 0
                              ? "\n\n현재 서재에 아직 없는 책 " + res.unmatchedBooks + "권은 건너뛰었습니다."
                              : "");
                  alert("서재 복원 완료", msg);
                });
          } catch (Exception e) {
            runOnUiThread(
                () -> {
                  if (!isDestroyed()) alert("백업 복원 실패", Library.reason(e));
                });
          }
        });
  }

  boolean hasLocalSourcePermission(String url) {
    if (url == null || !url.startsWith("content://")) return true;
    try {
      Uri target = Uri.parse(url);
      for (UriPermission p : getContentResolver().getPersistedUriPermissions()) {
        if (p.isReadPermission() && target.equals(p.getUri())) return true;
      }
      return false;
    } catch (Exception ignored) {
      return false;
    }
  }

  void regrantLocalSourcePermission(Library.Source src) {
    if (src == null) return;
    regrantSourceId = src.id;
    Uri uri = Uri.parse(src.url);
    boolean isTree = DocumentsContract.isTreeUri(uri);
    Intent in = new Intent(isTree ? Intent.ACTION_OPEN_DOCUMENT_TREE : Intent.ACTION_OPEN_DOCUMENT);
    if (!isTree) {
      in.setType("*/*");
      in.addCategory(Intent.CATEGORY_OPENABLE);
    }
    in.addFlags(
        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    try {
      in.putExtra(DocumentsContract.EXTRA_INITIAL_URI, uri);
    } catch (Exception ignored) {
    }
    try {
      startActivityForResult(in, REQUEST_REGRANT_LOCAL);
    } catch (Exception e) {
      regrantSourceId = 0L;
      alert("권한 재승인 실패", Library.reason(e));
    }
  }

  void enforceStorageLimitNow() {
    if (db == null || !RemoteBooks.isStorageLimitEnabled(this)) return;
    long limitBytes = RemoteBooks.storageLimitGb(this) * (1L << 30);
    worker.execute(
        () -> {
          RemoteBooks.EvictResult res =
              RemoteBooks.enforceStorageLimit(this, db, limitBytes, Collections.emptySet());
          runOnUiThread(
              () -> {
                if (isDestroyed()) return;
                if (res.deletedCount > 0) {
                  settingsDirty = true;
                  if (reader == null) refreshRemoteEntries();
                  if (settingsPage != SETTINGS_NONE) refreshSettingsView();
                  toast(
                      "용량 상한에 맞춰 "
                          + res.deletedCount
                          + "개 파일("
                          + RemoteBooks.formatSize(res.freedBytes)
                          + ")을 정리했습니다.");
                }
              });
        });
  }

  void smb() {
    LinearLayout box = col();
    pad(box, 22, 8);
    String[] hints = {"서버 주소 또는 IP", "공유 폴더 (예: Comics/만화)", "계정 또는 도메인\\계정", "비밀번호"};
    EditText[] e = new EditText[4];
    for (int i = 0; i < 4; i++) {
      e[i] = new EditText(this);
      e[i].setSingleLine();
      e[i].setHint(hints[i]);
      box.addView(e[i]);
    }
    e[3].setInputType(129);
    dialog()
        .setTitle("Windows 공유 폴더")
        .setView(box)
        .setPositiveButton(
            "연결",
            (d, w) -> {
              String server = e[0].getText().toString().trim(),
                  share =
                      e[1].getText().toString().trim().replace('\\', '/').replaceAll("^/+|/+$", "");
              if (!server.matches("[a-zA-Z0-9.\\-:\\[\\]]+") || share.isEmpty()) {
                alert("주소 확인", "서버 주소와 공유 폴더 이름을 입력하세요.");
                return;
              }
              try {
                long id =
                    db.register(
                        "smb://" + server + "/" + share + "/",
                        e[2].getText().toString(),
                        e[3].getText().toString());
                db.reconnect(id);
                scan(Collections.singletonList(id));
              } catch (Exception ex) {
                alert("연결 실패", Library.reason(ex));
              }
            })
        .setNegativeButton("취소", null)
        .show();
  }

  /** PC 원격 폴더(WebDAV): 주소·계정·비밀번호. 주소 칸에 https://계정:비밀번호@주소 형태의 연결 코드를 붙여도 된다. */
  void remote() {
    LinearLayout box = col();
    pad(box, 22, 8);
    String[] hints = {"주소 또는 연결 코드 (https://…/ccomics/)", "계정", "비밀번호"};
    EditText[] e = new EditText[3];
    for (int i = 0; i < 3; i++) {
      e[i] = new EditText(this);
      e[i].setSingleLine();
      e[i].setHint(hints[i]);
      box.addView(e[i]);
    }
    e[2].setInputType(129);
    dialog()
        .setTitle("PC 원격 폴더")
        .setView(box)
        .setPositiveButton(
            "연결",
            (d, w) -> {
              String address = e[0].getText().toString().trim();
              String user = e[1].getText().toString().trim(), pass = e[2].getText().toString();
              okhttp3.HttpUrl u = okhttp3.HttpUrl.parse(address);
              if (u == null || !u.isHttps()) {
                alert("주소 확인", "https://로 시작하는 PC 원격 폴더 주소나 연결 코드를 붙여 넣으세요.");
                return;
              }
              if (!u.username().isEmpty()) {
                user = u.username();
                pass = u.password();
                u = u.newBuilder().username("").password("").build();
              }
              String url = u.toString();
              if (!url.endsWith("/")) url += "/";
              String fu = url, fuser = user, fpass = pass;
              new Thread(
                  () -> {
                    try {
                      WebDav.list(fu, WebDav.auth(fuser, fpass));
                      long id = db.register(fu, fuser, fpass);
                      db.reconnect(id);
                      runOnUiThread(
                          () -> {
                            setSourceMode(id, SOURCE_ON);
                            closeSettings();
                            scan(Collections.singletonList(id));
                          });
                    } catch (Exception ex) {
                      runOnUiThread(() -> alert("연결 실패", Library.reason(ex)));
                    }
                  })
                  .start();
            })
        .setNegativeButton("취소", null)
        .show();
  }

  /** PikPak 공식 WebDAV(예: https://dav.pikpak.ai/)에 연결한 뒤 원하는 특정 폴더를 선택해 등록한다. */
  void pikpak() {
    String defaultEndpoint = WebDav.PIKPAK_DEFAULT_URL;
    String defaultUser = "";
    for (Library.Source s : db.remoteSources()) {
      if (WebDav.isPikPak(s.url)) {
        okhttp3.HttpUrl u = okhttp3.HttpUrl.parse(s.url);
        if (u != null) defaultEndpoint = "https://" + u.host() + "/";
        if (!s.user.isEmpty()) defaultUser = s.user;
        break;
      }
    }
    LinearLayout box = col();
    pad(box, 22, 8);
    TextView guide =
        label(
            "PikPak 설정 → WebDAV에서 발급된 전용 사용자 이름과 비밀번호를 입력하세요.\n연결 후 PikPak 안의 특정 폴더를 고를 수 있습니다.",
            12,
            muted,
            false);
    guide.setPadding(0, 0, 0, dp(10));
    box.addView(guide);
    String[] hints = {"WebDAV 주소 (예: dav.pikpak.ai)", "WebDAV 사용자 이름", "WebDAV 비밀번호"};
    EditText[] e = new EditText[3];
    for (int i = 0; i < 3; i++) {
      e[i] = new EditText(this);
      e[i].setSingleLine();
      e[i].setHint(hints[i]);
      box.addView(e[i]);
    }
    e[0].setText(defaultEndpoint);
    if (!defaultUser.isEmpty()) e[1].setText(defaultUser);
    e[2].setInputType(129);
    dialog()
        .setTitle("PikPak 폴더 연결")
        .setView(box)
        .setPositiveButton(
            "폴더 선택",
            (d, w) -> {
              String rawAddress = e[0].getText().toString().trim();
              String user = e[1].getText().toString().trim();
              String pass = e[2].getText().toString();
              okhttp3.HttpUrl u = WebDav.parseEndpoint(rawAddress);
              if (u == null) {
                alert("주소 확인", "dav.pikpak.ai 또는 https://로 시작하는 WebDAV 주소를 입력하세요.");
                return;
              }
              if (!u.username().isEmpty()) {
                user = u.username();
                pass = u.password();
                u = u.newBuilder().username("").password("").build();
              }
              if (user.isEmpty() || pass.isEmpty()) {
                alert("계정 확인", "PikPak WebDAV 설정에서 발급된 사용자 이름과 비밀번호를 입력하세요.");
                return;
              }
              String rootUrl = u.toString();
              if (!rootUrl.endsWith("/")) rootUrl += "/";
              String fRoot = rootUrl, fUser = user, fPass = pass;
              toast("PikPak에 연결하고 있습니다…");
              new Thread(
                  () -> {
                    try {
                      List<WebDav.Entry> entries = WebDav.list(fRoot, WebDav.auth(fUser, fPass));
                      runOnUiThread(() -> pickWebDavFolder(fRoot, fUser, fPass, fRoot, entries));
                    } catch (Exception ex) {
                      runOnUiThread(() -> alert("PikPak 연결 실패", Library.reason(ex)));
                    }
                  })
                  .start();
            })
        .setNegativeButton("취소", null)
        .show();
  }

  /** 연결된 WebDAV(PikPak) 서버의 폴더를 탐색해 사용자가 원하는 특정 폴더를 고른다. */
  void pickWebDavFolder(
      String rootUrl,
      String user,
      String pass,
      String initialUrl,
      List<WebDav.Entry> initialEntries) {
    if (isDestroyed()) return;
    AlertDialog.Builder builder = dialog();
    LinearLayout box = col();
    pad(box, 18, 8);
    TextView pathView = label("", 14, ink, true);
    box.addView(pathView);
    TextView infoView = label("", 12, muted, false);
    infoView.setPadding(0, dp(3), 0, dp(8));
    box.addView(infoView);
    View divider = new View(this);
    divider.setBackgroundColor(surface);
    box.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
    ListView list = new ListView(builder.getContext());
    list.setDivider(new ColorDrawable(surface));
    list.setDividerHeight(dp(1));
    box.addView(list, new LinearLayout.LayoutParams(-1, dp(320)));

    final String auth = WebDav.auth(user, pass);
    final ArrayDeque<String> history = new ArrayDeque<>();
    final String[] currentUrl = {initialUrl};
    final List<WebDav.Entry> subdirs = new ArrayList<>();
    final boolean[] loading = {false};

    Runnable[] renderRef = new Runnable[1];
    java.util.function.BiConsumer<String, List<WebDav.Entry>> apply =
        (dirUrl, items) -> {
          currentUrl[0] = dirUrl;
          subdirs.clear();
          int comicFiles = 0;
          for (WebDav.Entry item : items) {
            if (item.dir) subdirs.add(item);
            else if (item.name != null && Archive.volumeFile(item.name)) comicFiles++;
          }
          subdirs.sort((a, b) -> Order.natural(a.name, b.name));
          okhttp3.HttpUrl parsed = okhttp3.HttpUrl.parse(dirUrl);
          String relPath = "/";
          if (parsed != null) {
            List<String> segs = new ArrayList<>();
            for (String s : parsed.pathSegments()) if (!s.isEmpty()) segs.add(s);
            if (!segs.isEmpty()) relPath = "/" + String.join("/", segs);
          }
          pathView.setText("현재 위치: " + relPath);
          infoView.setText("이 폴더의 만화 파일 " + comicFiles + "개  ·  하위 폴더 " + subdirs.size() + "개");
          renderRef[0].run();
        };

    ArrayAdapter<String> adapter =
        new ArrayAdapter<String>(builder.getContext(), android.R.layout.simple_list_item_1) {
          @Override
          public View getView(int pos, View convert, ViewGroup parent) {
            TextView tv = (TextView) super.getView(pos, convert, parent);
            String text = getItem(pos);
            boolean emptyHint = text != null && text.startsWith("하위 폴더가 없습니다");
            tv.setTextColor(emptyHint ? muted : ink);
            tv.setTextSize(emptyHint ? 13 : 15);
            tv.setPadding(dp(8), dp(10), dp(8), dp(10));
            return tv;
          }
        };
    list.setAdapter(adapter);

    renderRef[0] =
        () -> {
          adapter.clear();
          if (!history.isEmpty()) adapter.add("↑ 상위 폴더로");
          for (WebDav.Entry d : subdirs) adapter.add("📁  " + d.name);
          if (subdirs.isEmpty()) adapter.add("하위 폴더가 없습니다. 아래 [이 폴더 연결]을 누르세요.");
          adapter.notifyDataSetChanged();
        };

    list.setOnItemClickListener(
        (parent, view, pos, id) -> {
          if (loading[0]) return;
          boolean hasParent = !history.isEmpty();
          if (hasParent && pos == 0) {
            String prev = history.pop();
            loading[0] = true;
            infoView.setText("폴더 목록을 불러오는 중…");
            new Thread(
                () -> {
                  try {
                    List<WebDav.Entry> entries = WebDav.list(prev, auth);
                    runOnUiThread(
                        () -> {
                          loading[0] = false;
                          apply.accept(prev, entries);
                        });
                  } catch (Exception ex) {
                    runOnUiThread(
                        () -> {
                          loading[0] = false;
                          history.push(prev);
                          alert("폴더 읽기 실패", Library.reason(ex));
                        });
                  }
                })
                .start();
            return;
          }
          int idx = hasParent ? pos - 1 : pos;
          if (idx < 0 || idx >= subdirs.size()) return;
          WebDav.Entry chosen = subdirs.get(idx);
          String nextUrl = chosen.url.endsWith("/") ? chosen.url : chosen.url + "/";
          String prevUrl = currentUrl[0];
          loading[0] = true;
          infoView.setText("폴더 목록을 불러오는 중…");
          new Thread(
              () -> {
                try {
                  List<WebDav.Entry> entries = WebDav.list(nextUrl, auth);
                  runOnUiThread(
                      () -> {
                        loading[0] = false;
                        history.push(prevUrl);
                        apply.accept(nextUrl, entries);
                      });
                } catch (Exception ex) {
                  runOnUiThread(
                      () -> {
                        loading[0] = false;
                        alert("폴더 읽기 실패", Library.reason(ex));
                      });
                }
              })
              .start();
        });

    apply.accept(initialUrl, initialEntries);
    builder
        .setTitle("PikPak 폴더 선택")
        .setView(box)
        .setPositiveButton(
            "이 폴더 연결",
            (d, w) -> {
              String target = currentUrl[0];
              try {
                long sid = db.register(target, user, pass);
                db.reconnect(sid);
                setSourceMode(sid, SOURCE_ON);
                closeSettings();
                toast(WebDav.displayName(target) + " 연결을 시작합니다.");
                scan(Collections.singletonList(sid));
              } catch (Exception ex) {
                alert("연결 실패", Library.reason(ex));
              }
            })
        .setNegativeButton("취소", null)
        .show();
  }

  SettingsUi settingsUi() {
    if (settingsUi == null) settingsUi = new SettingsUi(this);
    return settingsUi;
  }

  int currentSettingsScrollY() {
    if (settingsOverlay == null) return 0;
    View sc = settingsOverlay.findViewWithTag("settings_scroll");
    return sc instanceof ScrollView ? sc.getScrollY() : 0;
  }

  void showSettingsPage(int page, int scrollY) {
    if (isDestroyed() || frame == null) return;
    if (settingsOverlay != null) {
      frame.removeView(settingsOverlay);
      settingsOverlay = null;
    }
    settingsPage = page;
    if (page == SETTINGS_NONE) return;
    if (page == SETTINGS_READER) {
      if (reader == null) {
        settingsPage = SETTINGS_NONE;
        return;
      }
      if (overlay != null) toggleReaderMenu();
      theme();
    }
    View view;
    if (page == SETTINGS_REMOTE) view = settingsUi().buildRemoteSourcesSettings(scrollY);
    else if (page == SETTINGS_READER) view = settingsUi().buildReaderSettings(scrollY);
    else if (page == SETTINGS_BOOK_MANAGE) {
      if (manageTargetBook == null) {
        settingsPage = SETTINGS_NONE;
        return;
      }
      view = settingsUi().buildBookManageSettings(manageTargetBook, manageInDetail, scrollY);
    } else if (page == SETTINGS_VOLUME_PICKER) {
      if (manageTargetBook == null) {
        settingsPage = SETTINGS_NONE;
        return;
      }
      view = settingsUi().buildVolumePickerSettings(manageTargetBook, manageInDetail, scrollY);
    } else view = settingsUi().buildLibrarySettings(scrollY);
    settingsOverlay = view;
    frame.addView(view, new FrameLayout.LayoutParams(-1, -1));
    ViewCompat.requestApplyInsets(view);
  }

  void refreshSettingsView() {
    if (settingsPage != SETTINGS_NONE) showSettingsPage(settingsPage, currentSettingsScrollY());
  }

  void openRemoteSourcesSettings() {
    showSettingsPage(SETTINGS_REMOTE, 0);
  }

  void backFromRemoteSources() {
    showSettingsPage(SETTINGS_LIBRARY, 0);
  }

  void openVolumeDownloadPicker(Library.Book b, boolean fromDetail) {
    manageTargetBook = b;
    manageInDetail = fromDetail;
    showSettingsPage(SETTINGS_VOLUME_PICKER, 0);
  }

  void backFromVolumePicker() {
    showSettingsPage(SETTINGS_BOOK_MANAGE, 0);
  }

  void closeSettings() {
    boolean wasReader = settingsPage == SETTINGS_READER;
    boolean dirty = settingsDirty;
    settingsDirty = false;
    if (settingsOverlay != null && frame != null) {
      frame.removeView(settingsOverlay);
    }
    settingsOverlay = null;
    settingsPage = SETTINGS_NONE;
    if (wasReader) {
      if (reader != null && overlay == null) immersive();
    } else if (dirty && reader == null) {
      library(true);
    }
  }

  void confirmRemoveSource(Library.Source src) {
    int kind = Library.sourceKind(src.url);
    String originNote;
    if (kind == Library.SOURCE_PIKPAK) originNote = "원본 파일(PikPak)은 지워지지 않습니다.";
    else if (kind == Library.SOURCE_PC) originNote = "원본 파일(PC)은 지워지지 않습니다.";
    else if (kind == Library.SOURCE_SMB) originNote = "Windows 공유 폴더 원본 파일은 지워지지 않습니다.";
    else originNote = "기기에 저장된 원본 파일은 지워지지 않습니다.";
    String extra =
        kind == Library.SOURCE_PIKPAK || kind == Library.SOURCE_PC ? " 및 보관본을" : "을";
    dialog()
        .setTitle("폴더 연결 해제")
        .setMessage(
            Library.sourceDisplayName(src.url)
                + " 연결을 해제하고 서재 목록"
                + extra
                + " 정리합니다.\n"
                + originNote)
        .setPositiveButton(
            "연결 해제",
            (d, w) -> {
              if (loadingBook && WebDav.isUrl(src.url)) abortActiveDownload();
              worker.execute(
                  () -> {
                    db.removeSource(src.id);
                    prefs.edit().remove("sourceMode-" + src.id).apply();
                    if (kind == Library.SOURCE_LOCAL && src.url.startsWith("content://")) {
                      try {
                        getContentResolver()
                            .releasePersistableUriPermission(
                                Uri.parse(src.url), Intent.FLAG_GRANT_READ_URI_PERMISSION);
                      } catch (Exception ignored) {
                      }
                    }
                    runOnUiThread(
                        () -> {
                          if (isDestroyed()) return;
                          selected = "";
                          settingsDirty = true;
                          library(false);
                          if (settingsPage != SETTINGS_NONE) refreshSettingsView();
                          toast("폴더 연결을 해제했습니다.");
                        });
                  });
            })
        .setNegativeButton("취소", null)
        .show();
  }

  void remoteSourcesDialog() {
    openRemoteSourcesSettings();
  }

  void editSourceAuthDialog(Library.Source src) {
    boolean isSmb = Library.sourceKind(src.url) == Library.SOURCE_SMB;
    LinearLayout box = col();
    pad(box, 22, 8);
    TextView note =
        label(
            "계정이나 비밀번호가 바뀌어도 기존 책 목록·읽던 위치·보관본은 그대로 유지됩니다.",
            12,
            muted,
            false);
    note.setPadding(0, 0, 0, dp(8));
    box.addView(note);
    EditText userEdit = new EditText(this);
    userEdit.setSingleLine();
    userEdit.setHint(isSmb ? "계정 또는 도메인\\계정" : "사용자 이름");
    userEdit.setText(src.user);
    box.addView(userEdit);
    EditText passEdit = new EditText(this);
    passEdit.setSingleLine();
    passEdit.setHint("새 비밀번호");
    passEdit.setInputType(129);
    box.addView(passEdit);
    dialog()
        .setTitle("계정 · 비밀번호 수정")
        .setView(box)
        .setPositiveButton(
            "확인 후 저장",
            (d, w) -> {
              String u = userEdit.getText().toString().trim();
              String p = passEdit.getText().toString();
              toast("연결을 확인하고 있습니다…");
              new Thread(
                  () -> {
                    try {
                      if (isSmb) {
                        jcifs.CIFSContext smbCtx = Archive.server(u, p);
                        try (jcifs.smb.SmbFile dir = new jcifs.smb.SmbFile(src.url, smbCtx)) {
                          dir.listFiles();
                        } finally {
                          try {
                            smbCtx.close();
                          } catch (Exception ignored) {
                          }
                        }
                      } else {
                        WebDav.list(src.url, WebDav.auth(u, p));
                      }
                      db.updateSourceAuth(src.id, u, p);
                      runOnUiThread(
                          () -> {
                            if (isDestroyed()) return;
                            if (!isSmb) setSourceMode(src.id, SOURCE_ON);
                            toast("계정 정보를 저장했습니다.");
                            scan(Collections.singletonList(src.id));
                          });
                    } catch (Exception ex) {
                      runOnUiThread(() -> alert("인증 확인 실패", Library.reason(ex)));
                    }
                  })
                  .start();
            })
        .setNegativeButton("취소", null)
        .show();
  }

  final Runnable refresh =
      () -> {
        if (!isDestroyed()
            && reader == null
            && settingsPage == SETTINGS_NONE
            && (dragController == null || !dragController.dragging)) library(true);
      };

  final Set<Long> scanning = new HashSet<>();

  final DownloadService.ScanListener scanListener =
      new DownloadService.ScanListener() {
        public void onScanChanged() {
          handler.removeCallbacks(refresh);
          handler.postDelayed(refresh, 2000);
        }

        public void onScanProgress(String bannerText) {
          runOnUiThread(
              () -> {
                if (isDestroyed() || loadingBook) return;
                scanMessage = bannerText;
                updateScanBanner();
              });
        }

        public void onScanFinished(List<Long> finishedIds, List<String> problems) {
          runOnUiThread(
              () -> {
                if (isDestroyed()) return;
                scanning.removeAll(finishedIds);
                if (!DownloadService.isScanning()) {
                  scanning.clear();
                  if (!loadingBook) scanMessage = "";
                }
                library(true);
                if (!problems.isEmpty()) alert("폴더를 읽을 수 없습니다", TextUtils.join("\n\n", problems));
              });
        }
      };

  boolean refreshSources(boolean pulled) {
    if (!scanning.isEmpty() || DownloadService.isScanning()) return false;
    List<Long> localIds = new ArrayList<>();
    List<Long> remoteIds = new ArrayList<>();
    int totalSources = 0;
    try (android.database.Cursor c =
        db.getReadableDatabase().rawQuery("SELECT id,url FROM sources", null)) {
      while (c.moveToNext()) {
        totalSources++;
        long id = c.getLong(0);
        String url = c.getString(1) == null ? "" : c.getString(1);
        if (WebDav.isUrl(url)) {
          if (sourceMode(id, url) == SOURCE_ON) remoteIds.add(id);
        } else {
          localIds.add(id);
        }
      }
    }
    if (totalSources == 0) {
      if (pulled) toast("연결된 폴더가 없습니다.");
      else addMenu();
      return false;
    }
    if (localIds.isEmpty() && remoteIds.isEmpty()) {
      toast("새로고침할 활성 폴더가 없습니다.");
      return false;
    }
    if (!remoteIds.isEmpty()
        && DownloadService.isWifiOnlyEnabled(this)
        && !DownloadService.isWifiOrUnmetered(this)) {
      List<Long> allIds = new ArrayList<>(localIds.size() + remoteIds.size());
      allIds.addAll(localIds);
      allIds.addAll(remoteIds);
      AlertDialog.Builder b =
          dialog()
              .setTitle("Wi-Fi 전용 모드")
              .setMessage(
                  "Wi-Fi 전용 모드가 켜져 있어 모바일 데이터에서 원격 폴더 새로고침을 보류했습니다.\n이번 한 번만 모바일 데이터로 진행할까요?")
              .setPositiveButton("1회 허용", (d, w) -> scan(allIds))
              .setNegativeButton("취소", null);
      if (!localIds.isEmpty()) {
        b.setNeutralButton("기기 폴더만 확인", (d, w) -> scan(localIds));
      }
      b.show();
      return false;
    }
    List<Long> ids = new ArrayList<>(localIds.size() + remoteIds.size());
    ids.addAll(localIds);
    ids.addAll(remoteIds);
    scan(ids);
    return true;
  }

  void scan(List<Long> ids) {
    List<Long> batch = new ArrayList<>();
    for (long id : ids) if (scanning.add(id)) batch.add(id);
    if (batch.isEmpty()) return;
    if (db == null) return;
    maybeRequestNotificationPermission();
    if (!loadingBook) {
      scanMessage = "표지 확인 중…";
      updateScanBanner();
    }
    DownloadService.setScanListener(scanListener);
    List<Long> started = DownloadService.enqueueScan(this, db, batch);
    if (started.isEmpty()) {
      scanning.clear();
      scanning.addAll(DownloadService.activeScanIds());
    }
  }

  void settings() {
    showSettingsPage(SETTINGS_LIBRARY, 0);
  }

  int defaultCoverMode() {
    int mode = prefs.getInt(Library.PREF_DEFAULT_COVER_MODE, Library.COVER_FIRST);
    return Math.max(Library.COVER_FIRST, Math.min(Library.COVER_RANDOM, mode));
  }

  void setDefaultCoverMode(int mode) {
    int clamped = Math.max(Library.COVER_FIRST, Math.min(Library.COVER_RANDOM, mode));
    prefs.edit().putInt(Library.PREF_DEFAULT_COVER_MODE, clamped).apply();
  }

  int applyAllSeriesCovers(int mode) {
    if (db == null) return 0;
    Set<Long> repIds = db.applyAllSeriesCovers(mode, new Random());
    if (repIds.isEmpty()) return 0;
    for (Library.Book b : books) b.rep = repIds.contains(b.id);
    for (Map.Entry<String, List<Library.Book>> e : groups.entrySet()) {
      for (Library.Book b : e.getValue()) b.rep = repIds.contains(b.id);
    }
    entries = Collections.emptyMap();
    ensureEntries();
    settingsDirty = true;
    return repIds.size();
  }

  void toast(String s) {
    Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
  }

  void shelves() {
    List<String> customShelves = db.strings("SELECT name FROM shelves ORDER BY name");
    List<String> items = new ArrayList<>();
    items.add("전체 책장");
    items.addAll(customShelves);
    int n = items.size();
    int createIdx = items.size();
    items.add("새 책장 만들기");
    int renameIdx = -1;
    int deleteCurrentIdx = -1;
    int deletePickIdx = -1;
    if (!shelf.isEmpty()) {
      renameIdx = items.size();
      items.add("현재 책장 이름 변경");
      deleteCurrentIdx = items.size();
      items.add("현재 책장 삭제");
    } else if (!customShelves.isEmpty()) {
      deletePickIdx = items.size();
      items.add("책장 삭제…");
    }
    final int fRenameIdx = renameIdx;
    final int fDeleteCurrentIdx = deleteCurrentIdx;
    final int fDeletePickIdx = deletePickIdx;
    choices(
        "책장",
        items.toArray(new String[0]),
        i -> {
          if (i < n) {
            detachDownloadAutoOpen();
            shelf = i == 0 ? "" : items.get(i);
            selected = "";
            gridIndex = gridOffset = 0;
            renderNow(false);
          } else if (i == createIdx) {
            createOrRenameShelf(true);
          } else if (i == fRenameIdx) {
            createOrRenameShelf(false);
          } else if (i == fDeleteCurrentIdx) {
            confirmDeleteShelf(shelf);
          } else if (i == fDeletePickIdx) {
            choices(
                "삭제할 책장 선택",
                customShelves.toArray(new String[0]),
                pick -> confirmDeleteShelf(customShelves.get(pick)));
          }
        });
  }

  void pickRating(Library.Book b) {
    int current = groupRating(b.grp);
    String[] labels = {
      "★★★★★  5점",
      "★★★★☆  4점",
      "★★★☆☆  3점",
      "★★☆☆☆  2점",
      "★☆☆☆☆  1점",
      "☆☆☆☆☆  0점"
    };
    int checked = 5 - Math.max(0, Math.min(5, current));
    dialog()
        .setTitle("별점 설정")
        .setSingleChoiceItems(
            labels,
            checked,
            (d, i) -> {
              int next = 5 - i;
              db.exec("UPDATE books SET rating=? WHERE grp=?", next, b.grp);
              List<Library.Book> group = groups.get(b.grp);
              if (group != null) {
                for (Library.Book item : group) item.rating = next;
                rebuildEntry(b.grp);
              }
              d.dismiss();
              renderNow(true);
            })
        .setNegativeButton("닫기", null)
        .show();
  }

  void manage(Library.Book b) {
    manageTargetBook = b;
    manageInDetail = !selected.isEmpty();
    showSettingsPage(SETTINGS_BOOK_MANAGE, 0);
  }

  void confirmDeleteBookCache(
      String targetName, Collection<String> files, long bytes, boolean partialOnly) {
    String title = partialOnly ? "미완료 캐시 지우기" : "원격 보관함에서 삭제";
    String msg =
        targetName
            + " ("
            + RemoteBooks.formatSize(bytes)
            + ")의 "
            + (partialOnly ? "미완료 임시 파일을 지웁니다." : "휴대폰 저장본을 지웁니다. 원본 파일은 유지됩니다.");
    dialog()
        .setTitle(title)
        .setMessage(msg)
        .setPositiveButton(
            "삭제",
            (d, w) -> {
              deleteRemoteCacheFiles(files);
              toast(partialOnly ? "미완료 캐시를 정리했습니다." : "원격 보관함에서 삭제했습니다.");
              refreshSettingsView();
            })
        .setNegativeButton("취소", null)
        .show();
  }

  void assignBookShelf(Library.Book b) {
    List<String> list = db.strings("SELECT name FROM shelves ORDER BY name");
    list.add(0, "책장 지정 해제");
    list.add("새 책장…");
    choices(
        "작품을 배치할 책장",
        list.toArray(new String[0]),
        p -> {
          if (p == list.size() - 1) {
            input(
                "새 책장",
                "",
                s -> {
                  if (!s.isEmpty()) {
                    db.exec("INSERT OR IGNORE INTO shelves VALUES(?)", s);
                    db.exec("UPDATE books SET shelf=? WHERE grp=?", s, b.grp);
                    List<Library.Book> group = groups.get(b.grp);
                    if (group != null) {
                      for (Library.Book item : group) item.shelf = s;
                      rebuildEntry(b.grp);
                    }
                    settingsDirty = true;
                    refreshSettingsView();
                  }
                });
          } else {
            String nextShelf = p == 0 ? "" : list.get(p);
            db.exec("UPDATE books SET shelf=? WHERE grp=?", nextShelf, b.grp);
            List<Library.Book> group = groups.get(b.grp);
            if (group != null) {
              for (Library.Book item : group) item.shelf = nextShelf;
              rebuildEntry(b.grp);
            }
            settingsDirty = true;
            refreshSettingsView();
          }
        });
  }

  void renameSeriesDialog(Library.Book b) {
    input(
        "시리즈명 변경",
        b.series,
        s -> {
          if (!s.isEmpty()) {
            db.exec("UPDATE books SET manualGroup=1,series=? WHERE grp=?", s, b.grp);
            List<Library.Book> group = groups.get(b.grp);
            if (group != null) {
              for (Library.Book item : group) {
                item.manualGroup = true;
                item.series = s;
              }
              rebuildEntry(b.grp);
            }
            settingsDirty = true;
            refreshSettingsView();
          }
        });
  }

  void mergeSeriesDialog(Library.Book b) {
    showMultiMergeDialog(b != null ? b.grp : null);
  }

  /**
   * 2개 이상으로 나뉜 작품을 검색·선택해 원하는 하나의 작품으로 합친다.
   * 합쳐진 책들은 선택한 대표 작품명을 따라 '원피스 1권'처럼 자동 통일된다.
   */
  void showMultiMergeDialog(String preselectedGrp) {
    if (groups.size() < 2) {
      toast("합칠 다른 작품이 없습니다.");
      return;
    }
    ensureEntries();
    List<String> allKeys = new ArrayList<>(groups.keySet());
    final String anchorTitle =
        preselectedGrp != null && groups.containsKey(preselectedGrp)
            ? Order.seriesKey(seriesDisplayName(preselectedGrp, groups.get(preselectedGrp)))
            : "";
    final Map<String, String> displayNames = new HashMap<>(allKeys.size() * 2);
    final Map<String, String> seriesKeys =
        anchorTitle.isEmpty() ? Collections.emptyMap() : new HashMap<>(allKeys.size() * 2);
    for (String k : allKeys) {
      String disp = seriesDisplayName(k, groups.get(k));
      displayNames.put(k, disp);
      if (!anchorTitle.isEmpty()) seriesKeys.put(k, Order.seriesKey(disp));
    }
    allKeys.sort(
        (a, b) -> {
          if (a.equals(b)) return 0;
          if (a.equals(preselectedGrp)) return -1;
          if (b.equals(preselectedGrp)) return 1;
          if (!anchorTitle.isEmpty()) {
            String ka = seriesKeys.getOrDefault(a, "");
            String kb = seriesKeys.getOrDefault(b, "");
            boolean simA = ka.contains(anchorTitle) || anchorTitle.contains(ka);
            boolean simB = kb.contains(anchorTitle) || anchorTitle.contains(kb);
            if (simA != simB) return simA ? -1 : 1;
          }
          return Order.natural(displayNames.getOrDefault(a, ""), displayNames.getOrDefault(b, ""));
        });

    LinkedHashSet<String> checked = new LinkedHashSet<>();
    if (preselectedGrp != null && groups.containsKey(preselectedGrp)) checked.add(preselectedGrp);

    LinearLayout box = col();
    pad(box, 16, 10);
    TextView hint = label("하나로 합칠 작품을 2개 이상 선택하세요.", 12, muted, false);
    hint.setPadding(dp(2), 0, dp(2), dp(8));
    box.addView(hint);

    EditText searchEdit = new EditText(this);
    searchEdit.setSingleLine();
    searchEdit.setHint("작품명 검색…");
    searchEdit.setTextSize(14);
    box.addView(searchEdit, new LinearLayout.LayoutParams(-1, -2));

    TextView countLabel = label("", 12, accent, true);
    countLabel.setPadding(dp(2), dp(6), dp(2), dp(6));
    box.addView(countLabel);

    ListView listView = new ListView(this);
    listView.setDividerHeight(dp(1));
    List<String> filtered = new ArrayList<>(allKeys);
    final AlertDialog[] dlgRef = new AlertDialog[1];

    Runnable syncButton =
        () -> {
          countLabel.setText(
              checked.isEmpty()
                  ? "선택된 작품 없음 (2개 이상 선택)"
                  : checked.size() + "개 선택됨" + (checked.size() < 2 ? " · 1개 더 선택하세요" : ""));
          if (dlgRef[0] != null) {
            Button pos = dlgRef[0].getButton(AlertDialog.BUTTON_POSITIVE);
            if (pos != null) pos.setEnabled(checked.size() >= 2);
          }
        };

    BaseAdapter adapter =
        new BaseAdapter() {
          public int getCount() {
            return filtered.size();
          }

          public Object getItem(int position) {
            return filtered.get(position);
          }

          public long getItemId(int position) {
            return position;
          }

          public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout itemRow =
                convertView instanceof LinearLayout ? (LinearLayout) convertView : row();
            CheckBox cb;
            ImageView thumb;
            TextView name;
            TextView sub;
            if (itemRow.getChildCount() == 0) {
              itemRow.setPadding(dp(4), dp(8), dp(6), dp(8));
              cb = new CheckBox(Main.this);
              cb.setFocusable(false);
              cb.setClickable(false);
              itemRow.addView(cb, -2, -2);
              thumb = new ImageView(Main.this);
              thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
              thumb.setBackgroundColor(surface);
              LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(30), dp(42));
              tlp.leftMargin = dp(4);
              tlp.rightMargin = dp(10);
              itemRow.addView(thumb, tlp);
              LinearLayout tx = col();
              name = label("", 14, ink, true);
              one(name);
              sub = label("", 12, muted, false);
              one(sub);
              tx.addView(name);
              tx.addView(sub);
              weight(itemRow, tx);
              itemRow.setTag(new Object[] {cb, thumb, name, sub});
            } else {
              Object[] tag = (Object[]) itemRow.getTag();
              cb = (CheckBox) tag[0];
              thumb = (ImageView) tag[1];
              name = (TextView) tag[2];
              sub = (TextView) tag[3];
            }
            String grpKey = filtered.get(position);
            List<Library.Book> list = groups.get(grpKey);
            cb.setChecked(checked.contains(grpKey));
            name.setText(seriesDisplayName(grpKey, list));
            int volCount = list == null ? 0 : list.size();
            sub.setText(volCount + "권");
            if (list != null && !list.isEmpty()) {
              SeriesEntry entry = entries.get(grpKey);
              loadCover(thumb, entry != null && entry.rep != null ? entry.rep : list.get(0));
            }
            return itemRow;
          }
        };
    listView.setAdapter(adapter);
    listView.setOnItemClickListener(
        (p, v, pos, id) -> {
          String k = filtered.get(pos);
          if (!checked.remove(k)) checked.add(k);
          adapter.notifyDataSetChanged();
          syncButton.run();
        });
    searchEdit.addTextChangedListener(
        new TextWatcher() {
          public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

          public void onTextChanged(CharSequence s, int a, int b, int c) {
            String q = s.toString().trim().toLowerCase(Locale.ROOT);
            filtered.clear();
            for (String k : allKeys) {
              String disp = seriesDisplayName(k, groups.get(k)).toLowerCase(Locale.ROOT);
              if (q.isEmpty() || disp.contains(q)) filtered.add(k);
            }
            adapter.notifyDataSetChanged();
          }

          public void afterTextChanged(Editable s) {}
        });
    int listH = Math.min(dp(340), (int) (getResources().getDisplayMetrics().heightPixels * 0.45f));
    box.addView(listView, new LinearLayout.LayoutParams(-1, listH));

    AlertDialog dlg =
        dialog()
            .setTitle("작품 합치기")
            .setView(box)
            .setPositiveButton(
                "합칠 기준 고르기",
                (d, w) -> {
                  if (checked.size() < 2) return;
                  pickMergeDestination(new ArrayList<>(checked));
                })
            .setNegativeButton("취소", null)
            .create();
    dlgRef[0] = dlg;
    dlg.setOnShowListener(d -> syncButton.run());
    syncButton.run();
    dlg.show();
  }

  private void pickMergeDestination(List<String> selectedGroups) {
    List<String> ordered = new ArrayList<>(selectedGroups);
    ordered.sort(
        (a, b) -> {
          int ca = groups.get(a) == null ? 0 : groups.get(a).size();
          int cb = groups.get(b) == null ? 0 : groups.get(b).size();
          int d = Integer.compare(cb, ca);
          return d != 0
              ? d
              : Order.natural(
                  seriesDisplayName(a, groups.get(a)), seriesDisplayName(b, groups.get(b)));
        });
    String[] labels = new String[ordered.size()];
    for (int i = 0; i < ordered.size(); i++) {
      String k = ordered.get(i);
      List<Library.Book> list = groups.get(k);
      int n = list == null ? 0 : list.size();
      labels[i] = seriesDisplayName(k, list) + " (" + n + "권)";
    }
    choices(
        "어떤 작품으로 합칠까요?",
        labels,
        idx -> {
          String destGrp = ordered.get(idx);
          int merged = mergeSeriesGroups(ordered, destGrp);
          if (merged > 0) {
            String destName = seriesDisplayName(destGrp, groups.get(destGrp));
            if (settingsPage != SETTINGS_NONE) {
              selected = destGrp;
              closeSettings();
            }
            library(true);
            toast("'" + destName + "'(으)로 " + merged + "개 작품을 합쳤습니다.");
          }
        });
  }

  /** 선택한 여러 시리즈 그룹을 지정한 대표 그룹(destGrp) 하나로 병합한다. */
  int mergeSeriesGroups(List<String> sourceGroups, String destGrp) {
    if (sourceGroups == null || destGrp == null || !groups.containsKey(destGrp)) return 0;
    List<Library.Book> destBooks = groups.get(destGrp);
    if (destBooks == null || destBooks.isEmpty()) return 0;
    String destDisplay = seriesDisplayName(destGrp, destBooks);
    String destSeries =
        destDisplay != null && !destDisplay.trim().isEmpty()
            ? destDisplay.trim()
            : destBooks.get(0).series;
    String destShelf = destBooks.get(0).shelf == null ? "" : destBooks.get(0).shelf;
    int mergedRating = groupRating(destGrp);
    int mergedCustomOrder = db.groupCustomOrder(destGrp);
    List<String> others = new ArrayList<>();
    for (String g : sourceGroups) {
      if (g != null && !g.equals(destGrp) && groups.containsKey(g)) {
        others.add(g);
        mergedRating = Math.max(mergedRating, groupRating(g));
      }
    }
    if (others.isEmpty()) return 0;
    android.database.sqlite.SQLiteDatabase sql = db.getWritableDatabase();
    sql.beginTransactionNonExclusive();
    try {
      db.exec(
          "UPDATE books SET manualGroup=1,series=?,rating=?,customOrder=? WHERE grp=?",
          destSeries,
          mergedRating,
          mergedCustomOrder,
          destGrp);
      for (String fromGrp : others) {
        db.exec(
            "UPDATE books SET manualGroup=1,grp=?,series=?,comicSeries='',shelf=CASE WHEN ?!='' THEN ? ELSE shelf END,rating=?,customOrder=?,rep=0 WHERE grp=?",
            destGrp,
            destSeries,
            destShelf,
            destShelf,
            mergedRating,
            mergedCustomOrder,
            fromGrp);
      }
      sql.setTransactionSuccessful();
    } finally {
      sql.endTransaction();
    }
    return others.size();
  }

  void splitVolumeFromSeries(Library.Book b) {
    db.exec(
        "UPDATE books SET manualGroup=1,grp=?,series=title,rep=0 WHERE id=?",
        "manual:" + b.id,
        b.id);
    selected = "manual:" + b.id;
    closeSettings();
    library(true);
  }

  void chooseCover(Library.Book b) {
    readerIO.execute(
        () -> {
          try {
            Archive a = db.open(b);
            runOnUiThread(() -> coverDialog(b, a));
          } catch (Exception ex) {
            runOnUiThread(() -> alert("표지 변경", Library.reason(ex)));
          }
        });
  }

  void coverDialog(Library.Book book, Archive a) {
    if (isDestroyed()) {
      try {
        a.close();
      } catch (Exception ignored) {
      }
      return;
    }
    ExecutorService queue = Executors.newSingleThreadExecutor();
    boolean[] active = {true};
    GridView g = new GridView(this);
    g.setNumColumns(GridView.AUTO_FIT);
    g.setColumnWidth(dp(92));
    pad(g, 6, 6);
    g.setAdapter(
        new BaseAdapter() {
          public int getCount() {
            return a.pages.size();
          }

          public Object getItem(int p) {
            return a.name(p);
          }

          public long getItemId(int p) {
            return p;
          }

          public View getView(int p, View old, ViewGroup parent) {
            LinearLayout tile = col();
            ImageView img = new ImageView(Main.this);
            tile.addView(img, -1, dp(110));
            TextView n = label((p + 1) + "쪽", 12, muted, false);
            n.setGravity(17);
            tile.addView(n);
            queue.execute(
                () -> {
                  if (!active[0]) return;
                  try {
                    Bitmap bitmap = a.decode(p, 120, 170);
                    runOnUiThread(
                        () -> {
                          if (active[0]) img.setImageBitmap(bitmap);
                        });
                  } catch (Exception ignored) {
                  }
                });
            return tile;
          }
        });
    AlertDialog dlg =
        dialog().setTitle("표지로 쓸 페이지").setView(g).setNegativeButton("닫기", null).create();
    g.setOnItemClickListener(
        (p, v, i, id) -> {
          queue.execute(
              () -> {
                try {
                  Bitmap bitmap = a.decode(i, 360, 500);
                  db.writeCover(book.id, bitmap);
                  db.exec("UPDATE books SET cover=? WHERE id=?", a.name(i), book.id);
                  runOnUiThread(() -> library(true));
                } catch (Exception e) {
                  runOnUiThread(() -> alert("표지 저장 실패", Library.reason(e)));
                }
              });
          dlg.dismiss();
        });
    dlg.setOnDismissListener(
        d -> {
          active[0] = false;
          queue.execute(
              () -> {
                try {
                  a.close();
                } catch (Exception ignored) {
                }
              });
          queue.shutdown();
        });
    dlg.show();
  }

  void maybeRequestNotificationPermission() {
    if (Build.VERSION.SDK_INT < 33 || prefs == null) return;
    if (prefs.getBoolean("askedNotifPerm", false)) return;
    if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
        == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
    prefs.edit().putBoolean("askedNotifPerm", true).apply();
    try {
      requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, 77);
    } catch (Exception ignored) {
    }
  }

  void syncKeepScreenOn() {
    boolean need =
        loadingBook
            || DownloadService.isRunning()
            || (reader != null && prefs != null && prefs.getBoolean("readerKeepScreenOn", false));
    if (need) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  }

  void applyReaderWindowOptions() {
    syncKeepScreenOn();
    if (reader != null && prefs != null && prefs.getBoolean("readerOrientationLock", false)) {
      int orientMode = prefs.getInt("readerOrientationMode", 0);
      setRequestedOrientation(
          orientMode == 1
              ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
              : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
    } else {
      setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }
  }

  void runWithWifiGuard(String actionLabel, Runnable onAllowed, Runnable onAllowedBypassWifi) {
    if (!DownloadService.isWifiOnlyEnabled(this) || DownloadService.isWifiOrUnmetered(this)) {
      onAllowed.run();
      return;
    }
    dialog()
        .setTitle("Wi-Fi 전용 모드")
        .setMessage(
            "Wi-Fi 전용 모드가 켜져 있어 모바일 데이터에서 "
                + actionLabel
                + "을(를) 보류했습니다.\n이번 한 번만 모바일 데이터로 진행할까요?")
        .setPositiveButton("1회 허용", (d, w) -> onAllowedBypassWifi.run())
        .setNegativeButton("취소", null)
        .show();
  }

  final DownloadService.Listener downloadListener =
      new DownloadService.Listener() {
        public void onDownloadProgress(int sessionId, String bannerText) {
          runOnUiThread(
              () -> {
                if (isDestroyed() || !DownloadService.isCurrentSession(sessionId)) return;
                activeDownloadSession = sessionId;
                scanMessage = bannerText;
                updateScanBanner();
              });
        }

        public void onDownloadBookSaved(int sessionId, long bookId, boolean openNow) {
          runOnUiThread(
              () -> {
                if (isDestroyed() || !DownloadService.isCurrentSession(sessionId)) return;
                activeDownloadSession = sessionId;
                if (downloadPopupOpen) refreshDownloadQueuePopup();
                if (reader == null) refreshRemoteEntries();
                if (openNow && bookId > 0 && db != null) {
                  Library.Book target = db.get(bookId);
                  if (target != null) openArchiveReady(target, requestId);
                }
              });
        }

        public void onDownloadFinished(
            int sessionId, long openBookId, int completedCount, boolean batch) {
          runOnUiThread(
              () -> {
                if (isDestroyed() || !DownloadService.isCurrentSession(sessionId)) return;
                boolean wasSilent = silentPrefetchSession;
                silentPrefetchSession = false;
                activeDownloadSession = 0;
                if (batch) {
                  loadingBook = false;
                  syncKeepScreenOn();
                  scanMessage =
                      DownloadService.isScanning() ? DownloadService.currentScanBanner() : "";
                  updateScanBanner();
                  if (reader == null) refreshRemoteEntries();
                  if (!wasSilent || reader == null) {
                    toast(
                        completedCount <= 1
                            ? "휴대폰 보관함에 저장했습니다."
                            : completedCount + "개 파일을 휴대폰 보관함에 저장했습니다.");
                  }
                } else {
                  syncKeepScreenOn();
                  Library.Book target = openBookId > 0 && db != null ? db.get(openBookId) : null;
                  if (target != null) {
                    openArchiveReady(target, requestId);
                  } else if (!openingReady) {
                    loadingBook = false;
                    syncKeepScreenOn();
                    scanMessage =
                        DownloadService.isScanning() ? DownloadService.currentScanBanner() : "";
                    updateScanBanner();
                    if (reader == null) refreshRemoteEntries();
                  }
                }
              });
        }

        public void onDownloadFailed(int sessionId, Exception e, boolean batch) {
          runOnUiThread(
              () -> {
                if (isDestroyed() || !DownloadService.isCurrentSession(sessionId)) return;
                boolean wasSilent = silentPrefetchSession;
                silentPrefetchSession = false;
                activeDownloadSession = 0;
                loadingBook = false;
                syncKeepScreenOn();
                scanMessage = scanning.isEmpty() ? "" : "표지 확인 중…";
                updateScanBanner();
                if (reader == null) refreshRemoteEntries();
                if (e instanceof InterruptedIOException || (wasSilent && reader != null)) return;
                if (e instanceof RemoteBooks.Incomplete) {
                  RemoteBooks.Incomplete x = (RemoteBooks.Incomplete) e;
                  alert(
                      batch ? "미리 받기가 중간에 끊겼습니다" : "받기가 중간에 끊겼습니다",
                      (x.total > 0 ? x.done * 100 / x.total : 0)
                          + "%까지 휴대폰에 저장했습니다. 다시 시도하면 이어서 받습니다.\n\n원인: "
                          + Library.reason(e));
                } else alert(batch ? "미리 받기 실패" : "책을 열 수 없습니다", Library.reason(e));
              });
        }

        public void onDownloadCancelled(int sessionId) {
          runOnUiThread(
              () -> {
                if (isDestroyed()
                    || (sessionId != activeDownloadSession
                        && !DownloadService.isCurrentSession(sessionId))) return;
                silentPrefetchSession = false;
                activeDownloadSession = 0;
                loadingBook = false;
                syncKeepScreenOn();
                scanMessage = scanning.isEmpty() ? "" : "표지 확인 중…";
                updateScanBanner();
              });
        }
      };

  void abortActiveDownload() {
    activeDownloadSession = 0;
    if (DownloadService.isRunning()) DownloadService.cancelActive(this);
  }

  void cancelLoadingBook() {
    requestId++;
    downloadCancelEpoch++;
    loadingBook = false;
    abortActiveDownload();
    syncKeepScreenOn();
    scanMessage = scanning.isEmpty() ? "" : "표지 확인 중…";
    updateScanBanner();
  }

  /** 뒤로가기·서랍 이동·다른 작품 탐색 시 자동 열기 예약만 해제하고 진행 중인 다운로드는 유지한다. */
  void detachDownloadAutoOpen() {
    if (DownloadService.isWaitingToOpen()) {
      requestId++;
      DownloadService.detachAutoOpen();
    }
  }

  /** 원격 책 여러 권을 열지 않고 백그라운드 포그라운드 서비스 대기열에 추가해 받아 둔다(기존 받기 취소 없음). */
  void prefetchRemoteBooks(List<Library.Book> targets) {
    if (targets == null || targets.isEmpty()) return;
    runWithWifiGuard(
        "미리 받기",
        () -> startPrefetchRemoteBooks(targets, false, false),
        () -> startPrefetchRemoteBooks(targets, true, false));
  }

  void prefetchRemoteBooksSilent(Library.Book next) {
    if (next == null) return;
    startPrefetchRemoteBooks(Collections.singletonList(next), false, true);
  }

  private void startPrefetchRemoteBooks(
      List<Library.Book> targets, boolean bypassWifiOnce, boolean silent) {
    if (targets == null || targets.isEmpty()) return;
    if (!silent) maybeRequestNotificationPermission();
    boolean alreadyRunning = DownloadService.isRunning();
    if (!alreadyRunning) {
      silentPrefetchSession = silent;
      loadingBook = true;
      syncKeepScreenOn();
      if (!silent) {
        scanMessage = "미리 받기를 시작합니다…";
        if (reader == null) updateScanBanner();
      }
    } else if (!silent) {
      silentPrefetchSession = false;
    }
    readerIO.execute(
        () -> {
          try {
            List<DownloadService.Target> jobTargets = new ArrayList<>(targets.size());
            Set<String> seenOuter = new HashSet<>();
            for (Library.Book b : targets) {
              if (isDestroyed()) return;
              if (RemoteBooks.has(this, b.url)) continue;
              if (!seenOuter.add(RemoteBooks.outer(b.url))) continue;
              jobTargets.add(
                  new DownloadService.Target(b.id, b.url, volumeTitle(b), db.httpAuth(b.source)));
            }
            if (isDestroyed()) return;
            if (jobTargets.isEmpty()) {
              runOnUiThread(
                  () -> {
                    if (isDestroyed()) return;
                    if (!DownloadService.isRunning()) {
                      loadingBook = false;
                      syncKeepScreenOn();
                      scanMessage = scanning.isEmpty() ? "" : "표지 확인 중…";
                      updateScanBanner();
                    }
                    if (!silent) toast("이미 모두 휴대폰 보관함에 있습니다.");
                  });
              return;
            }
            DownloadService.setListener(downloadListener);
            DownloadService.EnqueueResult res =
                DownloadService.enqueueBatch(this, jobTargets, bypassWifiOnce);
            activeDownloadSession = res.sessionId;
            runOnUiThread(
                () -> {
                  if (isDestroyed()) return;
                  if (res.sessionId > 0) {
                    loadingBook = true;
                    syncKeepScreenOn();
                    if (!silent) {
                      if (res.appended) {
                        if (res.addedCount > 0) {
                          toast(
                              "대기열에 "
                                  + res.addedCount
                                  + "권 추가했습니다 (남은 "
                                  + DownloadService.queuedCount()
                                  + "권)");
                        } else {
                          toast("이미 다운로드 중이거나 대기열에 있습니다.");
                        }
                      } else if (res.addedCount > 1) {
                        toast(res.addedCount + "권 미리 받기를 시작합니다.");
                      }
                    }
                  } else {
                    loadingBook = false;
                    syncKeepScreenOn();
                    scanMessage = scanning.isEmpty() ? "" : "표지 확인 중…";
                    updateScanBanner();
                    if (!silent) toast("이미 모두 휴대폰 보관함에 있습니다.");
                  }
                });
          } catch (Exception e) {
            runOnUiThread(
                () -> {
                  if (isDestroyed()) return;
                  if (!DownloadService.isRunning()) {
                    loadingBook = false;
                    syncKeepScreenOn();
                    scanMessage = scanning.isEmpty() ? "" : "표지 확인 중…";
                    updateScanBanner();
                  }
                  if (!silent) alert("미리 받기 실패", Library.reason(e));
                });
          }
        });
  }

  static String formatSpeed(long deltaBytes, long elapsedMs) {
    if (deltaBytes <= 0 || elapsedMs < 500) return "";
    double mbPerSec = (deltaBytes / (double) (1 << 20)) / (elapsedMs / 1000.0);
    if (mbPerSec < 0.05) return "";
    return String.format(Locale.KOREA, "  ·  %.1fMB/s", mbPerSec);
  }

  void open(Library.Book b) {
    boolean needDownload = WebDav.isUrl(b.url) && !RemoteBooks.has(this, b.url);
    if (needDownload) {
      runWithWifiGuard(
          "원격 책 다운로드",
          () -> openInternal(b, false),
          () -> openInternal(b, true));
      return;
    }
    openInternal(b, false);
  }

  private void openInternal(Library.Book b, boolean bypassWifiOnce) {
    remember();
    resumeDismissed = false;
    int token = ++requestId;
    int cancelEpoch = downloadCancelEpoch;
    boolean needDownload = WebDav.isUrl(b.url) && !RemoteBooks.has(this, b.url);
    if (needDownload) {
      maybeRequestNotificationPermission();
      silentPrefetchSession = false;
      loadingBook = true;
      scanMessage = reader != null ? volumeTitle(b) + " 받는 중…" : "책을 여는 중…";
      updateScanBanner();
      syncKeepScreenOn();
      readerIO.execute(
          () -> {
            try {
              String auth = db.httpAuth(b.source);
              if (cancelEpoch != downloadCancelEpoch || isDestroyed()) return;
              DownloadService.setListener(downloadListener);
              DownloadService.Target target =
                  new DownloadService.Target(b.id, b.url, volumeTitle(b), auth);
              if (token == requestId) {
                activeDownloadSession = DownloadService.startSingle(this, target, bypassWifiOnce);
              } else {
                DownloadService.EnqueueResult res =
                    DownloadService.enqueueBatch(
                        this, Collections.singletonList(target), bypassWifiOnce);
                activeDownloadSession = res.sessionId;
              }
            } catch (Exception e) {
              runOnUiThread(
                  () -> {
                    if (isDestroyed() || token != requestId) return;
                    if (!DownloadService.isRunning()) {
                      loadingBook = false;
                      syncKeepScreenOn();
                      scanMessage = scanning.isEmpty() ? "" : "표지 확인 중…";
                      updateScanBanner();
                    }
                    alert("책을 열 수 없습니다", Library.reason(e));
                  });
            }
          });
      return;
    }
    // 이미 휴대폰에 있는 책(로컬/보관함)을 열 때는 진행 중인 다운로드를 끊지 않고 자동 열기 예약만 해제한다.
    if (DownloadService.isWaitingToOpen()) {
      DownloadService.detachAutoOpen();
    }
    loadingBook = true;
    if (reader != null) {
      // 읽기 화면에서 휴대폰에 있는 권을 열 때는 순식간에 끝나므로 "~여는 중(취소)" 배너를 띄우지 않는다.
      // 대신 새 권이 열린 직후 같은 자리에 "다음 권/이전 권" 안내를 띄운다.
      scanMessage = DownloadService.isRunning() ? DownloadService.currentBanner() : "";
      hideReaderStatusBanner();
    } else {
      scanMessage = "책을 여는 중…";
      updateScanBanner();
    }
    openArchiveReady(b, token);
  }

  void openArchiveReady(Library.Book b, int token) {
    openingReady = true;
    final boolean openedFromRemoteCache = WebDav.isUrl(b.url) && RemoteBooks.has(this, b.url);
    readerIO.execute(
        () -> {
          try {
            if (token != requestId || isDestroyed()) return;
            Archive a = db.open(b);
            if (a.comicInfo != null && b.comicSeries.isEmpty() && b.comicNumber.isEmpty()) {
              db.applyComicInfo(b, a);
              b.comicSeries = a.comicInfo.series;
              b.comicNumber = a.comicInfo.number;
            }
            int pageCount = a.pages.size();
            long openedAt = System.currentTimeMillis();
            boolean nextDone = b.done;
            if (pageCount > b.pages && b.page < pageCount - 1) nextDone = false;
            db.exec(
                "UPDATE books SET pages=?,opened=?,done=? WHERE id=?",
                pageCount,
                openedAt,
                nextDone ? 1 : 0,
                b.id);
            final boolean finalDone = nextDone;
            runOnUiThread(
                () -> {
                  openingReady = false;
                  if (isDestroyed() || token != requestId) {
                    try {
                      a.close();
                    } catch (Exception ignored) {
                    }
                    return;
                  }
                  retriedCorruptBooks.remove(b.id);
                  boolean bgDownloading = DownloadService.isRunning();
                  loadingBook = bgDownloading;
                  scanMessage =
                      bgDownloading
                          ? DownloadService.currentBanner()
                          : (DownloadService.isScanning() ? DownloadService.currentScanBanner() : "");
                  if (reader != null) {
                    reader.saveSync();
                    syncBookInMemory(reader.book);
                    reader.close();
                  }
                  grid = null;
                  gridCovers = null;
                  gridAdapter = null;
                  gridVolumes = false;
                  shelfList = null;
                  sectionAdapter = null;
                  scanBanner = null;
                  readerStatusBar = null;
                  readerStatusText = null;
                  frame.removeAllViews();
                  b.pages = pageCount;
                  b.opened = openedAt;
                  b.done = finalDone;
                  syncBookInMemory(b);
                  reader = new Reader(this, a, b);
                  DownloadService.activeReaderOuterUrl =
                      WebDav.isUrl(b.url) ? RemoteBooks.outer(b.url) : "";
                  frame.addView(reader, -1, -1);
                  volumeHint = null;
                  clearReaderMenuRefs();
                  applyReaderWindowOptions();
                  immersive();
                  showVolumeHintIfPending(b);
                  reader.save();
                });
          } catch (Exception e) {
            boolean recoverCorrupt =
                openedFromRemoteCache
                    && !(e instanceof InterruptedIOException)
                    && retriedCorruptBooks.add(b.id);
            if (recoverCorrupt) {
              RemoteBooks.delete(this, RemoteBooks.fileName(b.url));
              WebDav.Cache.invalidate(this, b.url);
            }
            runOnUiThread(
                () -> {
                  openingReady = false;
                  if (isDestroyed() || token != requestId) return;
                  if (recoverCorrupt) {
                    toast("손상된 보관본을 정리하고 다시 받습니다…");
                    open(b);
                    return;
                  }
                  boolean bgDownloading = DownloadService.isRunning();
                  loadingBook = bgDownloading;
                  scanMessage =
                      bgDownloading
                          ? DownloadService.currentBanner()
                          : (DownloadService.isScanning() ? DownloadService.currentScanBanner() : "");
                  updateScanBanner();
                  if (e instanceof InterruptedIOException) return;
                  alert("책을 열 수 없습니다", Library.reason(e));
                });
          } finally {
            runOnUiThread(
                () -> {
                  if (token == requestId && !isDestroyed()) syncKeepScreenOn();
                });
          }
        });
  }

  static final int READER_LAYOUT =
      View.SYSTEM_UI_FLAG_LAYOUT_STABLE
          | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
          | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;

  void insetMenu(View bar, boolean top) {
    int edge = bar.getPaddingLeft(), vertical = bar.getPaddingTop();
    ViewCompat.setOnApplyWindowInsetsListener(
        bar,
        (view, windowInsets) -> {
          Insets safe =
              Insets.max(
                  windowInsets.getInsets(
                      WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()),
                  windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()));
          view.setPadding(
              edge + safe.left,
              vertical + (top ? safe.top : 0),
              edge + safe.right,
              vertical + (top ? 0 : safe.bottom));
          return windowInsets;
        });
  }

  void immersive() {
    readerImmersive = true;
    WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
    getWindow().setStatusBarColor(Color.TRANSPARENT);
    getWindow().setNavigationBarColor(Color.TRANSPARENT);
    WindowInsetsControllerCompat ctrl =
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
    ctrl.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    ctrl.hide(WindowInsetsCompat.Type.systemBars());
    if (Build.VERSION.SDK_INT < 30) {
      getWindow()
          .getDecorView()
          .setSystemUiVisibility(
              READER_LAYOUT
                  | View.SYSTEM_UI_FLAG_FULLSCREEN
                  | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                  | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }
  }

  void clearReaderMenuRefs() {
    overlay = topBar = null;
    readerTitleSlot = null;
    readerTitleText = null;
    readerInlineInfoHost = null;
    readerStackedInfoHost = null;
    readerInfoCard = null;
    readerInfoSplit = null;
    readerInfoSingle = null;
    readerInfoDivider = null;
    readerInfoLeftLine1 = null;
    readerInfoRightLine1 = null;
    readerInfoLeftBadge = null;
    readerInfoLeftName = null;
    readerInfoLeftMeta = null;
    readerInfoLeftEmpty = null;
    readerInfoRightBadge = null;
    readerInfoRightName = null;
    readerInfoRightMeta = null;
    readerInfoRightEmpty = null;
    readerInfoSingleBadge = null;
    readerInfoSingleName = null;
    readerInfoSingleMeta = null;
    readerInfoSplitMode = false;
  }

  boolean isReaderImageInfoEnabled() {
    return prefs != null && prefs.getBoolean(PREF_READER_IMAGE_INFO, false);
  }

  int readerAvailableWidthDp() {
    float density = getResources().getDisplayMetrics().density;
    if (frame != null && frame.getWidth() > 0 && density > 0f) {
      return Math.round(frame.getWidth() / density);
    }
    return getResources().getConfiguration().screenWidthDp;
  }

  boolean useInlineReaderImageInfo() {
    return readerAvailableWidthDp() >= READER_INFO_INLINE_MIN_DP;
  }

  static final class ImageInfoLayout {
    final boolean split;
    final int leftPage;
    final int rightPage;
    final int singlePage;
    /** 2쪽 분할 시 어느 쪽이 앞페이지(더 이른 페이지)인지: true=우측(우→좌), false=좌측(좌→우). */
    final boolean frontOnRight;

    ImageInfoLayout(
        boolean split, int leftPage, int rightPage, int singlePage, boolean frontOnRight) {
      this.split = split;
      this.leftPage = leftPage;
      this.rightPage = rightPage;
      this.singlePage = singlePage;
      this.frontOnRight = frontOnRight;
    }
  }

  /**
   * 현재 펼쳐진 페이지(spread)와 읽기 방향(rtl)에 맞춰 이미지 정보 배치 슬롯을 결정한다.
   * - 우→좌(rtl=true): 우측이 앞페이지(spread[0]), 좌측이 뒷페이지(spread[1])
   * - 좌→우(rtl=false): 좌측이 앞페이지(spread[0]), 우측이 뒷페이지(spread[1])
   */
  static ImageInfoLayout resolveImageInfoLayout(int[] spread, boolean rtl, boolean dualHalf) {
    if (spread == null || spread.length == 0) return new ImageInfoLayout(false, -1, -1, -1, rtl);
    if (spread.length >= 2) {
      int front = spread[0];
      int back = spread[1];
      return rtl
          ? new ImageInfoLayout(true, back, front, -1, true)
          : new ImageInfoLayout(true, front, back, -1, false);
    }
    int only = spread[0];
    if (dualHalf) {
      return rtl
          ? new ImageInfoLayout(true, -1, only, -1, true)
          : new ImageInfoLayout(true, only, -1, -1, false);
    }
    return new ImageInfoLayout(false, -1, -1, only, rtl);
  }

  static String formatImageDetail(Archive.PageMeta meta, boolean wideSpread) {
    if (meta == null) return "";
    StringBuilder sb = new StringBuilder();
    if (meta.hasDimensions()) sb.append(meta.width).append('×').append(meta.height);
    if (meta.bytes > 0) {
      if (sb.length() > 0) sb.append(" · ");
      sb.append(RemoteBooks.formatSize(meta.bytes));
    }
    String ext = Archive.extensionFormat(meta.name);
    if (meta.format != null && !meta.format.isEmpty() && !meta.format.equals(ext)) {
      if (sb.length() > 0) sb.append(" · ");
      sb.append(meta.format);
    }
    if (wideSpread) {
      if (sb.length() > 0) sb.append(" · ");
      sb.append("양면");
    }
    return sb.toString();
  }

  private GradientDrawable readerInfoBadgeBg(boolean front) {
    GradientDrawable d = new GradientDrawable();
    d.setCornerRadius(dp(5));
    d.setColor(front ? 0x26a6c8af : 0x1cffffff);
    return d;
  }

  private TextView makeReaderInfoBadge() {
    TextView badge = new TextView(this);
    badge.setTextSize(10f);
    badge.setIncludeFontPadding(false);
    badge.setTypeface(Typeface.create("sans-serif-medium", 0));
    badge.setSingleLine();
    badge.setPadding(dp(5), dp(1.5f), dp(5), dp(1.5f));
    return badge;
  }

  private TextView makeReaderInfoName(int gravity) {
    TextView name = new TextView(this);
    name.setTextSize(11.5f);
    name.setTextColor(0xfff2f1e9);
    name.setIncludeFontPadding(false);
    name.setTypeface(Typeface.create("sans-serif-medium", 0));
    name.setSingleLine();
    name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
    name.setGravity(gravity);
    return name;
  }

  private TextView makeReaderInfoMeta(int gravity) {
    TextView meta = new TextView(this);
    meta.setTextSize(10.5f);
    meta.setTextColor(0xa6f2f1e9);
    meta.setIncludeFontPadding(false);
    meta.setSingleLine();
    meta.setEllipsize(TextUtils.TruncateAt.END);
    meta.setGravity(gravity);
    return meta;
  }

  private View buildReaderImageInfoCard() {
    FrameLayout card =
        new FrameLayout(this) {
          @Override
          protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxPx = dp(readerInfoSplitMode ? 560 : 380);
            int mode = MeasureSpec.getMode(widthMeasureSpec);
            int size = MeasureSpec.getSize(widthMeasureSpec);
            if (mode != MeasureSpec.UNSPECIFIED && size > maxPx) {
              widthMeasureSpec = MeasureSpec.makeMeasureSpec(maxPx, mode);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
          }
        };
    card.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
    GradientDrawable bgCard = new GradientDrawable();
    bgCard.setColor(0x16ffffff);
    bgCard.setCornerRadius(dp(11));
    bgCard.setStroke(dp(1), 0x24ffffff);
    card.setBackground(bgCard);
    card.setPadding(dp(10), dp(4.5f), dp(10), dp(4.5f));

    // 1. 2페이지 책 펼침 분할 뷰 (좌 | 우 50:50 대칭 배치)
    LinearLayout split = new LinearLayout(this);
    split.setOrientation(LinearLayout.HORIZONTAL);
    split.setGravity(Gravity.CENTER_VERTICAL);
    split.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);

    // 좌측 페이지 슬롯 (바깥쪽 왼쪽에 페이지 배지, 안쪽으로 파일명/상세)
    LinearLayout leftCol = col();
    leftCol.setPadding(0, 0, dp(9), 0);
    leftCol.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    LinearLayout leftLine1 = row();
    leftLine1.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
    leftLine1.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
    readerInfoLeftBadge = makeReaderInfoBadge();
    LinearLayout.LayoutParams lbLp = new LinearLayout.LayoutParams(-2, -2);
    lbLp.rightMargin = dp(6);
    leftLine1.addView(readerInfoLeftBadge, lbLp);
    readerInfoLeftName = makeReaderInfoName(Gravity.START);
    leftLine1.addView(readerInfoLeftName, new LinearLayout.LayoutParams(0, -2, 1f));
    leftCol.addView(leftLine1, -1, -2);
    readerInfoLeftMeta = makeReaderInfoMeta(Gravity.START);
    LinearLayout.LayoutParams lmLp = new LinearLayout.LayoutParams(-1, -2);
    lmLp.topMargin = dp(2);
    leftCol.addView(readerInfoLeftMeta, lmLp);
    readerInfoLeftEmpty = label("—", 11, 0x44f2f1e9, false);
    readerInfoLeftEmpty.setGravity(Gravity.CENTER);
    readerInfoLeftEmpty.setVisibility(View.GONE);
    leftCol.addView(readerInfoLeftEmpty, -1, -2);
    readerInfoLeftLine1 = leftLine1;
    split.addView(leftCol, new LinearLayout.LayoutParams(0, -2, 1f));

    // 가운데 책 접힘선 디바이더
    readerInfoDivider = new View(this);
    readerInfoDivider.setBackgroundColor(0x2cffffff);
    split.addView(readerInfoDivider, new LinearLayout.LayoutParams(dp(1), dp(22)));

    // 우측 페이지 슬롯 (바깥쪽 오른쪽에 페이지 배지, 안쪽으로 파일명/상세 — 실제 책 여백 대칭)
    LinearLayout rightCol = col();
    rightCol.setPadding(dp(9), 0, 0, 0);
    rightCol.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
    LinearLayout rightLine1 = row();
    rightLine1.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
    rightLine1.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
    readerInfoRightName = makeReaderInfoName(Gravity.END);
    rightLine1.addView(readerInfoRightName, new LinearLayout.LayoutParams(0, -2, 1f));
    readerInfoRightBadge = makeReaderInfoBadge();
    LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(-2, -2);
    rbLp.leftMargin = dp(6);
    rightLine1.addView(readerInfoRightBadge, rbLp);
    rightCol.addView(rightLine1, -1, -2);
    readerInfoRightMeta = makeReaderInfoMeta(Gravity.END);
    LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(-1, -2);
    rmLp.topMargin = dp(2);
    rightCol.addView(readerInfoRightMeta, rmLp);
    readerInfoRightEmpty = label("—", 11, 0x44f2f1e9, false);
    readerInfoRightEmpty.setGravity(Gravity.CENTER);
    readerInfoRightEmpty.setVisibility(View.GONE);
    rightCol.addView(readerInfoRightEmpty, -1, -2);
    readerInfoRightLine1 = rightLine1;
    split.addView(rightCol, new LinearLayout.LayoutParams(0, -2, 1f));

    readerInfoSplit = split;
    card.addView(split, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));

    // 2. 단면/양면 단일 이미지 뷰 (가운데 정렬)
    LinearLayout single = col();
    single.setGravity(Gravity.CENTER_HORIZONTAL);
    LinearLayout singleLine1 = row();
    singleLine1.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
    singleLine1.setGravity(Gravity.CENTER);
    readerInfoSingleBadge = makeReaderInfoBadge();
    LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-2, -2);
    sbLp.rightMargin = dp(6);
    singleLine1.addView(readerInfoSingleBadge, sbLp);
    readerInfoSingleName = makeReaderInfoName(Gravity.CENTER_HORIZONTAL);
    singleLine1.addView(readerInfoSingleName, new LinearLayout.LayoutParams(-2, -2));
    single.addView(singleLine1, -2, -2);
    readerInfoSingleMeta = makeReaderInfoMeta(Gravity.CENTER_HORIZONTAL);
    LinearLayout.LayoutParams smLp = new LinearLayout.LayoutParams(-2, -2);
    smLp.topMargin = dp(2);
    single.addView(readerInfoSingleMeta, smLp);

    readerInfoSingle = single;
    card.addView(single, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));

    return card;
  }

  private void bindSplitSlot(
      int pageIdx,
      boolean isFront,
      View line1,
      TextView badge,
      TextView name,
      TextView metaView,
      TextView emptyView) {
    if (pageIdx < 0 || reader == null) {
      line1.setVisibility(View.GONE);
      metaView.setVisibility(View.GONE);
      emptyView.setVisibility(View.VISIBLE);
      return;
    }
    Archive.PageMeta meta = reader.pageInfo(pageIdx);
    line1.setVisibility(View.VISIBLE);
    emptyView.setVisibility(View.GONE);
    badge.setText((pageIdx + 1) + "p");
    badge.setTextColor(isFront ? 0xffa6c8af : 0xd8f2f1e9);
    badge.setBackground(readerInfoBadgeBg(isFront));
    name.setText(meta.name);
    String detail = formatImageDetail(meta, false);
    if (detail.isEmpty()) {
      metaView.setVisibility(View.GONE);
    } else {
      metaView.setText(detail);
      metaView.setVisibility(View.VISIBLE);
    }
  }

  void toggleReaderImageInfo() {
    if (reader == null || overlay == null || prefs == null) return;
    boolean next = !isReaderImageInfoEnabled();
    prefs.edit().putBoolean(PREF_READER_IMAGE_INFO, next).apply();
    if (readerTitleSlot != null) {
      readerTitleSlot.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
    }
    syncReaderImageInfoLayout(next);
    if (next) updateReaderImageInfo();
  }

  void syncReaderImageInfoLayout(boolean animateReveal) {
    if (overlay == null || readerTitleSlot == null || readerTitleText == null || readerInfoCard == null)
      return;
    boolean show = isReaderImageInfoEnabled();
    boolean inline = useInlineReaderImageInfo();
    String bookTitle = reader != null ? volumeTitle(reader.book) : "";
    readerTitleSlot.setContentDescription(
        bookTitle + (show ? " · 이미지 정보 숨기기" : " · 이미지 정보 보기"));

    LinearLayout.LayoutParams titleLp =
        (LinearLayout.LayoutParams) readerTitleSlot.getLayoutParams();
    if (show && inline) {
      titleLp.width = LinearLayout.LayoutParams.WRAP_CONTENT;
      titleLp.weight = 0f;
      int wDp = readerAvailableWidthDp();
      int maxTitleDp = Math.max(104, Math.min(220, Math.round(wDp * 0.22f)));
      readerTitleText.setMaxWidth(dp(maxTitleDp));
    } else {
      titleLp.width = 0;
      titleLp.weight = 1f;
      readerTitleText.setMaxWidth(Integer.MAX_VALUE);
    }
    readerTitleSlot.setLayoutParams(titleLp);

    if (!show) {
      readerInfoCard.animate().cancel();
      readerInlineInfoHost.setVisibility(View.GONE);
      readerStackedInfoHost.setVisibility(View.GONE);
      return;
    }

    FrameLayout targetHost = inline ? readerInlineInfoHost : readerStackedInfoHost;
    FrameLayout otherHost = inline ? readerStackedInfoHost : readerInlineInfoHost;
    otherHost.setVisibility(View.GONE);
    if (readerInfoCard.getParent() != targetHost) {
      if (readerInfoCard.getParent() instanceof ViewGroup) {
        ((ViewGroup) readerInfoCard.getParent()).removeView(readerInfoCard);
      }
      targetHost.addView(
          readerInfoCard,
          new FrameLayout.LayoutParams(
              FrameLayout.LayoutParams.MATCH_PARENT,
              FrameLayout.LayoutParams.WRAP_CONTENT,
              Gravity.CENTER));
    }
    targetHost.setVisibility(View.VISIBLE);
    if (animateReveal) {
      readerInfoCard.animate().cancel();
      readerInfoCard.setAlpha(0f);
      readerInfoCard.setTranslationY(-dp(3));
      readerInfoCard
          .animate()
          .alpha(1f)
          .translationY(0f)
          .setDuration(150)
          .setInterpolator(new DecelerateInterpolator())
          .start();
    } else {
      readerInfoCard.setAlpha(1f);
      readerInfoCard.setTranslationY(0f);
    }
  }

  void updateReaderImageInfo() {
    if (reader == null || overlay == null || readerInfoCard == null || !isReaderImageInfoEnabled())
      return;
    int[] s = reader.spread(reader.page);
    boolean dualHalf = reader.isDualHalfSingle(s);
    ImageInfoLayout layout = resolveImageInfoLayout(s, reader.rtl, dualHalf);
    readerInfoSplitMode = layout.split;
    if (layout.split) {
      readerInfoSplit.setVisibility(View.VISIBLE);
      readerInfoSingle.setVisibility(View.GONE);
      bindSplitSlot(
          layout.leftPage,
          !layout.frontOnRight,
          readerInfoLeftLine1,
          readerInfoLeftBadge,
          readerInfoLeftName,
          readerInfoLeftMeta,
          readerInfoLeftEmpty);
      bindSplitSlot(
          layout.rightPage,
          layout.frontOnRight,
          readerInfoRightLine1,
          readerInfoRightBadge,
          readerInfoRightName,
          readerInfoRightMeta,
          readerInfoRightEmpty);
    } else if (layout.singlePage >= 0) {
      readerInfoSplit.setVisibility(View.GONE);
      readerInfoSingle.setVisibility(View.VISIBLE);
      int p = layout.singlePage;
      Archive.PageMeta meta = reader.pageInfo(p);
      boolean wideSpread = reader.dual() && reader.landscape.get(p);
      readerInfoSingleBadge.setText((p + 1) + "p");
      readerInfoSingleBadge.setTextColor(0xffa6c8af);
      readerInfoSingleBadge.setBackground(readerInfoBadgeBg(true));
      readerInfoSingleName.setText(meta.name);
      String detail = formatImageDetail(meta, wideSpread);
      if (detail.isEmpty()) {
        readerInfoSingleMeta.setVisibility(View.GONE);
      } else {
        readerInfoSingleMeta.setText(detail);
        readerInfoSingleMeta.setVisibility(View.VISIBLE);
      }
    }
    boolean inline = useInlineReaderImageInfo();
    readerInfoCard.setMinimumWidth(inline && !layout.split ? dp(180) : 0);
    if (readerInfoCard.getLayoutParams() instanceof FrameLayout.LayoutParams) {
      FrameLayout.LayoutParams clp = (FrameLayout.LayoutParams) readerInfoCard.getLayoutParams();
      int targetW =
          (inline && !layout.split)
              ? FrameLayout.LayoutParams.WRAP_CONTENT
              : FrameLayout.LayoutParams.MATCH_PARENT;
      if (clp.width != targetW) {
        clp.width = targetW;
        readerInfoCard.setLayoutParams(clp);
      }
    }
    readerInfoCard.requestLayout();
  }

  void refreshReaderImageInfo() {
    if (reader != null && overlay != null && isReaderImageInfoEnabled()) {
      updateReaderImageInfo();
    }
  }

  void toggleReaderMenu() {
    if (reader == null) return;
    if (overlay != null) {
      frame.removeView(overlay);
      frame.removeView(topBar);
      clearReaderMenuRefs();
      immersive();
      return;
    }
    readerImmersive = false;
    int fg = 0xfff6f7f4;
    LinearLayout topWrap = col();
    topWrap.setClickable(true);
    topWrap.setBackgroundColor(0xee202421);
    pad(topWrap, 6, 2);

    LinearLayout mainRow = row();
    mainRow.setMinimumHeight(dp(46));
    icon(mainRow, "back", "서재로", fg, this::leaveReader);

    LinearLayout titleSlot = row();
    titleSlot.setMinimumHeight(dp(44));
    titleSlot.setPadding(dp(6), dp(2), dp(8), dp(2));
    titleSlot.setClickable(true);
    titleSlot.setFocusable(true);
    android.util.TypedValue ripple = new android.util.TypedValue();
    if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) {
      titleSlot.setBackgroundResource(ripple.resourceId);
    }
    TextView title = label(volumeTitle(reader.book), 16, fg, true);
    one(title);
    titleSlot.addView(title, new LinearLayout.LayoutParams(-2, -2));
    titleSlot.setOnClickListener(v -> toggleReaderImageInfo());
    weight(mainRow, titleSlot);
    readerTitleSlot = titleSlot;
    readerTitleText = title;

    readerInlineInfoHost = new FrameLayout(this);
    readerInlineInfoHost.setVisibility(View.GONE);
    LinearLayout.LayoutParams inlineLp = new LinearLayout.LayoutParams(0, -2, 1f);
    inlineLp.leftMargin = dp(8);
    inlineLp.rightMargin = dp(8);
    mainRow.addView(readerInlineInfoHost, inlineLp);

    directionButton = action("", this::pickDirection);
    directionButton.setTextColor(fg);
    mainRow.addView(directionButton);
    icon(mainRow, "more", "읽기 설정", fg, this::readerSettings);
    topWrap.addView(mainRow, -1, -2);

    readerStackedInfoHost = new FrameLayout(this);
    readerStackedInfoHost.setVisibility(View.GONE);
    LinearLayout.LayoutParams stackedLp = new LinearLayout.LayoutParams(-1, -2);
    stackedLp.setMargins(dp(8), dp(2), dp(8), dp(6));
    topWrap.addView(readerStackedInfoHost, stackedLp);

    readerInfoCard = buildReaderImageInfoCard();

    topBar = topWrap;
    insetMenu(topWrap, true);
    frame.addView(topWrap, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
    LinearLayout bottom = row();
    bottom.setClickable(true);
    bottom.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
    pad(bottom, 8, 2);
    bottom.setBackgroundColor(0xee202421);
    indicator = label("", 13, fg, true);
    indicator.setSingleLine();
    bottom.addView(indicator);
    seek = new SeekBar(this);
    seek.setContentDescription("페이지 탐색");
    seek.setMax(reader.count() - 1);
    bottom.addView(seek, new LinearLayout.LayoutParams(0, dp(48), 1));
    TextView mark = action("책갈피", this::marks);
    mark.setTextColor(fg);
    pad(mark, 6, 8);
    mark.setMinWidth(dp(48));
    bottom.addView(mark);
    TextView opt = action("보기 설정", this::readerSettings);
    opt.setTextColor(fg);
    pad(opt, 6, 8);
    bottom.addView(opt);
    seek.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          public void onStartTrackingTouch(SeekBar s) {
            indicator.setWidth(indicator.getWidth());
          }

          public void onStopTrackingTouch(SeekBar s) {
            indicator.setMinWidth(0);
            indicator.setMaxWidth(Integer.MAX_VALUE);
            if (reader != null) reader.seek(s.getProgress());
            readerStatus();
          }

          public void onProgressChanged(SeekBar s, int p, boolean user) {
            if (user && reader != null) indicator.setText((p + 1) + " / " + reader.count());
          }
        });
    insetMenu(bottom, false);
    overlay = bottom;
    frame.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
    // Edge-to-edge를 유지해 일반 세로 모드에서도 네비게이션 바가 만화 화면을 밀어올리지 않고 위에 겹쳐 표시된다.
    WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
    getWindow().setStatusBarColor(Color.TRANSPARENT);
    getWindow().setNavigationBarColor(Color.TRANSPARENT);
    WindowInsetsControllerCompat ctrl =
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
    ctrl.setAppearanceLightStatusBars(false);
    ctrl.setAppearanceLightNavigationBars(false);
    ctrl.show(WindowInsetsCompat.Type.systemBars());
    if (Build.VERSION.SDK_INT < 30) {
      getWindow().getDecorView().setSystemUiVisibility(READER_LAYOUT);
    }
    ViewCompat.requestApplyInsets(frame);
    readerStatus();
  }

  void maybeAutoPrefetchNextVolume() {
    if (reader == null || !DownloadService.isAutoPrefetchNextEnabled(this)) return;
    int total = reader.count();
    if (total <= 0) return;
    int[] s = reader.spread(reader.page);
    int reached = s.length > 0 ? s[s.length - 1] + 1 : reader.page + 1;
    boolean nearEnd = reached * 100 >= total * 70 || (total <= 3 && reached >= total - 1);
    if (!nearEnd) return;
    List<Library.Book> group = seriesVolumesForReader(reader.book);
    Library.Book next = null;
    for (int i = 0; i + 1 < group.size(); i++) {
      if (group.get(i).id == reader.book.id) {
        next = group.get(i + 1);
        break;
      }
    }
    if (next == null || !WebDav.isUrl(next.url)) return;
    if (sourceMode(next.source, next.url) != SOURCE_ON) return;
    if (RemoteBooks.has(this, next.url) || DownloadService.isQueuedOrDownloading(next.url)) return;
    if (DownloadService.isWifiOnlyEnabled(this) && !DownloadService.isWifiOrUnmetered(this)) return;
    if (!autoPrefetchedIds.add(next.id)) return;
    prefetchRemoteBooksSilent(next);
  }

  @Override
  public boolean dispatchKeyEvent(KeyEvent event) {
    if (reader != null
        && settingsPage == SETTINGS_NONE
        && touchZoneOverlay == null
        && prefs != null
        && prefs.getBoolean("volumeKeyTurn", false)) {
      int code = event.getKeyCode();
      boolean invert = prefs.getBoolean("volumeKeyInvert", false);
      int dir = 0;
      if (code == KeyEvent.KEYCODE_VOLUME_DOWN) dir = invert ? -1 : 1;
      else if (code == KeyEvent.KEYCODE_VOLUME_UP) dir = invert ? 1 : -1;
      else if (code == KeyEvent.KEYCODE_PAGE_DOWN
          || code == KeyEvent.KEYCODE_SPACE
          || code == KeyEvent.KEYCODE_MEDIA_NEXT) dir = 1;
      else if (code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) dir = -1;
      else if (code == KeyEvent.KEYCODE_DPAD_LEFT) dir = reader.rtl ? 1 : -1;
      else if (code == KeyEvent.KEYCODE_DPAD_RIGHT) dir = reader.rtl ? -1 : 1;
      else if (code == KeyEvent.KEYCODE_DPAD_DOWN) dir = 1;
      else if (code == KeyEvent.KEYCODE_DPAD_UP) dir = -1;
      if (dir != 0) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) reader.turnByKey(dir);
        return true;
      }
    }
    return super.dispatchKeyEvent(event);
  }

  void readerStatus() {
    maybeAutoPrefetchNextVolume();
    if (reader == null || overlay == null) return;
    int[] s = reader.spread(reader.page);
    directionButton.setText(reader.rtl ? "읽기 방향  ←" : "읽기 방향  →");
    directionButton.setContentDescription("읽기 방향  " + directionLabel(reader.rtl));
    String range = s.length == 1 ? "" + (s[0] + 1) : (s[0] + 1) + "–" + (s[1] + 1);
    if (s.length == 1 && reader.isSplitPage(s[0])) {
      range += " (" + (reader.splitStep + 1) + "/2)";
    }
    indicator.setText(
        range
            + " / "
            + reader.count()
            + " · "
            + Math.round(100f * (s[s.length - 1] + 1) / reader.count())
            + "%");
    seek.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
    seek.setScaleX(reader.rtl ? -1f : 1f);
    seek.setProgress(reader.page);
    syncReaderImageInfoLayout(false);
    updateReaderImageInfo();
  }

  TextView directionButton;

  String directionLabel(boolean rtl) {
    return rtl ? "←  오른쪽에서 왼쪽" : "→  왼쪽에서 오른쪽";
  }

  void pickDirection() {
    AlertDialog.Builder builder = dialog();
    LinearLayout box = col();
    pad(box, 20, 6);
    RadioGroup directions = new RadioGroup(builder.getContext());
    box.addView(directions);
    RadioButton right = new RadioButton(builder.getContext()),
        left = new RadioButton(builder.getContext());
    right.setId(View.generateViewId());
    left.setId(View.generateViewId());
    right.setText(directionLabel(true));
    left.setText(directionLabel(false));
    directions.addView(right);
    directions.addView(left);
    directions.check(reader.rtl ? right.getId() : left.getId());
    CheckBox only = new CheckBox(builder.getContext());
    only.setText("이 작품에만 적용 · 모든 권");
    only.setChecked(prefs.contains(reader.directionKey()));
    box.addView(only);
    only.setOnCheckedChangeListener(
        (v, checked) -> {
          if (!checked)
            directions.check(prefs.getBoolean("rtl", true) ? right.getId() : left.getId());
        });
    builder
        .setTitle("읽기 방향")
        .setView(box)
        .setNegativeButton("취소", null)
        .setPositiveButton(
            "저장", (v, i) -> reader.saveDirection(right.isChecked(), only.isChecked()))
        .show();
  }

  String tapZoneSummary() {
    float l = reader != null ? reader.tapLeft : prefs.getFloat("tapLeft", 0.33f);
    float r = reader != null ? reader.tapRight : prefs.getFloat("tapRight", 0.67f);
    int lp = Math.round(l * 100f);
    int rp = Math.round((1f - r) * 100f);
    int cp = Math.max(0, 100 - lp - rp);
    return lp + "% · " + cp + "% · " + rp + "%";
  }

  void openTouchZoneEditor() {
    if (reader == null || frame == null) return;
    if (overlay != null) toggleReaderMenu();
    closeTouchZoneEditor();
    touchZoneOverlay =
        new TouchZoneOverlay(
            this,
            reader.tapLeft,
            reader.tapRight,
            reader.rtl,
            reader.doubleZoom,
            new TouchZoneOverlay.Listener() {
              public void onSave(float left, float right) {
                float[] clamped = Reader.clampTapZones(left, right);
                prefs.edit().putFloat("tapLeft", clamped[0]).putFloat("tapRight", clamped[1]).apply();
                if (reader != null) reader.readGestures();
                closeTouchZoneEditor();
                toast("터치 범위를 저장했습니다.");
              }

              public void onCancel() {
                closeTouchZoneEditor();
              }
            });
    frame.addView(touchZoneOverlay, new FrameLayout.LayoutParams(-1, -1));
    touchZoneOverlay.requestApplyInsets();
  }

  void closeTouchZoneEditor() {
    if (touchZoneOverlay != null) {
      if (frame != null) frame.removeView(touchZoneOverlay);
      touchZoneOverlay = null;
    }
  }

  void readerSettings() {
    showSettingsPage(SETTINGS_READER, 0);
  }

  void turnEffects() {
    choices(
        "페이지 넘김 효과",
        new String[] {"드래그로 넘길 때", "탭으로 넘길 때"},
        i ->
            pick(
                i == 0 ? "드래그로 넘길 때" : "탭으로 넘길 때",
                i == 0 ? "effect" : "tapEffect",
                new String[] {"종이 넘김", "슬라이드", "즉시 전환"},
                reader::optionsChanged));
  }

  void gestureSettings() {
    AlertDialog.Builder builder = dialog();
    ScrollView scroll = new ScrollView(builder.getContext());
    LinearLayout box = col();
    pad(box, 20, 4);
    scroll.addView(box);
    addGestureSwitch(box, "좌우 탭으로 페이지 넘기기", "tapTurn", true);
    box.addView(action("페이지 넘김 효과 설정", this::turnEffects));
    addGestureSwitch(box, "좌우 스와이프로 페이지 넘기기", "swipeTurn", true);
    addGestureSwitch(box, "가운데 더블 탭으로 확대·축소", "doubleZoom", false);
    addGestureSwitch(box, "두 손가락으로 확대·축소", "pinchZoom", true);
    addGestureSwitch(box, "왼쪽 가장자리에서 위아래로 밝기 조절", "brightnessGesture", false);
    final AlertDialog[] holder = new AlertDialog[1];
    box.addView(
        action(
            "터치 범위 설정 (" + tapZoneSummary() + ")",
            () -> {
              if (holder[0] != null) holder[0].dismiss();
              openTouchZoneEditor();
            }));
    holder[0] = builder.setTitle("터치·제스처 설정").setView(scroll).setPositiveButton("완료", null).show();
  }

  void addGestureSwitch(LinearLayout box, String title, String key, boolean initial) {
    Switch control = new Switch(dialog().getContext());
    control.setText(title);
    control.setTextSize(15);
    control.setTextColor(ink);
    control.setMinHeight(dp(48));
    control.setSwitchPadding(dp(10));
    control.setChecked(prefs.getBoolean(key, initial));
    box.addView(control, -1, -2);
    control.setOnCheckedChangeListener(
        (view, on) -> {
          prefs.edit().putBoolean(key, on).apply();
          reader.readGestures();
        });
  }

  void marks() {
    long id = reader.book.id;
    int page = reader.page;
    List<String> marks = db.strings("SELECT page FROM marks WHERE book=? ORDER BY page", "" + id);
    boolean exists = marks.contains("" + page);
    List<String> labels = new ArrayList<>();
    labels.add(exists ? "현재 책갈피 삭제" : "현재 쪽에 책갈피 추가");
    for (String mark : marks) labels.add((Integer.parseInt(mark) + 1) + "쪽");
    choices(
        "책갈피",
        labels.toArray(new String[0]),
        i -> {
          if (i > 0) reader.seek(Integer.parseInt(marks.get(i - 1)));
          else {
            if (exists) db.exec("DELETE FROM marks WHERE book=? AND page=?", id, page);
            else db.exec("INSERT OR IGNORE INTO marks VALUES(?,?)", id, page);
            toast(exists ? "책갈피를 삭제했습니다." : "책갈피를 추가했습니다.");
          }
        });
  }

  List<Library.Book> seriesVolumesForReader(Library.Book current) {
    List<Library.Book> group = groups.get(current.grp);
    if (group != null && !group.isEmpty()) {
      for (int i = 0; i < group.size(); i++) {
        if (group.get(i).id == current.id) return group;
      }
    }
    if (db == null || current.grp == null || current.grp.isEmpty()) return Collections.emptyList();
    List<Library.Book> loaded = new ArrayList<>();
    try (android.database.Cursor c =
        db.getReadableDatabase()
            .rawQuery(
                Library.SELECT + " WHERE missing=0 AND bundle=0 AND grp=?",
                new String[] {current.grp})) {
      while (c.moveToNext()) loaded.add(new Library.Book(c));
    }
    loaded = Order.deduplicateBooks(loaded, RemoteBooks.downloadedNames(this));
    Order.sortBooks(loaded);
    if (!loaded.isEmpty()) groups.put(current.grp, loaded);
    return loaded;
  }

  /** 권 이동으로 여는 책에 안내 표시를 예약한 뒤 연다. 실제 표시는 새 Reader가 붙은 직후(openArchiveReady)에 한다. */
  void openVolume(Library.Book b, String label) {
    volumeHintBookId = b.id;
    volumeHintLabel = label;
    open(b);
  }

  void showVolumeHintIfPending(Library.Book b) {
    boolean pending = volumeHintBookId != 0 && volumeHintBookId == b.id;
    String label = volumeHintLabel;
    volumeHintBookId = 0;
    volumeHintLabel = "";
    if (!pending || !prefs.getBoolean("volumeHint", true)) return;
    showVolumeHint(label, volumeTitle(b));
  }

  /** 읽기 화면 상단 가운데에 진행 배너와 같은 모양의 알약을 띄웠다가 서서히 사라지게 한다. */
  void showVolumeHint(String label, String title) {
    if (frame == null || reader == null) return;
    hideVolumeHint();
    LinearLayout bar = row();
    bar.setGravity(Gravity.CENTER_VERTICAL);
    GradientDrawable bgPill = new GradientDrawable();
    bgPill.setColor(0xe61c211e);
    bgPill.setCornerRadius(dp(18));
    bgPill.setStroke(dp(1), 0x33ffffff);
    bar.setBackground(bgPill);
    bar.setPadding(dp(16), dp(9), dp(16), dp(9));
    bar.setElevation(dp(6));
    TextView head = label(label, 13, 0xfff2f1e9, true);
    one(head);
    bar.addView(head);
    if (title != null && !title.isEmpty()) {
      TextView dot = label("·", 13, 0x80f2f1e9, true);
      dot.setPadding(dp(8), 0, dp(8), 0);
      bar.addView(dot);
      TextView name = label(title, 13, 0xb3f2f1e9, false);
      one(name);
      name.setMaxWidth(dp(240));
      bar.addView(name);
    }
    int safeTop = 0;
    WindowInsetsCompat wi = ViewCompat.getRootWindowInsets(frame);
    if (wi != null) {
      Insets safe =
          Insets.max(
              wi.getInsets(
                  WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()),
              wi.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()));
      safeTop = safe.top;
    }
    FrameLayout.LayoutParams lp =
        new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    lp.topMargin = Math.max(dp(18), safeTop + dp(10));
    lp.leftMargin = dp(16);
    lp.rightMargin = dp(16);
    frame.addView(bar, lp);
    volumeHint = bar;
    bar.setAlpha(0f);
    bar.setTranslationY(-dp(8));
    int holdMs = volumeHintMs(prefs);
    bar.animate()
        .alpha(1f)
        .translationY(0f)
        .setDuration(180)
        .setInterpolator(new DecelerateInterpolator())
        .withEndAction(
            () ->
                bar.animate()
                    .alpha(0f)
                    .translationY(-dp(6))
                    .setStartDelay(holdMs)
                    .setDuration(260)
                    .setInterpolator(new AccelerateDecelerateInterpolator())
                    .withEndAction(
                        () -> {
                          if (volumeHint == bar) hideVolumeHint();
                        }))
        .start();
  }

  void hideVolumeHint() {
    if (volumeHint != null) {
      volumeHint.animate().cancel();
      if (volumeHint.getParent() instanceof ViewGroup)
        ((ViewGroup) volumeHint.getParent()).removeView(volumeHint);
      volumeHint = null;
    }
  }

  void nextVolume() {
    if (reader == null) return;
    List<Library.Book> group = seriesVolumesForReader(reader.book);
    for (int i = 0; i + 1 < group.size(); i++)
      if (group.get(i).id == reader.book.id) {
        Library.Book next = group.get(i + 1);
        if (DownloadService.waitingOpenBookId() == next.id) {
          toast("이미 내려받는 중입니다.");
          updateScanBanner();
          return;
        }
        if (prefs.getBoolean("autoNext", true)) openVolume(next, "다음 권");
        else
          dialog()
              .setTitle("다음 권 읽기")
              .setMessage(next.title)
              .setPositiveButton("열기", (d, w) -> openVolume(next, "다음 권"))
              .setNegativeButton("취소", null)
              .show();
        return;
      }
    toast("마지막 권입니다.");
  }

  void previousVolume() {
    if (reader == null) return;
    List<Library.Book> group = seriesVolumesForReader(reader.book);
    for (int i = 1; i < group.size(); i++)
      if (group.get(i).id == reader.book.id) {
        Library.Book prev = group.get(i - 1);
        if (DownloadService.waitingOpenBookId() == prev.id) {
          toast("이미 내려받는 중입니다.");
          updateScanBanner();
          return;
        }
        if (prefs.getBoolean("autoNext", true)) openVolume(prev, "이전 권");
        else
          dialog()
              .setTitle("이전 권 읽기")
              .setMessage(prev.title)
              .setPositiveButton("열기", (d, w) -> openVolume(prev, "이전 권"))
              .setNegativeButton("취소", null)
              .show();
        return;
      }
    toast("첫 권입니다.");
  }

  /** 다운로드 후 db.get() 등으로 새로 읽은 Book 인스턴스의 진행 상태도 메모리 서재(books·groups)에 즉시 반영한다. */
  void syncBookInMemory(Library.Book updated) {
    if (updated == null) return;
    for (int i = 0; i < books.size(); i++) {
      Library.Book item = books.get(i);
      if (item.id == updated.id) {
        item.page = updated.page;
        item.pages = updated.pages;
        item.opened = updated.opened;
        item.done = updated.done;
      }
    }
    List<Library.Book> grpList = groups.get(updated.grp);
    if (grpList != null) {
      for (int i = 0; i < grpList.size(); i++) {
        Library.Book item = grpList.get(i);
        if (item.id == updated.id) {
          item.page = updated.page;
          item.pages = updated.pages;
          item.opened = updated.opened;
          item.done = updated.done;
        }
      }
    }
  }

  void leaveReader() {
    closeSettings();
    closeTouchZoneEditor();
    requestId++;
    DownloadService.detachAutoOpen();
    hideReaderStatusBanner();
    hideVolumeHint();
    volumeHintBookId = 0;
    boolean bgDownloading = DownloadService.isRunning();
    loadingBook = bgDownloading;
    scanMessage =
        bgDownloading
            ? DownloadService.currentBanner()
            : (DownloadService.isScanning() ? DownloadService.currentScanBanner() : "");
    reader.saveSync();
    Library.Book closedBook = reader.book;
    String closedGrp = closedBook.grp;
    syncBookInMemory(closedBook);
    reader.close();
    reader = null;
    DownloadService.activeReaderOuterUrl = "";
    applyReaderWindowOptions();
    clearReaderMenuRefs();
    if (groups.containsKey(closedGrp)) {
      rebuildEntry(closedGrp);
      renderLibrary();
    } else {
      library(false);
    }
  }

  protected void onResume() {
    super.onResume();
    DownloadService.setListener(downloadListener);
    DownloadService.setScanListener(scanListener);
    if (DownloadService.isScanning()) {
      scanning.clear();
      scanning.addAll(DownloadService.activeScanIds());
    } else if (!scanning.isEmpty()) {
      scanning.clear();
    }
    if (DownloadService.isRunning()) {
      activeDownloadSession = DownloadService.activeSessionId();
      loadingBook = true;
      scanMessage = DownloadService.currentBanner();
      updateScanBanner();
      syncKeepScreenOn();
    } else {
      if (loadingBook && activeDownloadSession > 0) {
        activeDownloadSession = 0;
        loadingBook = false;
      }
      syncKeepScreenOn();
      scanMessage =
          DownloadService.isScanning() ? DownloadService.currentScanBanner() : "";
      updateScanBanner();
    }
    if (DownloadService.consumePendingRefresh() && reader == null && db != null) {
      refreshRemoteEntries();
    }
    long openId = DownloadService.consumePendingOpenBookId();
    if (openId > 0 && db != null && (reader == null || reader.book.id != openId)) {
      Library.Book doneBook = db.get(openId);
      if (doneBook != null && RemoteBooks.has(this, doneBook.url)) open(doneBook);
    }
    if (DownloadService.consumePendingScanRefresh() && reader == null && db != null) {
      library(true);
    }
    String scanErr = DownloadService.consumePendingScanProblems();
    if (!scanErr.isEmpty()) alert("폴더를 읽을 수 없습니다", scanErr);
  }

  protected void onPause() {
    if (reader != null) {
      reader.storeScroll();
      reader.saveSync();
      syncBookInMemory(reader.book);
    }
    // 백그라운드로 이동해도 DownloadService(다운로드·책 표지 색인)는 계속 실행되도록 리스너만 분리한다.
    DownloadService.setListener(null);
    DownloadService.setScanListener(null);
    super.onPause();
  }

  public void onBackPressed() {
    if (downloadPopupOpen && downloadPopupScrim != null) {
      hideDownloadQueuePopup();
      return;
    }
    if (touchZoneOverlay != null) {
      closeTouchZoneEditor();
      return;
    }
    if (settingsPage == SETTINGS_VOLUME_PICKER) {
      backFromVolumePicker();
      return;
    }
    if (settingsPage == SETTINGS_REMOTE) {
      backFromRemoteSources();
      return;
    }
    if (settingsPage != SETTINGS_NONE) {
      closeSettings();
      return;
    }
    if (reader != null) {
      leaveReader();
      return;
    }
    if (arrangeMode) {
      arrangeMode = false;
      renderNow(true);
      return;
    }
    if (!selected.isEmpty()) {
      detachDownloadAutoOpen();
      selected = "";
      renderNow(false);
      return;
    }
    if (!query.isEmpty()) {
      detachDownloadAutoOpen();
      query = "";
      renderNow(false);
      return;
    }
    super.onBackPressed();
  }

  protected void onDestroy() {
    if (dragController != null) dragController.cancel();
    if (reader != null) {
      reader.saveSync();
      reader.close();
    }
    DownloadService.activeReaderOuterUrl = "";
    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    // 포그라운드 서비스로 실행 중인 백그라운드 다운로드·책 색인은 Activity가 내려가도 유지한다.
    DownloadService.setListener(null);
    DownloadService.setScanListener(null);
    handler.removeCallbacks(refresh);
    if (pendingThumbResize != null) handler.removeCallbacks(pendingThumbResize);
    worker.shutdown();
    thumbs.shutdown();
    readerIO.shutdown();
    snapshots.shutdown();
    super.onDestroy();
  }
}
