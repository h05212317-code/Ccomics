package kr.ccomics;

import android.animation.*;
import android.graphics.*;
import android.util.LruCache;
import android.view.*;
import android.view.animation.DecelerateInterpolator;
import android.widget.OverScroller;
import java.util.*;
import java.util.concurrent.*;

final class Reader extends View {
  final Main host;
  final Archive archive;
  final Library.Book book;
  static final class PriorityTask implements Runnable, Comparable<PriorityTask> {
    final int priority;
    final long seq;
    final Runnable task;

    PriorityTask(int priority, long seq, Runnable task) {
      this.priority = priority;
      this.seq = seq;
      this.task = task;
    }

    public void run() {
      task.run();
    }

    public int compareTo(PriorityTask o) {
      int c = Integer.compare(this.priority, o.priority);
      return c != 0 ? c : Long.compare(this.seq, o.seq);
    }
  }

  final java.util.concurrent.atomic.AtomicLong taskSeq = new java.util.concurrent.atomic.AtomicLong();
  final java.util.concurrent.atomic.AtomicInteger loadGeneration =
      new java.util.concurrent.atomic.AtomicInteger(1);
  final ThreadPoolExecutor io =
      new ThreadPoolExecutor(
          2,
          2,
          15L,
          TimeUnit.SECONDS,
          new PriorityBlockingQueue<>(),
          r -> {
            Thread t = new Thread(r, "ccomics-reader");
            t.setDaemon(true);
            return t;
          });

  void submitIo(int priority, Runnable task) {
    if (closed || io.isShutdown()) return;
    try {
      io.execute(new PriorityTask(priority, taskSeq.getAndIncrement(), task));
    } catch (RejectedExecutionException ignored) {
    }
  }
  final WebtoonTileCache webtoonTiles = new WebtoonTileCache();
  final LruCache<Integer, Bitmap> images =
      new LruCache<Integer, Bitmap>(
          (int) Math.min(72L << 20, Runtime.getRuntime().maxMemory() / 4)) {
        protected int sizeOf(Integer key, Bitmap b) {
          return b.getAllocationByteCount();
        }
      };
  final Set<Integer> loading = new HashSet<>();
  final Set<Integer> probingMeta = new HashSet<>();
  final Map<Integer, String> errors = new HashMap<>();
  final Map<Integer, Rect> cropRects = new ConcurrentHashMap<>();
  final BitSet wideSplit = new BitSet();
  final RectF drawRect = new RectF();
  final Rect srcRect = new Rect();
  final Matrix shadowMatrix = new Matrix();
  final LinearGradient curlShadow =
      new LinearGradient(0, 0, 1, 0, 0x58000000, 0, Shader.TileMode.CLAMP);
  final Matrix curlShadowShaderMatrix = new Matrix();
  final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
  final Paint pagePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
  final int touchSlop;
  boolean pagesDirty = true;
  int preparedPage = -1, preparedMode = -1, preparedErrors = -1, preparedLandscapeCount = -1;
  boolean preparedDual, preparedSolo;
  int geoSettledPage = -1, geoSettledChecked = -1;
  boolean geoSettledDual, geoSettledSolo;
  final GestureDetector immediateTaps, centerDoubleTaps;
  GestureDetector activeTaps;
  boolean doubleZoom, pinchZoom, tapTurn, swipeTurn, longPressVolume = true, brightnessGesture;
  boolean autoCropMargin, splitWidePages, imageFilterEnabled, webtoonTilingEnabled;
  int imageFilterMode, imageFilterStrength = 1;
  ColorMatrixColorFilter pageColorFilter;
  static final float TAP_MIN_EDGE = 0.05f;
  static final float TAP_MIN_CENTER = 0.08f;
  boolean brightnessDrag, skipTouch, tapStartedTurn;
  float tapLeft = 0.33f, tapRight = 0.67f, initialBrightness;
  final float previousWindowBrightness;
  final ScaleGestureDetector pinch;
  final OverScroller fling;
  int page, target = -1, splitStep, targetSplitStep, turn, side, mode, effect, tapEffect = 2, fit;
  boolean rtl, solo, closed, drag, pinched;
  float downX, downY, lastY, progress, tilt, zoom = 1, panX, panY, scrollY;
  ValueAnimator animator;
  Bitmap front, back;
  boolean leavesReady, waitingToCommit;
  final PageWindow<Bitmap> window = new PageWindow<>();
  final BitSet deferredLandscape = new BitSet();
  final BitSet inspected = new BitSet();
  BitSet landscape = new BitSet();
  int checked;
  boolean checking, geometryDirty;
  final String geometryKey;
  long touchStart;
  float peakTravel;
  final Runnable edgeLongPress = this::fireEdgeLongPress;
  boolean edgeLongPressArmed;
  float edgeLongPressX;

  BitSet knownLandscape() {
    if (deferredLandscape.isEmpty()) return landscape;
    BitSet known = (BitSet) landscape.clone();
    known.or(deferredLandscape);
    return known;
  }

  /** 두 페이지 보기에서 at 페이지의 짝짓기가 전체 스캔 결과와 동일하게 확정되었는지 판별한다. */
  boolean isSpreadGeometryReady(int at, BitSet known) {
    int total = count();
    if (total <= 0 || checked >= total) return true;
    int cur = Math.max(0, Math.min(total - 1, at));
    if (!inspected.get(cur)) return false;
    if (known.get(cur)) return true;
    int floor = solo ? 1 : 0;
    if (cur < floor) return true;
    int start = floor;
    for (int i = cur - 1; i >= floor; i--) {
      if (!inspected.get(i)) return false;
      if (known.get(i)) {
        start = i + 1;
        break;
      }
    }
    int first = start + (cur - start) / 2 * 2;
    return first + 1 >= total || inspected.get(first + 1);
  }

  /** 현재 페이지 짝짓기 확정에 필요한 역방향 구간을 최우선으로 최대 8장씩 고른다. */
  int[] nextGeometryBatch(int at) {
    int total = count();
    if (total <= 0 || checked >= total) return null;
    int cur = Math.max(0, Math.min(total - 1, at));
    BitSet known = knownLandscape();
    int floor = solo ? 1 : 0;
    int[] batch = new int[8];
    int n = 0;

    if (!inspected.get(cur)) batch[n++] = cur;
    if (n < 8 && cur + 1 < total && !inspected.get(cur + 1)) batch[n++] = cur + 1;
    if (n < 8 && cur >= floor && !known.get(cur)) {
      for (int i = cur - 1; i >= floor && n < 8; i--) {
        if (inspected.get(i)) {
          if (known.get(i)) break;
        } else {
          batch[n++] = i;
        }
      }
    }
    if (n > 0) return Arrays.copyOf(batch, n);

    int aheadEnd = Math.min(total - 1, cur + 7);
    for (int i = cur + 2; i <= aheadEnd && n < 8; i++) {
      if (!inspected.get(i)) batch[n++] = i;
    }
    if (n > 0) return Arrays.copyOf(batch, n);

    int[] curSpread = Order.spreadWithWidePages(cur, total, true, solo, known);
    int prev = curSpread[0] - 1;
    if (prev >= 0) {
      if (!inspected.get(prev)) batch[n++] = prev;
      if (n < 8 && prev >= floor && !known.get(prev)) {
        for (int i = prev - 1; i >= floor && n < 8; i--) {
          if (inspected.get(i)) {
            if (known.get(i)) break;
          } else {
            batch[n++] = i;
          }
        }
      }
    }
    return n > 0 ? Arrays.copyOf(batch, n) : null;
  }

  void saveGeometry() {
    if (!geometryDirty) return;
    geometryDirty = false;
    BitSet known = knownLandscape();
    host.prefs
        .edit()
        .putInt(geometryKey + "-n", checked)
        .putString(geometryKey, android.util.Base64.encodeToString(known.toByteArray(), 2))
        .putString(
            geometryKey + "-i", android.util.Base64.encodeToString(inspected.toByteArray(), 2))
        .apply();
  }

  /** 현재 페이지 짝짓기가 완전히 확정된 시점에만 보류 중인 양면 정보를 1회 일괄 반영한다. */
  boolean flushDeferredLandscape(boolean requestRedraw) {
    if (target >= 0 || deferredLandscape.isEmpty()) return false;
    BitSet known = knownLandscape();
    if (!isSpreadGeometryReady(page, known)) return false;
    boolean wasWide = landscape.get(page);
    int[] beforeSpread = spread(page);
    landscape.or(deferredLandscape);
    deferredLandscape.clear();
    boolean changed =
        wasWide != landscape.get(page) || !Arrays.equals(beforeSpread, spread(page));
    if (changed) {
      pagesDirty = true;
      geoSettledPage = -1;
      host.readerStatus();
      if (requestRedraw) invalidate();
    }
    return changed;
  }

  void inspectGeometry() {
    if (closed || checking || target >= 0 || !dual() || checked >= count()) return;
    boolean curDual = dual();
    if (geoSettledPage == page
        && geoSettledChecked == checked
        && geoSettledDual == curDual
        && geoSettledSolo == solo) return;
    final int[] batch = nextGeometryBatch(page);
    if (batch == null) {
      geoSettledPage = page;
      geoSettledChecked = checked;
      geoSettledDual = curDual;
      geoSettledSolo = solo;
      saveGeometry();
      return;
    }
    checking = true;
    submitIo(
        3,
        () -> {
          BitSet found = new BitSet();
          for (int i : batch) {
            if (closed) return;
            try {
              if (archive.landscape(i)) found.set(i);
            } catch (Exception ignored) {
            }
          }
          host.handler.post(
              () -> {
                if (closed) return;
                checking = false;
                for (int i : batch) inspected.set(i);
                checked = Math.max(checked, Math.min(count(), inspected.nextClearBit(0)));
                if (!found.isEmpty()) deferredLandscape.or(found);
                geometryDirty = true;
                flushDeferredLandscape(true);
                if (nextGeometryBatch(page) != null) inspectGeometry();
                else saveGeometry();
              });
        });
  }

  int paper = 0xff161817;

  Reader(Main host, Archive a, Library.Book b) {
    super(host);
    this.host = host;
    archive = a;
    book = b;
    page = Math.min(b.page, count() - 1);
    readSettings();
    geometryKey = "geometry-" + b.id + "-" + b.changed + "-" + b.size;
    checked = host.prefs.getInt(geometryKey + "-n", 0);
    if (checked > 0) inspected.set(0, Math.min(count(), checked));
    String savedInspected = host.prefs.getString(geometryKey + "-i", null);
    if (savedInspected != null && !savedInspected.isEmpty()) {
      inspected.or(BitSet.valueOf(android.util.Base64.decode(savedInspected, 2)));
      checked = Math.max(checked, Math.min(count(), inspected.nextClearBit(0)));
    }
    landscape =
        BitSet.valueOf(android.util.Base64.decode(host.prefs.getString(geometryKey, ""), 2));
    touchSlop = ViewConfiguration.get(host).getScaledTouchSlop();
    previousWindowBrightness = host.getWindow().getAttributes().screenBrightness;
    fling = new OverScroller(host);
    GestureDetector.SimpleOnGestureListener taps =
        new GestureDetector.SimpleOnGestureListener() {
          public boolean onDown(MotionEvent e) {
            return true;
          }

          public boolean onSingleTapUp(MotionEvent e) {
            return activeTaps == immediateTaps && handleTap(e);
          }

          public boolean onSingleTapConfirmed(MotionEvent e) {
            return !closed && doubleZoom && handleTap(e);
          }

          public boolean onDoubleTap(MotionEvent e) {
            if (closed || !doubleZoom || pinched) return false;
            scaleAt(zoom > 1 ? 1 : 2.25f, e.getX(), e.getY());
            return true;
          }

          public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
            if (mode == 3 && zoom == 1 && !pinched) {
              fling.fling(0, 0, 0, (int) -vy, 0, 0, -100000, 100000);
              lastFling = 0;
              postInvalidateOnAnimation();
            }
            return true;
          }
        };
    immediateTaps = new GestureDetector(host, taps);
    immediateTaps.setOnDoubleTapListener(null);
    immediateTaps.setIsLongpressEnabled(false);
    centerDoubleTaps = new GestureDetector(host, taps);
    centerDoubleTaps.setIsLongpressEnabled(false);
    activeTaps = immediateTaps;
    pinch =
        new ScaleGestureDetector(
            host,
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
              public boolean onScaleBegin(ScaleGestureDetector d) {
                pinched = true;
                cancelTurn();
                return true;
              }

              public boolean onScale(ScaleGestureDetector d) {
                float nextZoom = Math.max(1, Math.min(5, zoom * d.getScaleFactor()));
                if (nextZoom < 1.02f) nextZoom = 1f;
                scaleAt(nextZoom, d.getFocusX(), d.getFocusY());
                return true;
              }
            });
    pinch.setQuickScaleEnabled(false);
    pinch.setStylusScaleEnabled(false);
  }

  static float[] clampTapZones(float left, float right) {
    float l = Math.max(TAP_MIN_EDGE, Math.min(1f - TAP_MIN_EDGE - TAP_MIN_CENTER, left));
    float r = Math.max(TAP_MIN_EDGE + TAP_MIN_CENTER, Math.min(1f - TAP_MIN_EDGE, right));
    if (r - l < TAP_MIN_CENTER) {
      float mid = (l + r) * 0.5f;
      l = Math.max(TAP_MIN_EDGE, Math.min(1f - TAP_MIN_EDGE - TAP_MIN_CENTER, mid - TAP_MIN_CENTER * 0.5f));
      r = l + TAP_MIN_CENTER;
    }
    return new float[] {l, r};
  }

  boolean inLeftZone(float x) {
    return x < getWidth() * tapLeft;
  }

  boolean inRightZone(float x) {
    return x > getWidth() * tapRight;
  }

  boolean center(float x) {
    return !inLeftZone(x) && !inRightZone(x);
  }

  boolean handleTap(MotionEvent e) {
    if (closed || pinched || drag || brightnessDrag) return false;
    if (mode == 3 || center(e.getX()) || !tapTurn) host.toggleReaderMenu();
    else animateTurn(inLeftZone(e.getX()) == rtl ? 1 : -1);
    return true;
  }

  /** 꾹 누름 판정 시간 선택지(ms). 기본은 600ms — 0.4초는 천천히 탭하는 것까지 꾹 누름으로 잡혀 너무 헤펐다. */
  static final long[] LONG_PRESS_CHOICES_MS = {400L, 500L, 600L, 800L, 1000L};
  static final long LONG_PRESS_VOLUME_MS = 600L;
  long longPressMs = LONG_PRESS_VOLUME_MS;

  static long longPressMs(android.content.SharedPreferences prefs) {
    long v = prefs.getLong("longPressMs", LONG_PRESS_VOLUME_MS);
    for (long c : LONG_PRESS_CHOICES_MS) if (c == v) return v;
    return LONG_PRESS_VOLUME_MS;
  }

  void cancelEdgeLongPress() {
    if (edgeLongPressArmed) {
      edgeLongPressArmed = false;
      host.handler.removeCallbacks(edgeLongPress);
    }
  }

  void fireEdgeLongPress() {
    if (!edgeLongPressArmed) return;
    edgeLongPressArmed = false;
    handleLongPressAt(edgeLongPressX);
  }

  boolean handleLongPress(MotionEvent e) {
    return handleLongPressAt(e.getX());
  }

  boolean handleLongPressAt(float x) {
    if (!longPressVolume
        || mode == 3
        || closed
        || pinched
        || brightnessDrag
        || pinch.isInProgress()
        || zoom > 1.05f
        || center(x)) return false;
    skipTouch = true;
    drag = false;
    cancelTurn();
    // GestureDetector/ScaleGestureDetector가 이전 DOWN 상태를 끌어안지 않도록 즉시 CANCEL을 전달한다.
    long now = android.os.SystemClock.uptimeMillis();
    MotionEvent cancelEv = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, x, downY, 0);
    try {
      activeTaps.onTouchEvent(cancelEv);
      if (pinchZoom) pinch.onTouchEvent(cancelEv);
    } finally {
      cancelEv.recycle();
    }
    if (host.overlay != null) host.toggleReaderMenu();
    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
    if (inLeftZone(x) == rtl) host.nextVolume();
    else host.previousVolume();
    return true;
  }

  void readGestures() {
    doubleZoom = host.prefs.getBoolean("doubleZoom", false);
    pinchZoom = host.prefs.getBoolean("pinchZoom", true);
    tapTurn = host.prefs.getBoolean("tapTurn", true);
    swipeTurn = host.prefs.getBoolean("swipeTurn", true);
    longPressVolume = host.prefs.getBoolean("longPressVolume", true);
    longPressMs = longPressMs(host.prefs);
    tapEffect = host.prefs.getInt("tapEffect", 2);
    brightnessGesture = host.prefs.getBoolean("brightnessGesture", false);
    int legacyIdx = Math.max(0, Math.min(2, host.prefs.getInt("tapWidth", 1)));
    float fallbackEdge = new float[] {.25f, .33f, .4f}[legacyIdx];
    float rawLeft = host.prefs.contains("tapLeft") ? host.prefs.getFloat("tapLeft", fallbackEdge) : fallbackEdge;
    float rawRight =
        host.prefs.contains("tapRight") ? host.prefs.getFloat("tapRight", 1f - fallbackEdge) : (1f - fallbackEdge);
    float[] clamped = clampTapZones(rawLeft, rawRight);
    tapLeft = clamped[0];
    tapRight = clamped[1];
    if (!pinchZoom && !doubleZoom && zoom > 1) {
      resetZoom();
      invalidate();
    }
  }

  String firstPageKey() {
    return "solo-"
        + android.util.Base64.encodeToString(
            book.grp.getBytes(java.nio.charset.StandardCharsets.UTF_8), 2);
  }

  String directionKey() {
    return "rtl-" + firstPageKey().substring(5);
  }

  void saveDirection(boolean rightToLeft, boolean seriesOnly) {
    android.content.SharedPreferences.Editor edit = host.prefs.edit();
    if (seriesOnly) edit.putBoolean(directionKey(), rightToLeft);
    else edit.remove(directionKey()).putBoolean("rtl", rightToLeft);
    edit.apply();
    optionsChanged();
  }

  void storeScroll() {
    if (mode == 3 && getWidth() > 0)
      host.prefs
          .edit()
          .putFloat("scroll-" + book.id, scrollY / getWidth())
          .putInt("scrollPage-" + book.id, page)
          .apply();
  }

  static ColorMatrixColorFilter buildPageFilter(boolean enabled, int filterMode, int strength) {
    if (!enabled) return null;
    float s = strength <= 0 ? 0.55f : (strength >= 2 ? 1.45f : 1.0f);
    ColorMatrix cm = new ColorMatrix();
    if (filterMode == 1) {
      // 야간 따뜻한 색온도 + 소프트 디밍
      float r = 1.0f - 0.04f * s;
      float g = 0.93f - 0.05f * s;
      float b = 0.80f - 0.10f * s;
      cm.setScale(r, g, b, 1f);
    } else if (filterMode == 2) {
      // 다크 반전 (눈부심 완화를 위해 강도별 최대 명도 조절)
      float gain = strength <= 0 ? 0.82f : (strength >= 2 ? 1.0f : 0.91f);
      float inv = -gain;
      float off = 255f * gain;
      cm.set(
          new float[] {
            inv, 0, 0, 0, off,
            0, inv, 0, 0, off,
            0, 0, inv, 0, off,
            0, 0, 0, 1, 0
          });
    } else {
      // 선명화 (대비 향상 + 흐린 잉크 보강)
      float c = 1f + 0.22f * s;
      float t = (-0.5f * c + 0.5f) * 255f - 8f * s;
      cm.set(
          new float[] {
            c, 0, 0, 0, t,
            0, c, 0, 0, t,
            0, 0, c, 0, t,
            0, 0, 0, 1, 0
          });
    }
    return new ColorMatrixColorFilter(cm);
  }

  private static int pixelLuma(int px) {
    int r = (px >> 16) & 0xff;
    int g = (px >> 8) & 0xff;
    int b = px & 0xff;
    return (r * 77 + g * 150 + b * 29) >> 8;
  }

  private static int pixelSat(int px) {
    int r = (px >> 16) & 0xff;
    int g = (px >> 8) & 0xff;
    int b = px & 0xff;
    int max = Math.max(r, Math.max(g, b));
    int min = Math.min(r, Math.min(g, b));
    return max - min;
  }

  /**
   * 스캔본 상하좌우의 단색 흰/검은 여백을 경량 픽셀 샘플링으로 탐지해 비파괴 크롭 영역을 돌려준다.
   * 컬러 전면 표지나 여백이 거의 없는 페이지는 null을 반환해 원본 그대로 표시한다.
   */
  static Rect detectContentBounds(Bitmap b) {
    if (b == null || b.isRecycled()) return null;
    int w = b.getWidth(), h = b.getHeight();
    if (w < 32 || h < 32) return null;
    int insetX = Math.min(2, w / 8), insetY = Math.min(2, h / 8);
    int[] samples = {
      b.getPixel(insetX, insetY),
      b.getPixel(w - 1 - insetX, insetY),
      b.getPixel(insetX, h - 1 - insetY),
      b.getPixel(w - 1 - insetX, h - 1 - insetY),
      b.getPixel(w / 2, insetY),
      b.getPixel(w / 2, h - 1 - insetY),
      b.getPixel(insetX, h / 2),
      b.getPixel(w - 1 - insetX, h / 2)
    };
    int[] lumas = new int[samples.length];
    int neutralCount = 0;
    for (int i = 0; i < samples.length; i++) {
      lumas[i] = pixelLuma(samples[i]);
      if (pixelSat(samples[i]) <= 38) neutralCount++;
    }
    if (neutralCount < 6) return null;
    Arrays.sort(lumas);
    int bgLuma = (lumas[3] + lumas[4]) / 2;
    if (bgLuma > 45 && bgLuma < 210) return null;
    int agree = 0;
    for (int i = 0; i < samples.length; i++) {
      if (Math.abs(pixelLuma(samples[i]) - bgLuma) <= 34 && pixelSat(samples[i]) <= 38) agree++;
    }
    if (agree < 6) return null;

    int maxY = Math.max(1, (int) (h * 0.22f));
    int maxX = Math.max(1, (int) (w * 0.22f));
    int stepAlongX = Math.max(1, w / 160);
    int stepAlongY = Math.max(1, h / 160);
    int stepInY = Math.max(1, h / 400);
    int stepInX = Math.max(1, w / 400);

    int[] rowBuf = new int[w];
    int top = 0;
    for (int y = 0; y < maxY; y += stepInY) {
      b.getPixels(rowBuf, 0, w, 0, y, w, 1);
      if (lineHasContent(rowBuf, w, stepAlongX, bgLuma)) break;
      top = y + stepInY;
    }
    int bottom = h;
    for (int y = h - 1; y >= h - maxY; y -= stepInY) {
      b.getPixels(rowBuf, 0, w, 0, y, w, 1);
      if (lineHasContent(rowBuf, w, stepAlongX, bgLuma)) break;
      bottom = y;
    }

    int[] colBuf = new int[h];
    int left = 0;
    for (int x = 0; x < maxX; x += stepInX) {
      b.getPixels(colBuf, 0, 1, x, 0, 1, h);
      if (lineHasContent(colBuf, h, stepAlongY, bgLuma)) break;
      left = x + stepInX;
    }
    int right = w;
    for (int x = w - 1; x >= w - maxX; x -= stepInX) {
      b.getPixels(colBuf, 0, 1, x, 0, 1, h);
      if (lineHasContent(colBuf, h, stepAlongY, bgLuma)) break;
      right = x;
    }

    int padX = Math.max(2, w / 100);
    int padY = Math.max(2, h / 100);
    left = Math.max(0, left - padX);
    top = Math.max(0, top - padY);
    right = Math.min(w, right + padX);
    bottom = Math.min(h, bottom + padY);
    int cw = right - left, ch = bottom - top;
    if (cw < w * 0.45f || ch < h * 0.45f) return null;
    if (cw >= w * 0.97f && ch >= h * 0.97f) return null;
    return new Rect(left, top, right, bottom);
  }

  private static boolean lineHasContent(int[] buf, int len, int step, int bgLuma) {
    int samples = 0, content = 0;
    for (int i = 0; i < len; i += step) {
      int px = buf[i];
      samples++;
      if (Math.abs(pixelLuma(px) - bgLuma) > 36 || pixelSat(px) > 38) content++;
    }
    return samples > 0 && content * 200 > samples * 3;
  }

  int effectivePaperColor() {
    if (imageFilterEnabled) {
      if (imageFilterMode == 2) return 0xff121212;
      if (imageFilterMode == 1 && paper == 0xffffffff) return 0xfff2eadc;
    }
    return paper;
  }

  boolean isSplitActive() {
    return splitWidePages && mode != 3 && !dual();
  }

  boolean isSplitPage(int i) {
    if (!isSplitActive() || i < 0 || i >= count()) return false;
    if (wideSplit.get(i)) return true;
    Bitmap b = window.image(i);
    if (b != null && b.getHeight() > 0) {
      if (b.getWidth() > b.getHeight() * 1.15f) {
        wideSplit.set(i);
        return true;
      }
      return false;
    }
    Archive.PageMeta meta = archive.cachedMeta(i);
    if (meta.hasDimensions() && meta.width > meta.height * 1.15f) {
      wideSplit.set(i);
      return true;
    }
    return false;
  }

  private void updateWideSplitForBitmap(int i, Bitmap b) {
    if (b == null || b.getHeight() <= 0) return;
    if (b.getWidth() > b.getHeight() * 1.15f) wideSplit.set(i);
    else wideSplit.clear(i);
  }

  Rect computeDrawSrcRect(int i, Bitmap b, int step, Rect out) {
    int bw = b.getWidth(), bh = b.getHeight();
    Rect crop = autoCropMargin ? cropRects.get(i) : null;
    int l = crop != null ? Math.max(0, Math.min(bw - 1, crop.left)) : 0;
    int t = crop != null ? Math.max(0, Math.min(bh - 1, crop.top)) : 0;
    int r = crop != null ? Math.max(l + 1, Math.min(bw, crop.right)) : bw;
    int bt = crop != null ? Math.max(t + 1, Math.min(bh, crop.bottom)) : bh;
    if (step >= 0 && isSplitPage(i)) {
      int mid = l + (r - l) / 2;
      boolean rightHalf = (step == 0) ? rtl : !rtl;
      if (rightHalf) l = Math.min(r - 1, mid);
      else r = Math.max(l + 1, mid);
    }
    if (l == 0 && t == 0 && r == bw && bt == bh) return null;
    out.set(l, t, r, bt);
    return out;
  }

  int[] nextStep(int dir) {
    if (dir > 0) {
      if (isSplitPage(page) && splitStep == 0) return new int[] {page, 1};
      int p = next(1);
      if (p >= count()) return null;
      return new int[] {p, 0};
    } else {
      if (isSplitPage(page) && splitStep == 1) return new int[] {page, 0};
      int p = next(-1);
      if (p < 0) return null;
      return new int[] {p, isSplitPage(p) ? 1 : 0};
    }
  }

  void turnByKey(int dir) {
    if (closed || dir == 0) return;
    if (mode == 3) {
      float step = Math.max(host.dp(120), getHeight() * 0.78f);
      advanceScroll(dir > 0 ? step : -step);
      return;
    }
    if (animator != null) animator.end();
    animateTurn(dir);
  }

  void readSettings() {
    readGestures();
    mode = host.prefs.getInt("mode", 0);
    boolean defaultRtl = host.prefs.getBoolean("rtl", true);
    if (!host.prefs.contains(directionKey()) && Library.isComicInfoExtendedEnabled(host)) {
      if ("YesAndRightToLeft".equalsIgnoreCase(book.manga)) defaultRtl = true;
      else if ("No".equalsIgnoreCase(book.manga)) defaultRtl = false;
    }
    rtl = host.prefs.getBoolean(directionKey(), defaultRtl);
    solo = host.prefs.getBoolean(firstPageKey(), false);
    effect = host.prefs.getInt("effect", 0);
    fit = host.prefs.getInt("fit", 0);
    paper = new int[] {0xff161817, 0xfff5f3eb, 0xffffffff}[host.prefs.getInt("paper", 0)];
    autoCropMargin = host.prefs.getBoolean("autoCropMargin", false);
    splitWidePages = host.prefs.getBoolean("splitWidePages", false);
    webtoonTilingEnabled = host.prefs.getBoolean(WebtoonTileCache.PREF_WEBTOON_TILING, false);
    imageFilterEnabled = host.prefs.getBoolean("imageFilterEnabled", false);
    imageFilterMode = Math.max(0, Math.min(2, host.prefs.getInt("imageFilterMode", 0)));
    imageFilterStrength = Math.max(0, Math.min(2, host.prefs.getInt("imageFilterStrength", 1)));
    pageColorFilter = buildPageFilter(imageFilterEnabled, imageFilterMode, imageFilterStrength);
    pagePaint.setColorFilter(pageColorFilter);
  }

  int count() {
    return archive.pages.size();
  }

  boolean dual() {
    return mode == 2 || mode == 0 && getWidth() / getResources().getDisplayMetrics().density >= 600;
  }

  int[] spread(int at) {
    return Order.spreadWithWidePages(at, count(), dual(), solo, landscape);
  }

  int next(int dir) {
    int[] s = spread(page);
    return dir > 0 ? s[s.length - 1] + 1 : s[0] - 1;
  }

  void optionsChanged() {
    cancelTurn();
    readSettings();
    splitStep = 0;
    targetSplitStep = 0;
    if (mode == 3) window.clear();
    else {
      images.evictAll();
      webtoonTiles.clear();
    }
    if (!webtoonTilingEnabled) webtoonTiles.clear();
    if (!autoCropMargin) cropRects.clear();
    else computeCropsForVisibleAsync();
    if (effect != 0 && tapEffect != 0) {
      front = null;
      back = null;
      leavesReady = false;
    }
    pagesDirty = true;
    geoSettledPage = -1;
    resetZoom();
    scrollY = 0;
    invalidate();
    host.readerStatus();
  }

  private void computeCropsForVisibleAsync() {
    if (closed || !autoCropMargin) return;
    int start = Math.max(0, page - 2);
    int end = Math.min(count() - 1, page + 3);
    for (int idx = start; idx <= end; idx++) {
      if (cropRects.containsKey(idx)) continue;
      final Bitmap bmp = mode == 3 ? images.get(idx) : window.image(idx);
      if (bmp == null || bmp.isRecycled()) continue;
      final int pIdx = idx;
      submitIo(
          1,
          () -> {
            if (closed || !autoCropMargin || bmp.isRecycled()) return;
            Rect r = detectContentBounds(bmp);
            if (r != null) {
              cropRects.put(pIdx, r);
              post(this::invalidate);
            }
          });
    }
  }

  float fitPanX, fitPanY;

  void resetZoom() {
    zoom = 1;
    panX = panY = 0;
    fitPanX = fitPanY = 0;
  }

  void seek(int p) {
    cancelTurn();
    loadGeneration.incrementAndGet();
    page = Math.max(0, Math.min(count() - 1, p));
    splitStep = 0;
    targetSplitStep = 0;
    pagesDirty = true;
    geoSettledPage = -1;
    scrollY = 0;
    resetZoom();
    flushDeferredLandscape(false);
    save();
    invalidate();
  }

  void save() {
    book.page = page;
    book.opened = System.currentTimeMillis();
    int[] s = spread(page);
    boolean finishedLast =
        count() > 0
            && s[s.length - 1] == count() - 1
            && (!isSplitPage(page) || splitStep == 1);
    if (finishedLast) book.done = true;
    else if (count() > 1 && page < count() - 1) book.done = false;
    final int savedPage = page;
    final long savedOpened = book.opened;
    final int savedDone = book.done ? 1 : 0;
    final long savedId = book.id;
    host.worker.execute(
        () ->
            host.db.exec(
                "UPDATE books SET page=?,opened=?,done=? WHERE id=?",
                savedPage,
                savedOpened,
                savedDone,
                savedId));
    host.readerStatus();
  }

  /** 앱 일시정지·종료·리더 닫기 시 최신 읽은 위치와 시각(외부 책 포함)을 SQLite에 즉시 동기 기록한다. */
  void saveSync() {
    book.page = page;
    book.opened = Math.max(book.opened, System.currentTimeMillis());
    int[] s = spread(page);
    boolean finishedLast =
        count() > 0
            && s[s.length - 1] == count() - 1
            && (!isSplitPage(page) || splitStep == 1);
    if (finishedLast) book.done = true;
    else if (count() > 1 && page < count() - 1) book.done = false;
    try {
      host.db.exec(
          "UPDATE books SET page=?,opened=?,done=? WHERE id=?",
          book.page,
          book.opened,
          book.done ? 1 : 0,
          book.id);
    } catch (Exception ignored) {
    }
  }

  protected void onSizeChanged(int w, int h, int oldW, int oldH) {
    cancelTurn();
    resetZoom();
    splitStep = 0;
    targetSplitStep = 0;
    pagesDirty = true;
    geoSettledPage = -1;
    if (mode == 3) {
      if (oldW > 0) scrollY = scrollY * w / oldW;
      else if (host.prefs.getInt("scrollPage-" + book.id, -1) == page)
        scrollY = host.prefs.getFloat("scroll-" + book.id, 0) * w;
    }
    post(
        () -> {
          if (!closed) host.readerStatus();
        });
  }

  void request(int i) {
    request(i, 1);
  }

  void request(int i, int priority) {
    if (i < 0
        || i >= count()
        || closed
        || (mode == 3
            ? (images.get(i) != null || (webtoonTilingEnabled && webtoonTiles.hasPage(i)))
            : window.has(i))
        || errors.containsKey(i)
        || !loading.add(i)) return;
    final int w = Math.max(1000, getWidth()), h = Math.max(1400, getHeight());
    final boolean wantCrop = autoCropMargin;
    final boolean tryTile = mode == 3 && webtoonTilingEnabled;
    final int gen = loadGeneration.get();
    submitIo(
        priority,
        () -> {
          if (closed) return;
          if (gen != loadGeneration.get() && Math.abs(i - page) > 3) {
            post(() -> loading.remove(i));
            return;
          }
          try {
            if (tryTile) {
              Archive.PageMeta meta = archive.probeMeta(i);
              if (meta.hasDimensions() && WebtoonTileCache.shouldTile(meta.width, meta.height)) {
                byte[] raw = archive.readRawPageBytes(i);
                WebtoonTileCache.TiledPage tp = webtoonTiles.openPage(i, raw);
                if (tp != null) {
                  post(
                      () -> {
                        loading.remove(i);
                        if (closed) return;
                        invalidate();
                      });
                  return;
                }
              }
            }
            Bitmap b = archive.decode(i, w, h);
            Rect crop = wantCrop ? detectContentBounds(b) : null;
            post(() -> pageDecoded(i, b, crop));
          } catch (Exception | OutOfMemoryError ex) {
            post(
                () -> {
                  loading.remove(i);
                  if (closed) return;
                  if (mode != 3) window.loaded(i, null);
                  errors.put(i, ex.getMessage() == null ? "이미지 읽기 실패" : ex.getMessage());
                  resumeTurn();
                  invalidate();
                });
          }
        });
  }

  private void requestWebtoonTile(WebtoonTileCache.TiledPage tp, int tileIdx, int priority) {
    if (closed || tp == null || tileIdx < 0 || tileIdx >= tp.tileCount) return;
    if (webtoonTiles.getTile(tp.page, tileIdx) != null) return;
    if (!webtoonTiles.markTileLoading(tp.page, tileIdx)) return;
    final int viewW = Math.max(720, getWidth());
    final int gen = loadGeneration.get();
    submitIo(
        priority,
        () -> {
          if (closed || (gen != loadGeneration.get() && Math.abs(tp.page - page) > 2)) {
            webtoonTiles.clearTileLoading(tp.page, tileIdx);
            return;
          }
          Bitmap tile = tp.decodeTile(tileIdx, viewW);
          webtoonTiles.putTile(tp.page, tileIdx, tile);
          if (tile != null) post(this::invalidate);
        });
  }

  void trimMemory(int level) {
    if (closed) return;
    if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
      images.evictAll();
      webtoonTiles.trimTo(0);
      front = null;
      back = null;
      leavesReady = false;
    } else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
      images.trimToSize(images.maxSize() / 2);
      webtoonTiles.trimTo(8 << 20);
    }
  }

  void pageDecoded(int i, Bitmap b) {
    pageDecoded(i, b, autoCropMargin ? detectContentBounds(b) : null);
  }

  void pageDecoded(int i, Bitmap b, Rect crop) {
    loading.remove(i);
    if (closed) return;
    if (crop != null) cropRects.put(i, crop);
    else cropRects.remove(i);
    updateWideSplitForBitmap(i, b);
    if (mode == 3) images.put(i, b);
    else {
      window.loaded(i, b);
      if (target < 0) window.present(spread(page));
    }
    resumeTurn();
    if (i == page && isSplitActive()) host.readerStatus();
    if (host.overlay != null) host.refreshReaderImageInfo();
    invalidate();
  }

  /** 현재 페이지의 원본 이미지 정보를 즉시 반환하고, 해상도가 아직 없으면 백그라운드에서 헤더만 읽는다. */
  Archive.PageMeta pageInfo(int i) {
    if (i < 0 || i >= count()) return new Archive.PageMeta("", "", 0L, 0, 0);
    Archive.PageMeta meta = archive.cachedMeta(i);
    if (meta.hasDimensions()) return meta;
    Bitmap decoded = mode == 3 ? images.get(i) : window.image(i);
    if (decoded != null && decoded.getWidth() > 0 && decoded.getHeight() > 0) {
      return new Archive.PageMeta(
          meta.name, meta.format, meta.bytes, decoded.getWidth(), decoded.getHeight());
    }
    if (!closed && !loading.contains(i) && probingMeta.add(i)) {
      submitIo(
          3,
          () -> {
            if (closed) return;
            try {
              archive.probeMeta(i);
            } catch (Exception ignored) {
            }
            post(
                () -> {
                  probingMeta.remove(i);
                  if (!closed && host.overlay != null) host.refreshReaderImageInfo();
                });
          });
    }
    return meta;
  }

  /** 두 페이지 보기에서 단면 1장이 좌/우 한쪽 반면에만 그려지는 상태인지 판별한다(Reader.sheet와 동일 기준). */
  boolean isDualHalfSingle(int[] spread) {
    return spread.length == 1
        && dual()
        && !(solo && spread[0] == 0)
        && !landscape.get(spread[0]);
  }

  void drawPage(Canvas c, int i, float l, float r, int align) {
    drawPage(c, i, l, r, align, -1);
  }

  void drawPage(Canvas c, int i, float l, float r, int align, int step) {
    float w = r - l, h = getHeight();
    Bitmap b = window.image(i);
    if (b == null) {
      int bgPaper = effectivePaperColor();
      paint.setColor(bgPaper == 0xff161817 || bgPaper == 0xff121212 ? 0xffc4c7c4 : 0xff4c524c);
      paint.setTextSize(host.dp(14));
      paint.setTextAlign(Paint.Align.CENTER);
      c.drawText("읽기 오류 · " + errors.get(i), (l + r) / 2, h / 2, paint);
      return;
    }
    Rect src = computeDrawSrcRect(i, b, step, srcRect);
    int srcW = src != null ? src.width() : b.getWidth();
    int srcH = src != null ? src.height() : b.getHeight();
    float scale =
        fit == 1
            ? w / srcW
            : fit == 2 ? h / srcH : Math.min(w / srcW, h / srcH);
    float bw = srcW * scale, bh = srcH * scale;
    float left = align < 0 ? r - bw : align > 0 ? l : l + (w - bw) / 2, top = (h - bh) / 2;
    if (bw > w) left = l + (w - bw) / 2 + fitPanX * (bw - w) / 2;
    if (bh > h) top += fitPanY * (bh - h) / 2;
    c.save();
    c.clipRect(l, 0, r, h);
    pagePaint.setColor(-1);
    drawRect.set(left, top, left + bw, top + bh);
    c.drawBitmap(b, src, drawRect, pagePaint);
    c.restore();
  }

  int[] renderSpread(int at) {
    return at == page ? window.visible() : spread(at);
  }

  void sheet(Canvas c, int at) {
    sheet(c, at, at == page ? splitStep : 0);
  }

  void sheet(Canvas c, int at, int step) {
    int bgPaper = effectivePaperColor();
    paint.setColor(bgPaper);
    c.drawRect(0, 0, getWidth(), getHeight(), paint);
    int[] s = renderSpread(at);
    if (s.length == 0) {
      paint.setColor(bgPaper == 0xff161817 || bgPaper == 0xff121212 ? 0xffc4c7c4 : 0xff4c524c);
      paint.setTextSize(host.dp(14));
      paint.setTextAlign(Paint.Align.CENTER);
      c.drawText("책을 여는 중…", getWidth() / 2f, getHeight() / 2f, paint);
      return;
    }
    int w = getWidth();
    if (s.length == 1) {
      if (dual() && !(solo && s[0] == 0) && !landscape.get(s[0])) {
        drawPage(c, s[0], rtl ? w / 2f : 0, rtl ? w : w / 2f, rtl ? 1 : -1, -1);
      } else drawPage(c, s[0], 0, w, 0, isSplitPage(s[0]) ? step : -1);
      return;
    }
    drawPage(c, s[rtl ? 1 : 0], 0, w / 2f, -1, -1);
    drawPage(c, s[rtl ? 0 : 1], w / 2f, w, 1, -1);
  }

  protected void onDraw(Canvas c) {
    if (closed) return;
    if (mode != 3 && target < 0) {
      boolean curDual = dual();
      int curErr = errors.size();
      int curWide = landscape.cardinality();
      if (pagesDirty
          || preparedPage != page
          || preparedMode != mode
          || preparedDual != curDual
          || preparedSolo != solo
          || preparedErrors != curErr
          || preparedLandscapeCount != curWide) {
        preparePages();
      }
    }
    c.save();
    c.translate(panX, panY);
    c.scale(zoom, zoom, getWidth() / 2f, getHeight() / 2f);
    if (mode == 3) continuous(c);
    else if (target < 0 || progress <= 0 || activeEffect() == 2 || !turnReady())
      sheet(c, page, splitStep);
    else if (activeEffect() == 1) {
      float dx = -side * progress * getWidth();
      c.save();
      c.translate(dx, 0);
      sheet(c, page, splitStep);
      c.restore();
      c.save();
      c.translate(dx + side * getWidth(), 0);
      sheet(c, target, targetSplitStep);
      c.restore();
    } else if (turn < 0) curl(c, target, targetSplitStep, page, splitStep, -side, 1 - progress);
    else curl(c, page, splitStep, target, targetSplitStep, side, progress);
    c.restore();
    if (mode != 3 && target < 0) inspectGeometry();
  }

  void preparePages() {
    int[] current = spread(page);
    int after = current[current.length - 1] + 1, before = current[0] - 1;
    int[] next = after < count() ? spread(after) : PageWindow.NONE;
    int after2 = next.length > 0 ? next[next.length - 1] + 1 : count();
    int[] next2 = after2 < count() ? spread(after2) : PageWindow.NONE;
    int[] previous = before >= 0 ? spread(before) : PageWindow.NONE;
    window.plan(current, next, next2, previous);
    int[][] groups = {current, next, previous, next2};
    int[] priorities = {0, 1, 1, 2};
    for (int g = 0; g < groups.length; g++) {
      for (int i : groups[g]) {
        if (errors.containsKey(i)) window.loaded(i, null);
        else request(i, priorities[g]);
      }
    }
    window.present(current);
    pagesDirty = false;
    preparedPage = page;
    preparedMode = mode;
    preparedDual = dual();
    preparedSolo = solo;
    preparedErrors = errors.size();
    preparedLandscapeCount = landscape.cardinality();
  }

  void clearLeaves() {
    leavesReady = false;
  }

  void leaves(boolean half, int from, int fromStep, int to, int toStep, int side) {
    if (leavesReady) return;
    int w = getWidth(), h = getHeight(), leaf = half ? (w + 1) / 2 : w;
    float ratio = Math.min(1f, Math.min(1600f / h, 1400f / leaf));
    int bw = Math.max(1, (int) (leaf * ratio)), bh = Math.max(1, (int) (h * ratio));
    if (front == null || front.getWidth() != bw || front.getHeight() != bh) {
      front = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
      back = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
    }
    Canvas f = new Canvas(front);
    f.scale(bw / (float) leaf, bh / (float) h);
    if (half && side > 0) f.translate(-(w - leaf), 0);
    sheet(f, from, fromStep);
    Canvas b = new Canvas(back);
    b.scale(bw / (float) leaf, bh / (float) h);
    b.translate(leaf, 0);
    b.scale(-1, 1);
    if (half) {
      if (side < 0) b.translate(-(w - leaf), 0);
      sheet(b, to, toStep);
    } else {
      b.drawColor(effectivePaperColor());
      paint.setColor(-1);
      paint.setAlpha(180);
      drawRect.set(0, 0, leaf, h);
      b.drawBitmap(front, null, drawRect, paint);
      paint.setAlpha(255);
    }
    leavesReady = true;
  }

  // Each strip lies flat, follows the circular bend, then returns along the reverse face.
  void curl(Canvas c, int from, int fromStep, int to, int toStep, int side, float progress) {
    final int w = getWidth(), h = getHeight();
    boolean half = dual() && spread(from).length == 2 && spread(to).length == 2;
    float leaf = half ? w / 2f : w, spine = half ? w / 2f : (side > 0 ? 0 : w);
    sheet(c, to, toStep);
    if (half) {
      c.save();
      if (side > 0) c.clipRect(0, 0, spine, h);
      else c.clipRect(spine, 0, w, h);
      sheet(c, from, fromStep);
      c.restore();
    }
    leaves(half, from, fromStep, to, toStep, side);
    float amount = (float) Math.sin(progress * Math.PI);
    float radius = Math.max(.1f, leaf * .105f * amount);
    float distance = leaf * 2 * progress;
    float low = 0, high = leaf + radius * 2;
    for (int k = 0; k < 15; k++) {
      float d = (low + high) / 2, arc = (float) Math.PI * radius;
      float displacement =
          d - radius * (float) Math.sin(Math.min(Math.PI, d / radius)) + Math.max(0, d - arc);
      if (displacement < distance) low = d;
      else high = d;
    }
    float pivot = leaf - (low + high) / 2;
    float slant = tilt * amount * .22f * leaf;
    final int cols = 64, rows = 8;
    int vertices = (cols + 1) * (rows + 1);
    if (frontMesh == null) {
      frontMesh = new float[vertices * 2];
      backMesh = new float[vertices * 2];
      frontLight = new int[vertices];
      backLight = new int[vertices];
    }
    float halfArc = (float) Math.PI * radius / 2;
    for (int row = 0; row <= rows; row++) {
      float v = row / (float) rows, hinge = pivot + slant * (v - touchAnchor);
      for (int col = 0; col <= cols; col++) {
        float u = col / (float) cols, material = (side > 0 ? u : 1 - u) * leaf;
        float bend = material - hinge;
        int i = row * (cols + 1) + col;
        project(
            frontMesh,
            frontLight,
            i,
            Math.min(bend, halfArc),
            hinge,
            radius,
            spine,
            side,
            v * h,
            slant);
        project(
            backMesh,
            backLight,
            i,
            Math.max(bend, halfArc),
            hinge,
            radius,
            spine,
            side,
            v * h,
            slant);
      }
    }
    float ridge = spine + side * (pivot + radius), extent = Math.max(1, radius * .75f);
    paint.setColor(-1);
    curlShadowShaderMatrix.reset();
    curlShadowShaderMatrix.setScale(side * extent, 1f);
    curlShadowShaderMatrix.postTranslate(ridge, 0f);
    curlShadow.setLocalMatrix(curlShadowShaderMatrix);
    paint.setShader(curlShadow);
    c.save();
    shadowMatrix.reset();
    shadowMatrix.setSkew(side * slant / h, 0, ridge, touchAnchor * h);
    c.concat(shadowMatrix);
    c.drawRect(
        Math.min(ridge, ridge + side * extent),
        0,
        Math.max(ridge, ridge + side * extent),
        h,
        paint);
    c.restore();
    paint.setShader(null);
    c.drawBitmapMesh(front, cols, rows, frontMesh, 0, frontLight, 0, paint);
    c.drawBitmapMesh(back, cols, rows, backMesh, 0, backLight, 0, paint);
  }

  float[] frontMesh, backMesh;
  int[] frontLight, backLight;
  float touchAnchor = .5f;

  void project(
      float[] mesh,
      int[] light,
      int i,
      float d,
      float hinge,
      float radius,
      float spine,
      int sign,
      float y,
      float slant) {
    final float arc = (float) Math.PI * radius;
    if (d <= 0f) {
      mesh[2 * i] = spine + sign * (hinge + d);
      mesh[2 * i + 1] = y;
      light[i] = Color.WHITE;
    } else if (d >= arc) {
      mesh[2 * i] = spine + sign * (hinge - (d - arc));
      mesh[2 * i + 1] = y + slant * .16f;
      light[i] = Color.WHITE;
    } else {
      float theta = d / radius;
      float sin = (float) Math.sin(theta);
      float cos = (float) Math.cos(theta);
      mesh[2 * i] = spine + sign * (hinge + radius * sin);
      mesh[2 * i + 1] = y + slant * .08f * (1f - cos);
      int shade = 255 - (int) (70f * sin);
      light[i] = Color.rgb(shade, shade, shade);
    }
  }

  int lastFling;

  float itemHeight(int i) {
    if (webtoonTilingEnabled) {
      WebtoonTileCache.TiledPage tp = webtoonTiles.getPage(i);
      if (tp != null) return Math.max(1, getWidth() * tp.rawHeight / (float) tp.rawWidth);
    }
    Bitmap b = images.get(i);
    if (b != null) {
      Rect src = computeDrawSrcRect(i, b, -1, srcRect);
      int srcW = src != null ? src.width() : b.getWidth();
      int srcH = src != null ? src.height() : b.getHeight();
      return Math.max(1, getWidth() * srcH / (float) srcW);
    }
    Archive.PageMeta meta = archive.cachedMeta(i);
    if (meta.hasDimensions()) return Math.max(1, getWidth() * meta.height / (float) meta.width);
    return getWidth() * 1.45f;
  }

  void advanceScroll(float dy) {
    scrollY += dy;
    while (scrollY >= itemHeight(page) && page < count() - 1) {
      scrollY -= itemHeight(page);
      page++;
      save();
    }
    while (scrollY < 0 && page > 0) {
      page--;
      scrollY += itemHeight(page);
      save();
    }
    scrollY =
        Math.max(
            0,
            Math.min(
                scrollY,
                page == count() - 1
                    ? Math.max(0, itemHeight(page) - getHeight())
                    : itemHeight(page)));
    invalidate();
  }

  void continuous(Canvas c) {
    int bgPaper = effectivePaperColor();
    c.drawColor(bgPaper);
    float top = -scrollY;
    int msgColor = bgPaper == 0xff161817 || bgPaper == 0xff121212 ? 0xffc4c7c4 : 0xff4c524c;
    for (int i = page; i < count() && top < getHeight(); i++) {
      request(i, 0);
      float h = itemHeight(i);
      WebtoonTileCache.TiledPage tp = webtoonTilingEnabled ? webtoonTiles.getPage(i) : null;
      if (tp != null) {
        float scale = getWidth() / (float) tp.rawWidth;
        float visibleTopSrc = Math.max(0f, (-top) / scale);
        float visibleBottomSrc = Math.min(tp.rawHeight, (getHeight() - top) / scale);
        int firstTile = Math.max(0, (int) (visibleTopSrc / tp.tileHeight));
        int lastTile = Math.min(tp.tileCount - 1, (int) (visibleBottomSrc / tp.tileHeight));
        for (int t = firstTile; t <= lastTile; t++) {
          Bitmap tileBmp = webtoonTiles.getTile(i, t);
          float dstTop = top + tp.tileTop(t) * scale;
          float dstBot = top + tp.tileBottom(t) * scale;
          if (tileBmp != null) {
            pagePaint.setColor(-1);
            drawRect.set(0, dstTop, getWidth(), dstBot);
            c.drawBitmap(tileBmp, null, drawRect, pagePaint);
          } else {
            requestWebtoonTile(tp, t, 0);
          }
        }
        if (lastTile + 1 < tp.tileCount) requestWebtoonTile(tp, lastTile + 1, 1);
        if (firstTile - 1 >= 0) requestWebtoonTile(tp, firstTile - 1, 1);
        top += h;
        continue;
      }
      Bitmap b = images.get(i);
      if (b != null) {
        Rect src = computeDrawSrcRect(i, b, -1, srcRect);
        pagePaint.setColor(-1);
        drawRect.set(0, top, getWidth(), top + h);
        c.drawBitmap(b, src, drawRect, pagePaint);
      } else {
        paint.setColor(msgColor);
        paint.setTextSize(host.dp(14));
        paint.setTextAlign(Paint.Align.CENTER);
        c.drawText(
            errors.containsKey(i) ? "이미지를 읽을 수 없습니다" : "페이지 여는 중…",
            getWidth() / 2f,
            top + Math.min(h / 2, getHeight() / 2f),
            paint);
      }
      top += h;
    }
    request(page - 1, 1);
    request(page + 1, 1);
    request(page + 2, 2);
  }

  public void computeScroll() {
    if (fling.computeScrollOffset()) {
      int y = fling.getCurrY();
      advanceScroll(y - lastFling);
      lastFling = y;
      postInvalidateOnAnimation();
    }
  }

  void scaleAt(float newZoom, float x, float y) {
    float ratio = newZoom / zoom;
    panX = (x - getWidth() / 2f) * (1 - ratio) + panX * ratio;
    panY = (y - getHeight() / 2f) * (1 - ratio) + panY * ratio;
    zoom = newZoom;
    clampPan();
    invalidate();
  }

  void clampPan() {
    float mx = getWidth() * (zoom - 1) / 2, my = getHeight() * (zoom - 1) / 2;
    panX = Math.max(-mx, Math.min(mx, panX));
    panY = Math.max(-my, Math.min(my, panY));
  }

  boolean panFit(float dx, float dy) {
    if (fit == 0 || drag) return false;
    int[] group = spread(page);
    float w = getWidth() / (float) group.length, h = getHeight();
    if (dual() && group.length == 1 && !(solo && page == 0) && !landscape.get(page)) w /= 2;
    float overflow = 0;
    for (int i : group) {
      Bitmap b = window.image(i);
      if (b == null) continue;
      Rect src = computeDrawSrcRect(i, b, isSplitPage(i) ? splitStep : -1, srcRect);
      float srcW = src != null ? src.width() : b.getWidth();
      float srcH = src != null ? src.height() : b.getHeight();
      float aspect = srcW / srcH;
      overflow = Math.max(overflow, fit == 1 ? w / aspect - h : h * aspect - w);
    }
    if (overflow <= 1
        || (fit == 1 && Math.abs(dy) < Math.abs(dx))
        || (fit == 2 && Math.abs(dx) < Math.abs(dy))) return false;
    if (fit == 1) {
      float next = Math.max(-1, Math.min(1, fitPanY + dy * 2 / overflow));
      if (Math.abs(next - fitPanY) < 1e-4f) return false;
      fitPanY = next;
    } else {
      float next = Math.max(-1, Math.min(1, fitPanX + dx * 2 / overflow));
      if (Math.abs(next - fitPanX) < 1e-4f) return false;
      fitPanX = next;
    }
    invalidate();
    return true;
  }

  float lastX;

  public boolean onTouchEvent(MotionEvent e) {
    if (closed) return false;
    int action = e.getActionMasked();
    float x = e.getX(), y = e.getY();
    if (action == MotionEvent.ACTION_DOWN) {
      cancelEdgeLongPress();
      if (animator != null) animator.end();
      skipTouch = waitingToCommit;
      brightnessDrag = false;
      activeTaps = doubleZoom && center(x) ? centerDoubleTaps : immediateTaps;
      fling.abortAnimation();
      pinched = false;
      drag = false;
      downX = lastX = x;
      downY = lastY = y;
      touchStart = android.os.SystemClock.uptimeMillis();
      peakTravel = 0;
      touchAnchor = Math.max(0, Math.min(1, y / getHeight()));
      if (!skipTouch
          && longPressVolume
          && mode != 3
          && zoom <= 1.05f
          && !center(x)) {
        edgeLongPressArmed = true;
        edgeLongPressX = x;
        host.handler.postDelayed(edgeLongPress, longPressMs);
      }
    }
    if (skipTouch) return true;
    if (action == MotionEvent.ACTION_POINTER_DOWN) {
      cancelEdgeLongPress();
      pinched = true;
      brightnessDrag = false;
      cancelTurn();
    }
    if (pinchZoom) pinch.onTouchEvent(e);
    activeTaps.onTouchEvent(e);
    if (action == MotionEvent.ACTION_MOVE && !pinched && !pinch.isInProgress()) {
      float dx = x - downX;
      float dy = y - downY;
      if (edgeLongPressArmed) {
        float holdTol = host.dp(18);
        if (dx * dx + dy * dy > holdTol * holdTol) cancelEdgeLongPress();
      }
      if (!brightnessDrag
          && brightnessGesture
          && !drag
          && mode != 3
          && zoom <= 1.05f
          && downX < getWidth() * .18f
          && Math.abs(dy) > host.dp(12)
          && Math.abs(dy) > Math.abs(dx) * 1.8f) {
        cancelEdgeLongPress();
        brightnessDrag = true;
        initialBrightness = host.getWindow().getAttributes().screenBrightness;
        if (initialBrightness < 0)
          initialBrightness =
              android.provider.Settings.System.getInt(
                      host.getContentResolver(),
                      android.provider.Settings.System.SCREEN_BRIGHTNESS,
                      128)
                  / 255f;
      }
      if (brightnessDrag) {
        WindowManager.LayoutParams attrs = host.getWindow().getAttributes();
        attrs.screenBrightness = Math.max(.03f, Math.min(1, initialBrightness - dy / getHeight()));
        host.getWindow().setAttributes(attrs);
      } else if (zoom > 1.05f) {
        cancelEdgeLongPress();
        panX += x - lastX;
        panY += y - lastY;
        clampPan();
        invalidate();
      } else if (mode == 3) {
        if (Math.abs(dy) > host.dp(28)) cancelEdgeLongPress();
        advanceScroll(lastY - y);
      } else if (!panFit(x - lastX, y - lastY)
          && swipeTurn
          && (drag
              || Math.abs(dx) > touchSlop
                  && Math.abs(dx) > Math.abs(dy))) {
        if (!edgeLongPressArmed || Math.abs(dx) > host.dp(18)) {
          cancelEdgeLongPress();
          int dir = (rtl ? dx : -dx) > 0 ? 1 : -1;
          if (!drag) {
            drag = true;
            startTurn(dir);
          }
          if (target >= 0) {
            boolean half = dual() && spread(page).length == 2 && spread(target).length == 2;
            progress = Math.max(0, Math.min(1, (-side * dx) / (getWidth() * (half ? 1 : 2))));
            peakTravel = Math.max(peakTravel, progress);
            tilt =
                Math.max(
                    -1, Math.min(1, 2 * (downY / getHeight() - .5f) + (y - downY) / getHeight()));
            invalidate();
          }
        }
      }
    }
    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
      cancelEdgeLongPress();
    }
    if (action == MotionEvent.ACTION_UP
        && drag
        && target < 0
        && !pinched
        && nextStep(1) == null
        && (rtl ? x - downX : downX - x) > getWidth() * .15f) host.nextVolume();
    if (action == MotionEvent.ACTION_UP
        && drag
        && target < 0
        && !pinched
        && nextStep(-1) == null
        && (rtl ? downX - x : x - downX) > getWidth() * .15f) host.previousVolume();
    if (action == MotionEvent.ACTION_UP && drag && target >= 0) {
      boolean flick = progress > .045 && android.os.SystemClock.uptimeMillis() - touchStart < 330;
      boolean commit = peakTravel - progress < .055 && (progress > .17 || flick);
      settle(commit);
    }
    if (action == MotionEvent.ACTION_CANCEL) cancelTurn();
    lastX = x;
    lastY = y;
    return true;
  }

  void startTurn(int dir) {
    preparePages();
    int[] dest = nextStep(dir);
    if (dest == null) return;
    target = dest[0];
    targetSplitStep = dest[1];
    tapStartedTurn = false;
    turn = dir;
    side = (dir > 0) == rtl ? -1 : 1;
    progress = 0;
    clearLeaves();
  }

  void animateTurn(int dir) {
    if (target >= 0) return;
    int[] dest = nextStep(dir);
    if (dest == null) {
      if (dir > 0) host.nextVolume();
      else host.previousVolume();
      return;
    }
    startTurn(dir);
    if (target >= 0) {
      tapStartedTurn = true;
      tilt = .42f;
      settle(true);
    }
  }

  boolean turnReady() {
    return target >= 0 && window.ready(spread(page)) && window.ready(spread(target));
  }

  void resumeTurn() {
    if (target >= 0 && window.ready(spread(page))) window.present(spread(page));
    if (waitingToCommit && turnReady()) {
      waitingToCommit = false;
      settle(true);
    }
  }

  int activeEffect() {
    return tapStartedTurn ? tapEffect : effect;
  }

  void settle(boolean commit) {
    if (!turnReady()) {
      if (!commit) {
        finish(false);
        return;
      }
      waitingToCommit = true;
      progress = 0;
      invalidate();
      return;
    }
    if (activeEffect() == 2) {
      finish(commit);
      return;
    }
    animator = ValueAnimator.ofFloat(progress, commit ? 1 : 0);
    animator.setDuration(
        Math.max(90, (int) ((tapStartedTurn ? 145 : 260) * Math.abs((commit ? 1 : 0) - progress))));
    animator.setInterpolator(new DecelerateInterpolator());
    animator.addUpdateListener(
        a -> {
          progress = (float) a.getAnimatedValue();
          invalidate();
        });
    animator.addListener(
        new AnimatorListenerAdapter() {
          public void onAnimationEnd(Animator a) {
            finish(commit);
          }
        });
    animator.start();
  }

  void finish(boolean commit) {
    if (commit && target >= 0) {
      int nextPage = spread(target)[0];
      boolean pageChanged = nextPage != page;
      window.present(spread(target));
      page = nextPage;
      splitStep = isSplitPage(page) ? targetSplitStep : 0;
      pagesDirty = true;
      geoSettledPage = -1;
      if (pageChanged || (page == count() - 1 && splitStep == 1)) save();
      else host.readerStatus();
    }
    target = -1;
    targetSplitStep = 0;
    waitingToCommit = false;
    flushDeferredLandscape(false);
    progress = 0;
    animator = null;
    clearLeaves();
    invalidate();
  }

  void cancelTurn() {
    if (animator != null) {
      animator.removeAllListeners();
      animator.cancel();
      animator = null;
    }
    target = -1;
    targetSplitStep = 0;
    waitingToCommit = false;
    flushDeferredLandscape(false);
    progress = 0;
    clearLeaves();
    invalidate();
  }

  void close() {
    WindowManager.LayoutParams attrs = host.getWindow().getAttributes();
    if (attrs.screenBrightness != previousWindowBrightness) {
      attrs.screenBrightness = previousWindowBrightness;
      host.getWindow().setAttributes(attrs);
    }
    saveGeometry();
    storeScroll();
    closed = true;
    cancelEdgeLongPress();
    cancelTurn();
    fling.abortAnimation();
    io.getQueue().clear();
    io.shutdown();
    Thread closer =
        new Thread(
            () -> {
              try {
                io.awaitTermination(3, TimeUnit.SECONDS);
              } catch (InterruptedException ignored) {
              }
              try {
                archive.close();
              } catch (Exception ignored) {
              }
            },
            "ccomics-reader-close");
    closer.setDaemon(true);
    closer.start();
    images.evictAll();
    webtoonTiles.clear();
    cropRects.clear();
    window.clear();
    front = null;
    back = null;
  }
}
