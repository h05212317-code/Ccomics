package kr.ccomics;

import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.*;
import java.nio.*;
import java.nio.channels.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import jcifs.*;
import jcifs.config.PropertyConfiguration;
import jcifs.context.BaseContext;
import jcifs.smb.*;
import org.apache.commons.compress.archivers.zip.*;

final class Archive implements Closeable {
  ZipFile zip;
  final Object zipLock = new Object();
  /** PC 원격 폴더 책이면 그 파일의 보관본(읽기 화면에서 미리 받기 시작용). */
  WebDav.Cache remote;
  /** 표지·쪽수 색인 전용 무디스크 부분 읽기 채널. */
  WebDav.QuickChannel quick;
  final List<ZipArchiveEntry> pages = new ArrayList<>();
  final ConcurrentHashMap<Integer, PageMeta> pageMeta = new ConcurrentHashMap<>();
  final File spool;

  /** 페이지별 원본 이미지 메타데이터(파일명·포맷·용량·원본 해상도). */
  static final class PageMeta {
    final String name;
    final String format;
    final long bytes;
    final int width;
    final int height;

    PageMeta(String name, String format, long bytes, int width, int height) {
      this.name = name;
      this.format = format;
      this.bytes = bytes;
      this.width = width;
      this.height = height;
    }

    boolean hasDimensions() {
      return width > 0 && height > 0;
    }
  }

  static String baseName(String entryName) {
    if (entryName == null) return "";
    String p = entryName.replace('\\', '/');
    int slash = p.lastIndexOf('/');
    return slash >= 0 ? p.substring(slash + 1) : p;
  }

  static String extensionFormat(String name) {
    if (name == null) return "";
    int dot = name.lastIndexOf('.');
    if (dot < 0 || dot + 1 >= name.length()) return "";
    String ext = name.substring(dot + 1).toUpperCase(Locale.ROOT);
    return "JPEG".equals(ext) ? "JPG" : ext;
  }

  static String formatLabel(String mime, String entryName) {
    if (mime != null && !mime.isEmpty()) {
      String m = mime.toLowerCase(Locale.ROOT);
      if (m.contains("jpeg") || m.contains("jpg")) return "JPG";
      if (m.contains("webp")) return "WEBP";
      if (m.contains("png")) return "PNG";
      if (m.contains("gif")) return "GIF";
      if (m.contains("avif")) return "AVIF";
      if (m.contains("heif") || m.contains("heic")) return "HEIF";
      if (m.contains("bmp")) return "BMP";
    }
    return extensionFormat(baseName(entryName));
  }
  static final long MAX_PAGE = 128L << 20;
  static final Set<File> activeSpools = new HashSet<>();

  static synchronized void clearSpools(Context ctx) {
    File[] files = ctx.getCacheDir().listFiles((dir, n) -> n.startsWith("pages-"));
    if (files != null) for (File f : files) if (!activeSpools.contains(f)) f.delete();
  }

  static synchronized File spool(Context ctx, Uri uri) throws IOException {
    clearSpools(ctx);
    long budget = 512L << 20;
    for (File active : activeSpools) budget -= active.length();
    File temp = File.createTempFile("pages-", ".zip", ctx.getCacheDir());
    try (InputStream in = ctx.getContentResolver().openInputStream(uri);
        OutputStream out = new FileOutputStream(temp)) {
      if (in == null) throw new IOException("파일을 열 수 없습니다.");
      byte[] buf = new byte[65536];
      int n;
      while ((n = in.read(buf)) != -1) {
        budget -= n;
        if (budget < 0) throw new IOException("임시 저장 공간 한도 512MB를 초과했습니다.");
        out.write(buf, 0, n);
      }
    } catch (IOException | RuntimeException e) {
      temp.delete();
      throw e;
    }
    activeSpools.add(temp);
    return temp;
  }

  static synchronized void release(File temp) {
    if (temp != null) {
      activeSpools.remove(temp);
      temp.delete();
    }
  }

  static final class RemoteChannel implements SeekableByteChannel {
    final SmbRandomAccessFile file;
    final SmbFile resource;
    long pos, length, blockStart = -1;
    byte[] block = new byte[65536];
    int used;
    boolean open = true;

    RemoteChannel(SmbFile resource) throws IOException {
      this.resource = resource;
      file = new SmbRandomAccessFile(resource, "r");
      length = file.length();
    }

    public synchronized int read(ByteBuffer dst) throws IOException {
      if (!dst.hasRemaining()) return 0;
      if (pos >= length) return -1;
      if (pos < blockStart || pos >= blockStart + used) {
        file.seek(pos);
        used = file.read(block);
        blockStart = pos;
        if (used <= 0) return -1;
      }
      int index = (int) (pos - blockStart), n = Math.min(dst.remaining(), used - index);
      dst.put(block, index, n);
      pos += n;
      return n;
    }

    public int write(ByteBuffer src) {
      throw new NonWritableChannelException();
    }

    public long position() {
      return pos;
    }

    public SeekableByteChannel position(long p) {
      if (p < 0) throw new IllegalArgumentException();
      pos = p;
      return this;
    }

    public long size() {
      return length;
    }

    public SeekableByteChannel truncate(long n) {
      throw new NonWritableChannelException();
    }

    public boolean isOpen() {
      return open;
    }

    public void close() throws IOException {
      open = false;
      try {
        file.close();
      } finally {
        resource.close();
      }
    }
  }

  static CIFSContext server(String user, String pass) throws Exception {
    Properties p = new Properties();
    p.setProperty("jcifs.smb.client.minVersion", "SMB202");
    p.setProperty("jcifs.smb.client.maxVersion", "SMB311");
    p.setProperty("jcifs.smb.client.responseTimeout", "12000");
    String[] parts = user.split("\\\\", 2);
    return new BaseContext(new PropertyConfiguration(p))
        .withCredentials(
            new NtlmPasswordAuthenticator(
                parts.length == 2 ? parts[0] : "", parts[parts.length - 1], pass));
  }

  /** 묶음 ZIP 안의 권 ZIP 주소: 바깥 파일 주소 + 줄바꿈 + 안쪽 항목 경로. */
  static final char NESTED = '\n';

  static String nested(String outer, String entry) {
    return outer + NESTED + entry;
  }

  static boolean volumeFile(String name) {
    return name.toLowerCase(Locale.ROOT).matches("(?s).*\\.(cbz|zip)$");
  }

  /** 이미지가 거의 없고 권 ZIP을 담은 묶음 파일일 때 스캔 단계로 안쪽 목록을 알린다. */
  static final class Bundle extends IOException {
    final List<ZipArchiveEntry> volumes;

    Bundle(List<ZipArchiveEntry> volumes) {
      super("권 ZIP 묶음");
      this.volumes = volumes;
    }
  }

  /** 바깥 ZIP의 무압축 항목을 그대로 읽는 구간 채널. */
  static final class Slice implements SeekableByteChannel {
    final SeekableByteChannel base;
    final long start, length;
    long pos;

    Slice(SeekableByteChannel base, long start, long length) {
      this.base = base;
      this.start = start;
      this.length = length;
    }

    public int read(ByteBuffer dst) throws IOException {
      if (pos >= length) return -1;
      synchronized (base) {
        int limit = dst.limit();
        if (dst.remaining() > length - pos) dst.limit(dst.position() + (int) (length - pos));
        try {
          base.position(start + pos);
          int n = base.read(dst);
          if (n > 0) pos += n;
          return n;
        } finally {
          dst.limit(limit);
        }
      }
    }

    public int write(ByteBuffer src) {
      throw new NonWritableChannelException();
    }

    public long position() {
      return pos;
    }

    public SeekableByteChannel position(long p) {
      if (p < 0) throw new IllegalArgumentException();
      pos = p;
      return this;
    }

    public long size() {
      return length;
    }

    public SeekableByteChannel truncate(long n) {
      throw new NonWritableChannelException();
    }

    public boolean isOpen() {
      return base.isOpen();
    }

    public void close() {}
  }

  private static final java.nio.charset.Charset[] ZIP_CHARSETS = initZipCharsets();

  private static java.nio.charset.Charset[] initZipCharsets() {
    List<java.nio.charset.Charset> list = new ArrayList<>(3);
    list.add(java.nio.charset.StandardCharsets.UTF_8);
    for (String name : new String[] {"MS949", "MS932"}) {
      try {
        list.add(java.nio.charset.Charset.forName(name));
      } catch (Exception ignored) {
      }
    }
    return list.toArray(new java.nio.charset.Charset[0]);
  }

  /** 인코딩 재시도 중 commons-compress가 실패 시 원본 채널을 닫아버리지 않도록 보호하는 래퍼. */
  private static final class GuardedChannel implements SeekableByteChannel {
    final SeekableByteChannel delegate;
    volatile boolean allowClose;

    GuardedChannel(SeekableByteChannel delegate) {
      this.delegate = delegate;
    }

    public int read(ByteBuffer dst) throws IOException {
      return delegate.read(dst);
    }

    public int write(ByteBuffer src) throws IOException {
      return delegate.write(src);
    }

    public long position() throws IOException {
      return delegate.position();
    }

    public SeekableByteChannel position(long p) throws IOException {
      delegate.position(p);
      return this;
    }

    public long size() throws IOException {
      return delegate.size();
    }

    public SeekableByteChannel truncate(long s) throws IOException {
      delegate.truncate(s);
      return this;
    }

    public boolean isOpen() {
      return delegate.isOpen();
    }

    public void close() throws IOException {
      if (allowClose) delegate.close();
    }
  }

  private static boolean isCharsetFailure(Throwable t) {
    while (t != null) {
      if (t instanceof java.nio.charset.CharacterCodingException) return true;
      t = t.getCause();
    }
    return false;
  }

  /** 바이트 배열이 엄격한 UTF-8 규칙을 따르는지 검사한다(ASCII 포함). */
  private static boolean isValidUtf8(byte[] raw) {
    if (raw == null || raw.length == 0) return true;
    int i = 0, n = raw.length;
    while (i < n) {
      int b0 = raw[i] & 0xff;
      if (b0 < 0x80) {
        i++;
      } else if (b0 >= 0xc2 && b0 <= 0xdf) {
        if (i + 1 >= n || (raw[i + 1] & 0xc0) != 0x80) return false;
        i += 2;
      } else if (b0 >= 0xe0 && b0 <= 0xef) {
        if (i + 2 >= n) return false;
        int b1 = raw[i + 1] & 0xff, b2 = raw[i + 2] & 0xff;
        if ((b1 & 0xc0) != 0x80 || (b2 & 0xc0) != 0x80) return false;
        if (b0 == 0xe0 && b1 < 0xa0) return false;
        if (b0 == 0xed && b1 >= 0xa0) return false;
        i += 3;
      } else if (b0 >= 0xf0 && b0 <= 0xf4) {
        if (i + 3 >= n) return false;
        int b1 = raw[i + 1] & 0xff, b2 = raw[i + 2] & 0xff, b3 = raw[i + 3] & 0xff;
        if ((b1 & 0xc0) != 0x80 || (b2 & 0xc0) != 0x80 || (b3 & 0xc0) != 0x80) return false;
        if (b0 == 0xf0 && b1 < 0x90) return false;
        if (b0 == 0xf4 && b1 > 0x8f) return false;
        i += 4;
      } else {
        return false;
      }
    }
    return true;
  }

  private static boolean hasInvalidUtf8RawName(ZipFile zf) {
    Enumeration<ZipArchiveEntry> entries = zf.getEntries();
    while (entries.hasMoreElements()) {
      ZipArchiveEntry e = entries.nextElement();
      if (!e.getGeneralPurposeBit().usesUTF8ForNames() && !isValidUtf8(e.getRawName())) {
        return true;
      }
    }
    return false;
  }

  private static ZipFile openZipWithCharsets(
      GuardedChannel guarded, boolean ignoreLocalHeader) throws IOException {
    IOException firstError = null;
    boolean utf8HadInvalidRaw = false;
    for (int i = 0; i < ZIP_CHARSETS.length; i++) {
      java.nio.charset.Charset cs = ZIP_CHARSETS[i];
      try {
        guarded.position(0);
        ZipFile zf =
            ZipFile.builder()
                .setSeekableByteChannel(guarded)
                .setCharset(cs)
                .setIgnoreLocalFileHeader(ignoreLocalHeader)
                .get();
        if (java.nio.charset.StandardCharsets.UTF_8.equals(cs) && hasInvalidUtf8RawName(zf)) {
          // commons-compress UTF-8은 깨진 바이트를 '?'로 치환하므로 원본 바이트로 검증해 MS949·MS932를 시도한다.
          utf8HadInvalidRaw = true;
          zf.close();
          continue;
        }
        guarded.allowClose = true;
        return zf;
      } catch (IOException ex) {
        if (firstError == null) firstError = ex;
        if (!isCharsetFailure(ex)) throw ex;
      }
    }
    if (utf8HadInvalidRaw) {
      // 한 ZIP 안에 MS949와 UTF-8이 뒤섞여 모든 단일 문자셋이 실패한 경우 UTF-8 치환 모드로 안전하게 연다.
      guarded.position(0);
      ZipFile zf =
          ZipFile.builder()
              .setSeekableByteChannel(guarded)
              .setCharset(java.nio.charset.StandardCharsets.UTF_8)
              .setIgnoreLocalFileHeader(ignoreLocalHeader)
              .get();
      guarded.allowClose = true;
      return zf;
    }
    if (firstError != null && isCharsetFailure(firstError)) {
      guarded.position(0);
      ZipFile zf =
          ZipFile.builder()
              .setSeekableByteChannel(guarded)
              .setCharset(java.nio.charset.StandardCharsets.ISO_8859_1)
              .setIgnoreLocalFileHeader(ignoreLocalHeader)
              .get();
      guarded.allowClose = true;
      return zf;
    }
    throw firstError != null ? firstError : new IOException("ZIP 파일을 열 수 없습니다.");
  }

  static ZipFile zipFile(SeekableByteChannel channel) throws IOException {
    return zipFile(channel, false);
  }

  static ZipFile zipFile(SeekableByteChannel channel, boolean allowFallback) throws IOException {
    validateDirectory(channel);
    GuardedChannel guarded = new GuardedChannel(channel);
    try {
      return openZipWithCharsets(guarded, true);
    } catch (IOException first) {
      if (!allowFallback || !(channel instanceof FileChannel)) throw first;
      try {
        return openZipWithCharsets(guarded, false);
      } catch (IOException second) {
        throw first;
      }
    }
  }

  /** 내려받은 ZIP 파일이 실제로 열리는 정상 아카이브인지 끝 목차·항목까지 빠르게 검증한다. */
  static void verifyZipFile(File file) throws IOException {
    if (file == null || !file.isFile() || file.length() < 22)
      throw new IOException("ZIP 파일이 비어 있거나 손상되었습니다.");
    try (FileInputStream fis = new FileInputStream(file);
        FileChannel ch = fis.getChannel();
        ZipFile zf = zipFile(ch, true)) {
      if (!zf.getEntries().hasMoreElements()) throw new IOException("ZIP 안에 항목이 없습니다.");
    }
  }

  static long dataOffset(SeekableByteChannel channel, ZipArchiveEntry e) throws IOException {
    long header = e.getLocalHeaderOffset();
    ByteBuffer local = readRange(channel, header, 30);
    if (local.getInt(0) != 0x04034b50) throw new IOException("묶음 ZIP 항목 헤더 오류");
    return header + 30 + (local.getShort(26) & 65535) + (local.getShort(28) & 65535);
  }

  /** 안쪽 권 ZIP을 연다. 무압축이면 바깥 파일에서 바로 읽고, 압축돼 있으면 임시 파일로 푼다. */
  static SeekableByteChannel inner(Context ctx, ZipFile outer, SeekableByteChannel channel,
      String entry, File[] spooled) throws IOException {
    ZipArchiveEntry e = outer.getEntry(entry);
    if (e == null) throw new FileNotFoundException("묶음 ZIP 안에서 " + entry + " 파일을 찾을 수 없습니다.");
    if (!outer.canReadEntryData(e)) throw new IOException("암호화 또는 지원하지 않는 ZIP 압축 방식입니다.");
    if (e.getMethod() == ZipArchiveEntry.STORED && e.getSize() > 0)
      return new Slice(channel, dataOffset(channel, e), e.getSize());
    synchronized (Archive.class) {
      clearSpools(ctx);
      long budget = 512L << 20;
      for (File active : activeSpools) budget -= active.length();
      if (e.getSize() > budget) throw new IOException("임시 저장 공간 한도 512MB를 초과했습니다.");
      File temp = File.createTempFile("pages-", ".zip", ctx.getCacheDir());
      activeSpools.add(temp);
      spooled[0] = temp;
    }
    try (InputStream in = outer.getInputStream(e);
        OutputStream out = new FileOutputStream(spooled[0])) {
      byte[] buf = new byte[65536];
      long left = 512L << 20;
      int n;
      while ((n = in.read(buf)) != -1) {
        if ((left -= n) < 0) throw new IOException("임시 저장 공간 한도 512MB를 초과했습니다.");
        out.write(buf, 0, n);
      }
    }
    return new FileInputStream(spooled[0]).getChannel();
  }

  private static final java.util.regex.Pattern VOLUME_MARK =
      java.util.regex.Pattern.compile("(?iu)(?:\\d{1,4}\\s*[권巻]|vol(?:ume)?\\.?\\s*\\d|제\\s*\\d|第\\s*\\d)");

  /**
   * 이미지가 권별 폴더(블리치 1권/, 블리치 2권/ …)에 나뉘어 있으면 폴더마다 한 권으로 본다. 반환값은 폴더 경로(끝이 /)와
   * 이미지 용량 합계를 담은 항목 목록이고, 권 폴더 구조가 아니면 null.
   */
  static List<ZipArchiveEntry> volumeFolders(List<ZipArchiveEntry> images) {
    if (images.size() < 2) return null;
    String common = null;
    for (ZipArchiveEntry e : images) {
      String n = e.getName(), dir = n.substring(0, n.lastIndexOf('/') + 1);
      if (common == null) common = dir;
      else
        while (!dir.startsWith(common))
          common = common.substring(0, common.lastIndexOf('/', common.length() - 2) + 1);
    }
    Map<String, long[]> groups = new TreeMap<>(Order::natural);
    for (ZipArchiveEntry e : images) {
      String rest = e.getName().substring(common.length());
      int slash = rest.indexOf('/');
      if (slash < 0) continue; // 공통 폴더 바로 아래 이미지(전체 표지 등)는 권에 넣지 않는다.
      long[] g = groups.computeIfAbsent(rest.substring(0, slash), k -> new long[2]);
      g[0]++;
      g[1] += Math.max(0, e.getSize());
    }
    if (groups.size() < 2) return null;
    int marked = 0, numbered = 0;
    for (String name : groups.keySet()) {
      if (VOLUME_MARK.matcher(name).find()) marked++;
      if (Order.volume(name + ".zip").number >= 0) numbered++;
    }
    // 권 표기가 있는 폴더가 절반 이상이거나, 숫자 폴더가 5개 이상이고 평균 100쪽 이상(화가 아닌 권 크기)일 때만 나눈다.
    boolean volumes =
        marked * 2 >= groups.size()
            || (numbered * 2 >= groups.size()
                && groups.size() >= 5
                && images.size() / groups.size() >= 100);
    if (!volumes) return null;
    List<ZipArchiveEntry> list = new ArrayList<>();
    for (Map.Entry<String, long[]> g : groups.entrySet()) {
      ZipArchiveEntry e = new ZipArchiveEntry(common + g.getKey() + "/");
      e.setSize(g.getValue()[1]);
      list.add(e);
    }
    return list;
  }

  ZipFile outer;
  File innerSpool;
  ComicInfo comicInfo;

  /** ZIP 내부 ComicInfo.xml에서 추출한 작품 메타데이터 (Bomulseom ComicInfoParser 규칙). */
  static final class ComicInfo {
    final String series, title, number;

    ComicInfo(String series, String title, String number) {
      this.series = series == null ? "" : series.trim();
      this.title = title == null ? "" : title.trim();
      this.number = number == null ? "" : number.trim();
    }

    boolean hasData() {
      return !series.isEmpty() || !title.isEmpty() || !number.isEmpty();
    }
  }

  static ComicInfo parseComicInfo(InputStream in) {
    try {
      org.xmlpull.v1.XmlPullParser parser = android.util.Xml.newPullParser();
      parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
      parser.setInput(in, "UTF-8");
      String series = "", title = "", number = "", volume = "";
      String tag = null;
      int event = parser.getEventType();
      while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
        if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
          tag = parser.getName();
        } else if (event == org.xmlpull.v1.XmlPullParser.TEXT && tag != null) {
          String text = parser.getText();
          if (text != null) {
            text = text.trim();
            if (!text.isEmpty()) {
              if ("Series".equalsIgnoreCase(tag) && series.isEmpty()) series = text;
              else if ("Title".equalsIgnoreCase(tag) && title.isEmpty()) title = text;
              else if ("Number".equalsIgnoreCase(tag) && number.isEmpty()) number = text;
              else if ("Volume".equalsIgnoreCase(tag) && volume.isEmpty()) volume = text;
            }
          }
        } else if (event == org.xmlpull.v1.XmlPullParser.END_TAG) {
          tag = null;
        }
        event = parser.next();
      }
      String num = !number.isEmpty() ? number : volume;
      ComicInfo info = new ComicInfo(series, title, num);
      return info.hasData() ? info : null;
    } catch (Exception ignored) {
      return null;
    }
  }

  private static boolean isComicInfoName(String entryName) {
    if (entryName == null) return false;
    String p = entryName.replace('\\', '/');
    String base = p.substring(p.lastIndexOf('/') + 1);
    return "comicinfo.xml".equalsIgnoreCase(base);
  }

  Archive(Context ctx, String address, CIFSContext server) throws Exception {
    this(ctx, address, server, "", -1L);
  }

  Archive(Context ctx, String address, CIFSContext server, String httpAuth) throws Exception {
    this(ctx, address, server, httpAuth, -1L);
  }

  Archive(Context ctx, String address, CIFSContext server, String httpAuth, long knownSize)
      throws Exception {
    this(ctx, address, server, httpAuth, knownSize, false);
  }

  /** 표지·쪽수 색인용: 원격 WebDAV 파일은 디스크 .part/.map 없이 메모리 QuickChannel로 연다. */
  static Archive openQuick(Context ctx, String address, String httpAuth, long knownSize)
      throws Exception {
    return new Archive(ctx, address, null, httpAuth, knownSize, true);
  }

  Archive(
      Context ctx,
      String address,
      CIFSContext server,
      String httpAuth,
      long knownSize,
      boolean quickScan)
      throws Exception {
    SeekableByteChannel channel;
    File temp = null;
    int split = address.indexOf(NESTED);
    String entry = split < 0 ? null : address.substring(split + 1);
    if (split >= 0) address = address.substring(0, split);
    boolean isLocalChannel = false;
    if (address.startsWith("smb://")) channel = new RemoteChannel(new SmbFile(address, server));
    else if (WebDav.isUrl(address)) {
      if (quickScan) {
        WebDav.QuickChannel q =
            new WebDav.QuickChannel(address, httpAuth, split < 0 ? knownSize : -1L);
        quick = q;
        channel = q;
      } else {
        WebDav.Channel web = new WebDav.Channel(ctx, address, httpAuth, split < 0 ? knownSize : -1L);
        remote = web.cache;
        channel = web;
      }
    }
    else {
      Uri uri = Uri.parse(address);
      ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r");
      if (pfd == null) throw new IOException("파일 접근 권한을 확인하세요.");
      FileChannel local = new ParcelFileDescriptor.AutoCloseInputStream(pfd).getChannel();
      try {
        local.position(0);
        if (local.size() == 0) throw new IOException();
        channel = local;
        isLocalChannel = true;
      } catch (IOException noSeek) {
        local.close();
        temp = spool(ctx, uri);
        try {
          channel = new FileInputStream(temp).getChannel();
          isLocalChannel = true;
        } catch (IOException e) {
          release(temp);
          throw e;
        }
      }
    }
    spool = temp;
    File[] spooled = new File[1];
    ZipFile container = null;
    try {
      // 항목 경로가 /로 끝나면 바깥 ZIP 안의 권 폴더, 아니면 안쪽 권 ZIP이다.
      boolean folder = entry != null && entry.endsWith("/");
      if (entry != null && !folder) {
        container = zipFile(channel, isLocalChannel);
        channel = inner(ctx, container, channel, entry, spooled);
      }
      zip = zipFile(channel, isLocalChannel || spooled[0] != null);
      List<ZipArchiveEntry> volumes = new ArrayList<>();
      ZipArchiveEntry comicInfoEntry = null;
      long imageBytes = 0, volumeBytes = 0;
      Enumeration<ZipArchiveEntry> all = zip.getEntries();
      while (all.hasMoreElements()) {
        ZipArchiveEntry e = all.nextElement();
        if (e.isDirectory()) continue;
        if (folder && !e.getName().startsWith(entry)) continue;
        if (comicInfoEntry == null
            && isComicInfoName(e.getName())
            && e.getSize() > 0
            && e.getSize() <= (1L << 20)) {
          comicInfoEntry = e;
        }
        if (Order.image(e.getName())) {
          pages.add(e);
          imageBytes += Math.max(0, e.getSize());
        } else if (entry == null && volumeFile(e.getName()) && Order.image(e.getName() + ".jpg")) {
          volumes.add(e);
          volumeBytes += Math.max(0, e.getSize());
        }
        if (pages.size() > 50000) throw new IOException("이미지가 너무 많습니다.");
      }
      // 권 ZIP이 내용 대부분이면 표지 이미지가 함께 있어도 묶음으로 본다.
      if (!volumes.isEmpty() && (pages.size() < 5 || volumeBytes >= imageBytes)) {
        volumes.sort((a, b) -> Order.natural(a.getName(), b.getName()));
        throw new Bundle(volumes);
      }
      if (entry == null) {
        List<ZipArchiveEntry> folders = volumeFolders(pages);
        if (folders != null) throw new Bundle(folders);
      }
      pages.sort((a, b) -> Order.natural(a.getName(), b.getName()));
      if (pages.isEmpty()) throw new IOException("지원하는 이미지(JPEG, PNG, WebP, GIF)가 없습니다.");
      if (comicInfoEntry != null && zip.canReadEntryData(comicInfoEntry)) {
        if (quick != null && outer == null) {
          long s = comicInfoEntry.getLocalHeaderOffset();
          long len = 30L + comicInfoEntry.getRawName().length + 512L + Math.max(0L, comicInfoEntry.getCompressedSize());
          try {
            quick.prefetchRange(s, s + len);
          } catch (IOException ignored) {
          }
        }
        try (InputStream in = limited(comicInfoEntry)) {
          comicInfo = parseComicInfo(in);
        } catch (Exception ignored) {
        }
      }
      int cover = 0;
      for (int i = 1; i < pages.size(); i++)
        if (Order.coverRank(name(i)) < Order.coverRank(name(cover))) cover = i;
      if (cover != 0 && Order.coverRank(name(cover)) <= 1) pages.add(0, pages.remove(cover));
      outer = container;
      innerSpool = spooled[0];
    } catch (Exception e) {
      try {
        if (zip != null) zip.close();
        if (container != null) container.close();
        channel.close();
      } finally {
        release(temp);
        release(spooled[0]);
      }
      throw e;
    }
  }

  static ByteBuffer readRange(SeekableByteChannel channel, long offset, int length)
      throws IOException {
    if (offset < 0) throw new IOException("ZIP 디렉터리 위치 오류");
    ByteBuffer data = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
    channel.position(offset);
    while (data.hasRemaining())
      if (channel.read(data) <= 0) throw new EOFException("ZIP 디렉터리가 잘렸습니다.");
    data.flip();
    return data;
  }

  static void validateDirectory(SeekableByteChannel channel) throws IOException {
    long length = channel.size();
    int tailSize = (int) Math.min(length, 65557);
    ByteBuffer tail = readRange(channel, length - tailSize, tailSize);
    int end = tailSize - 22;
    while (end >= 0
        && (tail.getInt(end) != 0x06054b50
            || end + 22 + (tail.getShort(end + 20) & 65535) != tailSize)) end--;
    if (end < 0) throw new IOException("ZIP 끝 정보를 찾을 수 없습니다. 파일이 손상되었는지 확인하세요.");
    if (tail.getShort(end + 4) != 0 || tail.getShort(end + 6) != 0)
      throw new IOException("분할 압축 ZIP은 지원하지 않습니다.");
    long entries = tail.getShort(end + 10) & 65535, bytes = tail.getInt(end + 12) & 0xffffffffL;
    long endOffset = length - tailSize + end;
    if (endOffset >= 20) {
      ByteBuffer loc = readRange(channel, endOffset - 20, 20);
      if (loc.getInt(0) == 0x07064b50) {
        ByteBuffer header = readRange(channel, loc.getLong(8), 56);
        if (header.getInt(0) != 0x06064b50) throw new IOException("ZIP64 헤더 오류");
        entries = header.getLong(32);
        bytes = header.getLong(40);
      }
    }
    if (entries < 0 || entries > 100000 || bytes < 0 || bytes > (48L << 20) || bytes > length)
      throw new IOException("ZIP 디렉터리 크기나 항목 수가 허용 범위를 벗어났습니다.");
    channel.position(0);
  }

  String name(int i) {
    return pages.get(i).getName();
  }

  private PageMeta recordMeta(int i, ZipArchiveEntry entry, int width, int height, String mime) {
    PageMeta meta =
        new PageMeta(
            baseName(entry.getName()),
            formatLabel(mime, entry.getName()),
            Math.max(0L, entry.getSize()),
            Math.max(0, width),
            Math.max(0, height));
    if (meta.hasDimensions()) pageMeta.put(i, meta);
    return meta;
  }

  /** UI 스레드에서 즉시 읽을 수 있는 페이지 메타(원본 해상도 미확인 시 파일명·용량만 반환). */
  PageMeta cachedMeta(int i) {
    if (i < 0 || i >= pages.size()) return new PageMeta("", "", 0L, 0, 0);
    PageMeta cached = pageMeta.get(i);
    if (cached != null) return cached;
    ZipArchiveEntry entry = pages.get(i);
    return new PageMeta(
        baseName(entry.getName()),
        formatLabel(null, entry.getName()),
        Math.max(0L, entry.getSize()),
        0,
        0);
  }

  /** 백그라운드 스레드에서 원본 이미지 해상도와 MIME만 헤더로 읽어 캐시한다. */
  PageMeta probeMeta(int i) throws IOException {
    if (i < 0 || i >= pages.size()) return new PageMeta("", "", 0L, 0, 0);
    PageMeta cached = pageMeta.get(i);
    if (cached != null && cached.hasDimensions()) return cached;
    ZipArchiveEntry entry = pages.get(i);
    if (entry.getSize() < 1 || entry.getSize() > MAX_PAGE || !zip.canReadEntryData(entry))
      return cachedMeta(i);
    BitmapFactory.Options options = new BitmapFactory.Options();
    options.inJustDecodeBounds = true;
    try (InputStream input = limited(entry)) {
      BitmapFactory.decodeStream(input, null, options);
    }
    return recordMeta(i, entry, options.outWidth, options.outHeight, options.outMimeType);
  }

  boolean landscape(int page) throws IOException {
    PageMeta cached = pageMeta.get(page);
    if (cached != null && cached.hasDimensions()) return cached.width > cached.height;
    ZipArchiveEntry entry = pages.get(page);
    if (entry.getSize() < 1 || entry.getSize() > MAX_PAGE || !zip.canReadEntryData(entry))
      return false;
    BitmapFactory.Options options = new BitmapFactory.Options();
    options.inJustDecodeBounds = true;
    try (InputStream input = new BufferedInputStream(limited(entry), 16384)) {
      BitmapFactory.decodeStream(input, null, options);
    }
    if (options.outWidth > 0 && options.outHeight > 0)
      recordMeta(page, entry, options.outWidth, options.outHeight, options.outMimeType);
    return options.outWidth > options.outHeight && options.outHeight > 0;
  }

  String fingerprint() throws Exception {
    java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
    for (ZipArchiveEntry e : pages) {
      digest.update(e.getName().getBytes("UTF-8"));
      digest.update((byte) 0);
      digest.update(ByteBuffer.allocate(16).putLong(e.getCrc()).putLong(e.getSize()).array());
    }
    return android.util.Base64.encodeToString(digest.digest(), 2);
  }

  /** PC 원격 책: 이 페이지부터 읽는 순서대로 몇 장을 미리 받게 한다(ZIP 안 저장 순서와 무관). */
  void prefetch(int from, int count) {
    if (remote == null || outer != null) return;
    List<long[]> ranges = new ArrayList<>(count);
    for (int k = Math.max(0, from); k < Math.min(pages.size(), from + count); k++) {
      ZipArchiveEntry e = pages.get(k);
      long start = e.getLocalHeaderOffset();
      ranges.add(new long[] {start, start + 30 + e.getRawName().length + 512 + e.getCompressedSize()});
    }
    remote.prefetch(ranges);
  }

  Bitmap decode(int i, int width, int height) throws IOException {
    return decode(i, width, height, true);
  }

  /** 표지 스캔용: 다음 8페이지를 미리 받지 않고 해당 표지 1장 범위만 정확히 1회 읽어 디코딩한다. */
  Bitmap decodeCover(int i, int width, int height) throws IOException {
    ZipArchiveEntry e = pages.get(i);
    if (quick != null && outer == null) {
      long start = e.getLocalHeaderOffset();
      long end = start + 30L + e.getRawName().length + 512L + Math.max(0L, e.getCompressedSize());
      quick.prefetchRange(start, end);
    }
    if (!zip.canReadEntryData(e)) throw new IOException("암호화 또는 지원하지 않는 ZIP 압축 방식입니다.");
    long sz = e.getSize();
    if (sz < 1 || sz > MAX_PAGE) throw new IOException("이미지 파일 크기를 읽을 수 없습니다.");
    // 16MB 이하 표지는 메모리에 1회만 읽어 중복 압축 해제를 없앤다.
    if (sz <= (16L << 20)) {
      if (quick == null) prefetch(i, 1);
      byte[] raw = readEntryBytes(e, (int) sz);
      BitmapFactory.Options o = new BitmapFactory.Options();
      o.inJustDecodeBounds = true;
      BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
      if (o.outWidth < 1 || o.outHeight < 1) throw new IOException("손상되었거나 지원하지 않는 이미지입니다.");
      recordMeta(i, e, o.outWidth, o.outHeight, o.outMimeType);
      o.inSampleSize = computeSampleSize(o.outWidth, o.outHeight, width, height);
      o.inJustDecodeBounds = false;
      Bitmap b = BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
      if (b == null) throw new IOException("이미지를 열 수 없습니다.");
      return b;
    }
    return decode(i, width, height, false);
  }

  private byte[] readEntryBytes(ZipArchiveEntry e, int expectedSize) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(4096, expectedSize));
    byte[] buf = new byte[32768];
    try (InputStream in = limited(e)) {
      int n;
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  private static int computeSampleSize(int outWidth, int outHeight, int width, int height) {
    int sample = 1;
    long maxPixels = Math.min(8000000L, Runtime.getRuntime().maxMemory() / 96);
    while ((outWidth / (long) sample) * (outHeight / (long) sample) > maxPixels
        || Math.max(outWidth, outHeight) / sample > 8192
        || (outWidth / sample > width * 2 && outHeight / sample > height * 2)) sample *= 2;
    return sample;
  }

  private Bitmap decode(int i, int width, int height, boolean aheadPages) throws IOException {
    prefetch(i, aheadPages ? 8 : 1);
    ZipArchiveEntry e = pages.get(i);
    if (!zip.canReadEntryData(e)) throw new IOException("암호화 또는 지원하지 않는 ZIP 압축 방식입니다.");
    if (e.getSize() < 1 || e.getSize() > MAX_PAGE) throw new IOException("이미지 파일 크기를 읽을 수 없습니다.");
    BitmapFactory.Options o = new BitmapFactory.Options();
    PageMeta known = pageMeta.get(i);
    int outW, outH;
    if (known != null && known.hasDimensions()) {
      outW = known.width;
      outH = known.height;
    } else {
      o.inJustDecodeBounds = true;
      try (InputStream in = new BufferedInputStream(limited(e), 16384)) {
        BitmapFactory.decodeStream(in, null, o);
      }
      if (o.outWidth < 1 || o.outHeight < 1) throw new IOException("손상되었거나 지원하지 않는 이미지입니다.");
      recordMeta(i, e, o.outWidth, o.outHeight, o.outMimeType);
      outW = o.outWidth;
      outH = o.outHeight;
    }
    o.inSampleSize = computeSampleSize(outW, outH, width, height);
    o.inJustDecodeBounds = false;
    try (InputStream in = new BufferedInputStream(limited(e), 32768)) {
      Bitmap b = BitmapFactory.decodeStream(in, null, o);
      if (b == null) throw new IOException("이미지를 열 수 없습니다.");
      return b;
    }
  }

  InputStream limited(ZipArchiveEntry e) throws IOException {
    InputStream raw;
    synchronized (zipLock) {
      raw = zip.getInputStream(e);
    }
    return new FilterInputStream(raw) {
      long remaining = e.getSize();

      public int read(byte[] b, int off, int len) throws IOException {
        if (remaining <= 0) return -1;
        int n = super.read(b, off, (int) Math.min(remaining, len));
        if (n > 0) remaining -= n;
        return n;
      }

      public int read() throws IOException {
        if (remaining <= 0) return -1;
        int n = super.read();
        if (n >= 0) remaining--;
        return n;
      }

      public long skip(long n) throws IOException {
        long k = super.skip(Math.min(remaining, n));
        remaining -= k;
        return k;
      }
    };
  }

  public void close() throws IOException {
    try {
      zip.close();
      if (outer != null) outer.close();
    } finally {
      release(spool);
      release(innerSpool);
    }
  }
}
