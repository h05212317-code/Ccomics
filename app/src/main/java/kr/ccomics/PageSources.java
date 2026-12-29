package kr.ccomics;

import android.content.Context;
import android.graphics.*;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import jcifs.CIFSContext;
import jcifs.smb.SmbFile;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;

/**
 * PDF(Android 내장 PdfRenderer) 및 7z/CB7(Apache Commons Compress SevenZFile) 확장 포맷 페이지 소스.
 * Archive가 공통 인터페이스를 통해 ZIP/CBZ와 동일한 방식으로 페이지를 디코딩·색인할 수 있게 한다.
 */
final class PageSources {
  interface PageSource extends Closeable {
    int pageCount();

    String pageName(int i);

    Archive.PageMeta cachedMeta(int i);

    Archive.PageMeta probeMeta(int i) throws IOException;

    boolean landscape(int i) throws IOException;

    Bitmap decode(int i, int width, int height) throws IOException;

    Bitmap decodeCover(int i, int width, int height) throws IOException;

    String fingerprint() throws Exception;

    Archive.ComicInfo comicInfo();

    default byte[] readRawPageBytes(int i) throws IOException {
      return null;
    }
  }

  static boolean isPdf(String name) {
    if (name == null) return false;
    int q = name.indexOf('?');
    String clean = q >= 0 ? name.substring(0, q) : name;
    return clean.toLowerCase(Locale.ROOT).endsWith(".pdf");
  }

  static boolean isSevenZ(String name) {
    if (name == null) return false;
    int q = name.indexOf('?');
    String clean = q >= 0 ? name.substring(0, q) : name;
    String lower = clean.toLowerCase(Locale.ROOT);
    return lower.endsWith(".7z") || lower.endsWith(".cb7");
  }

  static PageSource openExtra(
      Context ctx, String address, CIFSContext smb, String httpAuth, long knownSize)
      throws Exception {
    if (isPdf(address)) return new PdfPageSource(ctx, address, smb, httpAuth);
    if (isSevenZ(address)) return new SevenZPageSource(ctx, address, smb, httpAuth, knownSize);
    return null;
  }

  private static File spoolStreamToTemp(Context ctx, InputStream in, String suffix)
      throws IOException {
    if (in == null) throw new IOException("파일을 열 수 없습니다.");
    Archive.clearSpools(ctx);
    File temp = File.createTempFile("pages-", suffix, ctx.getCacheDir());
    long budget = 512L << 20;
    try (InputStream src = in;
        OutputStream out = new FileOutputStream(temp)) {
      byte[] buf = new byte[65536];
      int n;
      while ((n = src.read(buf)) != -1) {
        budget -= n;
        if (budget < 0) throw new IOException("임시 저장 공간 한도 512MB를 초과했습니다.");
        out.write(buf, 0, n);
      }
    } catch (IOException | RuntimeException e) {
      temp.delete();
      throw e;
    }
    synchronized (Archive.class) {
      Archive.activeSpools.add(temp);
    }
    return temp;
  }

  /** Android 내장 PdfRenderer 기반 PDF 페이지 소스(외부 라이브러리 0). */
  static final class PdfPageSource implements PageSource {
    private final ParcelFileDescriptor pfd;
    private final PdfRenderer renderer;
    private final File spool;
    private final int count;
    private final long fileSize;
    private final Object lock = new Object();
    private final ConcurrentHashMap<Integer, Archive.PageMeta> metas = new ConcurrentHashMap<>();

    PdfPageSource(Context ctx, String address, CIFSContext smb, String httpAuth) throws Exception {
      ParcelFileDescriptor openedPfd = null;
      File temp = null;
      long size = 0L;
      try {
        if (address.startsWith("smb://")) {
          try (SmbFile sf = new SmbFile(address, smb);
              InputStream in = sf.getInputStream()) {
            temp = spoolStreamToTemp(ctx, in, ".pdf");
          }
          size = temp.length();
          openedPfd = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY);
        } else if (WebDav.isUrl(address)) {
          String wire = WebDav.resolveTransportUrl(address, httpAuth);
          okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(wire).get();
          if (httpAuth != null && !httpAuth.isEmpty()) rb.header("Authorization", httpAuth);
          try (okhttp3.Response res = WebDav.call(rb.build())) {
            if (!res.isSuccessful() || res.body() == null) throw WebDav.fail(res.code(), address);
            temp = spoolStreamToTemp(ctx, res.body().byteStream(), ".pdf");
          }
          size = temp.length();
          openedPfd = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY);
        } else {
          Uri uri = Uri.parse(address);
          if ("file".equals(uri.getScheme())) {
            File f = new File(uri.getPath());
            size = f.length();
            openedPfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
          } else {
            ParcelFileDescriptor direct = ctx.getContentResolver().openFileDescriptor(uri, "r");
            if (direct == null) throw new IOException("PDF 파일 접근 권한을 확인하세요.");
            if (direct.getStatSize() > 0) size = direct.getStatSize();
            openedPfd = direct;
          }
        }
        renderer = new PdfRenderer(openedPfd);
        pfd = openedPfd;
        spool = temp;
        fileSize = size;
        count = renderer.getPageCount();
        if (count <= 0) throw new IOException("PDF에 표시할 페이지가 없습니다.");
      } catch (Exception e) {
        try {
          if (openedPfd != null) openedPfd.close();
        } catch (Exception ignored) {
        }
        Archive.release(temp);
        throw e;
      }
    }

    @Override
    public int pageCount() {
      return count;
    }

    @Override
    public String pageName(int i) {
      return String.format(Locale.US, "page_%04d.pdf", i + 1);
    }

    @Override
    public Archive.PageMeta cachedMeta(int i) {
      Archive.PageMeta m = metas.get(i);
      if (m != null) return m;
      return new Archive.PageMeta(pageName(i), "PDF", 0L, 0, 0);
    }

    @Override
    public Archive.PageMeta probeMeta(int i) throws IOException {
      Archive.PageMeta cached = metas.get(i);
      if (cached != null && cached.hasDimensions()) return cached;
      if (i < 0 || i >= count) return cachedMeta(i);
      synchronized (lock) {
        try (PdfRenderer.Page page = renderer.openPage(i)) {
          Archive.PageMeta m =
              new Archive.PageMeta(pageName(i), "PDF", 0L, page.getWidth(), page.getHeight());
          metas.put(i, m);
          return m;
        }
      }
    }

    @Override
    public boolean landscape(int i) throws IOException {
      Archive.PageMeta m = probeMeta(i);
      return m.width > m.height && m.height > 0;
    }

    @Override
    public Bitmap decode(int i, int width, int height) throws IOException {
      return renderPage(i, width, height, false);
    }

    @Override
    public Bitmap decodeCover(int i, int width, int height) throws IOException {
      return renderPage(i, width, height, true);
    }

    private Bitmap renderPage(int i, int width, int height, boolean cover) throws IOException {
      if (i < 0 || i >= count) throw new IOException("페이지 범위를 벗어났습니다.");
      synchronized (lock) {
        try (PdfRenderer.Page page = renderer.openPage(i)) {
          int pw = Math.max(1, page.getWidth());
          int ph = Math.max(1, page.getHeight());
          metas.put(i, new Archive.PageMeta(pageName(i), "PDF", 0L, pw, ph));
          float targetW = Math.max(cover ? 240 : 1080, width);
          float targetH = Math.max(cover ? 340 : 1440, height);
          float scale = Math.min(targetW / pw, targetH / ph);
          if (!cover) scale = Math.max(scale, Math.min(2.2f, 1600f / Math.max(pw, ph)));
          int bw = Math.max(1, Math.min(4096, Math.round(pw * scale)));
          int bh = Math.max(1, Math.min(4096, Math.round(ph * scale)));
          long maxPx = cover ? 400_000L : 6_000_000L;
          if ((long) bw * bh > maxPx) {
            double shrink = Math.sqrt(maxPx / (double) ((long) bw * bh));
            bw = Math.max(1, (int) Math.round(bw * shrink));
            bh = Math.max(1, (int) Math.round(bh * shrink));
          }
          Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
          bmp.eraseColor(Color.WHITE);
          page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
          return bmp;
        }
      }
    }

    @Override
    public String fingerprint() throws Exception {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update("PDF".getBytes("UTF-8"));
      digest.update(ByteBuffer.allocate(16).putLong(fileSize).putInt(count).array());
      Archive.PageMeta first = probeMeta(0);
      digest.update(ByteBuffer.allocate(8).putInt(first.width).putInt(first.height).array());
      return android.util.Base64.encodeToString(digest.digest(), 2);
    }

    @Override
    public Archive.ComicInfo comicInfo() {
      return null;
    }

    @Override
    public void close() throws IOException {
      synchronized (lock) {
        try {
          renderer.close();
        } finally {
          try {
            pfd.close();
          } finally {
            Archive.release(spool);
          }
        }
      }
    }
  }

  /** Apache Commons Compress SevenZFile 기반 7z / CB7 페이지 소스. */
  static final class SevenZPageSource implements PageSource {
    private final SevenZFile sevenZ;
    private final File spool;
    private final List<SevenZArchiveEntry> entries = new ArrayList<>();
    private final ConcurrentHashMap<Integer, Archive.PageMeta> metas = new ConcurrentHashMap<>();
    private final Object lock = new Object();
    private Archive.ComicInfo comicInfo;

    SevenZPageSource(
        Context ctx, String address, CIFSContext smb, String httpAuth, long knownSize)
        throws Exception {
      SeekableByteChannel channel = null;
      File temp = null;
      try {
        if (address.startsWith("smb://")) {
          channel = new Archive.RemoteChannel(new SmbFile(address, smb));
        } else if (WebDav.isUrl(address)) {
          channel = new WebDav.Channel(ctx, address, httpAuth, knownSize);
        } else {
          Uri uri = Uri.parse(address);
          ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r");
          if (pfd == null) throw new IOException("7z 파일 접근 권한을 확인하세요.");
          java.nio.channels.FileChannel fc =
              new ParcelFileDescriptor.AutoCloseInputStream(pfd).getChannel();
          try {
            fc.position(0);
            if (fc.size() <= 0) throw new IOException();
            channel = fc;
          } catch (IOException noSeek) {
            fc.close();
            temp = spoolStreamToTemp(ctx, ctx.getContentResolver().openInputStream(uri), ".7z");
            channel = new FileInputStream(temp).getChannel();
          }
        }
        sevenZ = SevenZFile.builder().setSeekableByteChannel(channel).get();
        spool = temp;
        SevenZArchiveEntry comicEntry = null;
        for (SevenZArchiveEntry e : sevenZ.getEntries()) {
          if (e == null || e.isDirectory()) continue;
          String name = e.getName();
          if (name == null) continue;
          if (comicEntry == null
              && Archive.isComicInfoEntryName(name)
              && e.getSize() > 0
              && e.getSize() <= (1L << 20)) {
            comicEntry = e;
          }
          if (Order.image(name)) entries.add(e);
        }
        entries.sort((a, b) -> Order.natural(a.getName(), b.getName()));
        if (entries.isEmpty()) throw new IOException("7z 아카이브에 지원하는 이미지가 없습니다.");
        int cover = 0;
        for (int i = 1; i < entries.size(); i++) {
          if (Order.coverRank(entries.get(i).getName()) < Order.coverRank(entries.get(cover).getName())) {
            cover = i;
          }
        }
        if (cover != 0 && Order.coverRank(entries.get(cover).getName()) <= 1) {
          entries.add(0, entries.remove(cover));
        }
        if (comicEntry != null) {
          try (InputStream in = sevenZ.getInputStream(comicEntry)) {
            comicInfo = Archive.parseComicInfo(in);
          } catch (Exception ignored) {
          }
        }
      } catch (Exception e) {
        try {
          if (channel != null) channel.close();
        } catch (Exception ignored) {
        }
        Archive.release(temp);
        throw e;
      }
    }

    @Override
    public int pageCount() {
      return entries.size();
    }

    @Override
    public String pageName(int i) {
      return entries.get(i).getName();
    }

    @Override
    public Archive.PageMeta cachedMeta(int i) {
      if (i < 0 || i >= entries.size()) return new Archive.PageMeta("", "", 0L, 0, 0);
      Archive.PageMeta m = metas.get(i);
      if (m != null) return m;
      SevenZArchiveEntry e = entries.get(i);
      return new Archive.PageMeta(
          Archive.baseName(e.getName()),
          Archive.formatLabel(null, e.getName()),
          Math.max(0L, e.getSize()),
          0,
          0);
    }

    @Override
    public byte[] readRawPageBytes(int i) throws IOException {
      if (i < 0 || i >= entries.size()) return null;
      SevenZArchiveEntry e = entries.get(i);
      long sz = e.getSize();
      if (sz < 1 || sz > (32L << 20)) return null;
      synchronized (lock) {
        try (InputStream in = sevenZ.getInputStream(e)) {
          ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(sz, 16 << 20));
          byte[] buf = new byte[32768];
          int n;
          while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
          return out.toByteArray();
        }
      }
    }

    @Override
    public Archive.PageMeta probeMeta(int i) throws IOException {
      Archive.PageMeta cached = metas.get(i);
      if (cached != null && cached.hasDimensions()) return cached;
      byte[] raw = readRawPageBytes(i);
      if (raw == null || raw.length == 0) return cachedMeta(i);
      BitmapFactory.Options o = new BitmapFactory.Options();
      o.inJustDecodeBounds = true;
      BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
      SevenZArchiveEntry e = entries.get(i);
      Archive.PageMeta meta =
          new Archive.PageMeta(
              Archive.baseName(e.getName()),
              Archive.formatLabel(o.outMimeType, e.getName()),
              Math.max(0L, e.getSize()),
              Math.max(0, o.outWidth),
              Math.max(0, o.outHeight));
      if (meta.hasDimensions()) metas.put(i, meta);
      return meta;
    }

    @Override
    public boolean landscape(int i) throws IOException {
      Archive.PageMeta m = probeMeta(i);
      return m.width > m.height && m.height > 0;
    }

    @Override
    public Bitmap decode(int i, int width, int height) throws IOException {
      return decodeInternal(i, width, height, false);
    }

    @Override
    public Bitmap decodeCover(int i, int width, int height) throws IOException {
      return decodeInternal(i, width, height, true);
    }

    private Bitmap decodeInternal(int i, int width, int height, boolean cover) throws IOException {
      byte[] raw = readRawPageBytes(i);
      if (raw == null || raw.length == 0) throw new IOException("7z 이미지 크기를 읽을 수 없습니다.");
      SevenZArchiveEntry e = entries.get(i);
      BitmapFactory.Options o = new BitmapFactory.Options();
      o.inJustDecodeBounds = true;
      BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
      if (o.outWidth < 1 || o.outHeight < 1) throw new IOException("손상되었거나 지원하지 않는 이미지입니다.");
      Archive.PageMeta meta =
          new Archive.PageMeta(
              Archive.baseName(e.getName()),
              Archive.formatLabel(o.outMimeType, e.getName()),
              Math.max(0L, e.getSize()),
              o.outWidth,
              o.outHeight);
      metas.put(i, meta);
      o.inSampleSize = Archive.computeSampleSizePublic(o.outWidth, o.outHeight, width, height);
      if (cover) o.inPreferredConfig = Bitmap.Config.RGB_565;
      o.inJustDecodeBounds = false;
      Bitmap b = BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
      if (b == null) throw new IOException("이미지를 열 수 없습니다.");
      return b;
    }

    @Override
    public String fingerprint() throws Exception {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (SevenZArchiveEntry e : entries) {
        digest.update(e.getName().getBytes("UTF-8"));
        digest.update((byte) 0);
        digest.update(ByteBuffer.allocate(16).putLong(e.getCrcValue()).putLong(e.getSize()).array());
      }
      return android.util.Base64.encodeToString(digest.digest(), 2);
    }

    @Override
    public Archive.ComicInfo comicInfo() {
      return comicInfo;
    }

    @Override
    public void close() throws IOException {
      synchronized (lock) {
        try {
          sevenZ.close();
        } finally {
          Archive.release(spool);
        }
      }
    }
  }
}
