package kr.ccomics;

import android.graphics.*;
import android.util.LruCache;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 초장축 웹툰 이미지(세로가 가로의 3배 초과 또는 4096px 초과)를 BitmapRegionDecoder로
 * 화면에 보이는 세로 타일 조각만 원본 해상도에 가깝게 디코딩하는 경량 타일 캐시.
 */
final class WebtoonTileCache {
  static final String PREF_WEBTOON_TILING = "webtoonTilingEnabled";
  static final int MAX_SAFE_SINGLE_DIM = 4096;

  static boolean shouldTile(int width, int height) {
    return width > 0 && height > 0 && (height > width * 3 || height > MAX_SAFE_SINGLE_DIM);
  }

  static final class TiledPage {
    final int page;
    final int rawWidth;
    final int rawHeight;
    final int tileHeight;
    final int tileCount;
    private final BitmapRegionDecoder decoder;
    private boolean recycled;

    TiledPage(int page, BitmapRegionDecoder decoder) {
      this.page = page;
      this.decoder = decoder;
      this.rawWidth = Math.max(1, decoder.getWidth());
      this.rawHeight = Math.max(1, decoder.getHeight());
      this.tileHeight = Math.max(1024, Math.min(2048, rawWidth * 2));
      this.tileCount = Math.max(1, (rawHeight + tileHeight - 1) / tileHeight);
    }

    int tileTop(int tileIdx) {
      return tileIdx * tileHeight;
    }

    int tileBottom(int tileIdx) {
      return Math.min(rawHeight, (tileIdx + 1) * tileHeight);
    }

    synchronized Bitmap decodeTile(int tileIdx, int targetViewWidth) {
      if (recycled || tileIdx < 0 || tileIdx >= tileCount) return null;
      int top = tileTop(tileIdx);
      int bottom = tileBottom(tileIdx);
      if (bottom <= top) return null;
      BitmapFactory.Options opts = new BitmapFactory.Options();
      int sample = 1;
      int wantW = Math.max(720, targetViewWidth);
      while (rawWidth / (sample * 2) >= wantW) sample *= 2;
      opts.inSampleSize = sample;
      opts.inPreferredConfig = Bitmap.Config.RGB_565;
      try {
        return decoder.decodeRegion(new Rect(0, top, rawWidth, bottom), opts);
      } catch (Exception | OutOfMemoryError ignored) {
        return null;
      }
    }

    synchronized void recycle() {
      if (!recycled) {
        recycled = true;
        try {
          decoder.recycle();
        } catch (Exception ignored) {
        }
      }
    }
  }

  private final ConcurrentHashMap<Integer, TiledPage> pages = new ConcurrentHashMap<>();
  private final Set<Long> loadingTiles = ConcurrentHashMap.newKeySet();
  private final LruCache<Long, Bitmap> tiles =
      new LruCache<Long, Bitmap>(
          (int) Math.min(36L << 20, Math.max(12L << 20, Runtime.getRuntime().maxMemory() / 8))) {
        @Override
        protected int sizeOf(Long key, Bitmap value) {
          return value == null ? 0 : value.getAllocationByteCount();
        }
      };

  static long tileKey(int page, int tileIdx) {
    return (((long) page) << 20) | (tileIdx & 0xfffffL);
  }

  TiledPage getPage(int page) {
    return pages.get(page);
  }

  boolean hasPage(int page) {
    return pages.containsKey(page);
  }

  TiledPage openPage(int page, byte[] rawBytes) throws IOException {
    if (rawBytes == null || rawBytes.length == 0) return null;
    TiledPage existing = pages.get(page);
    if (existing != null) return existing;
    BitmapRegionDecoder dec = BitmapRegionDecoder.newInstance(rawBytes, 0, rawBytes.length, false);
    if (dec == null) return null;
    if (!shouldTile(dec.getWidth(), dec.getHeight())) {
      dec.recycle();
      return null;
    }
    TiledPage tp = new TiledPage(page, dec);
    TiledPage prev = pages.putIfAbsent(page, tp);
    if (prev != null) {
      tp.recycle();
      return prev;
    }
    pruneFarDecoders(page);
    return tp;
  }

  void pruneFarDecoders(int anchorPage) {
    if (pages.size() <= 3) return;
    for (Integer p : new ArrayList<>(pages.keySet())) {
      if (Math.abs(p - anchorPage) > 2) {
        TiledPage removed = pages.remove(p);
        if (removed != null) removed.recycle();
      }
    }
  }

  Bitmap getTile(int page, int tileIdx) {
    return tiles.get(tileKey(page, tileIdx));
  }

  boolean markTileLoading(int page, int tileIdx) {
    return loadingTiles.add(tileKey(page, tileIdx));
  }

  void putTile(int page, int tileIdx, Bitmap bmp) {
    long k = tileKey(page, tileIdx);
    loadingTiles.remove(k);
    if (bmp != null) tiles.put(k, bmp);
  }

  void clearTileLoading(int page, int tileIdx) {
    loadingTiles.remove(tileKey(page, tileIdx));
  }

  void trimTo(int maxBytes) {
    if (maxBytes <= 0) tiles.evictAll();
    else tiles.trimToSize(maxBytes);
  }

  void clear() {
    tiles.evictAll();
    loadingTiles.clear();
    for (TiledPage tp : pages.values()) tp.recycle();
    pages.clear();
  }
}
