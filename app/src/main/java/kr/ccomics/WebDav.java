package kr.ccomics;

import android.content.Context;
import android.util.Xml;
import java.io.*;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

/** 원격 폴더(WebDAV over HTTPS — PC 서버·PikPak 등) 목록 읽기와 부분 읽기. */
final class WebDav {
  static final String PIKPAK_DEFAULT_URL = "https://dav.pikpak.ai/";
  static final String PREF_PC_LAN_DIRECT = "pcLanDirectEnabled";
  static final String PREF_PC_FAST_INDEX = "pcFastIndexEnabled";
  static final String PREF_QR_PAIRING = "qrPairingEnabled";

  static final OkHttpClient CLIENT;
  static final OkHttpClient LAN_PROBE_CLIENT;

  private static final java.util.concurrent.atomic.AtomicLong PIKPAK_COOLDOWN_UNTIL =
      new java.util.concurrent.atomic.AtomicLong();

  private static final long LAN_PROBE_TTL_MS = 30_000L;
  private static final ConcurrentHashMap<String, String> LAN_ROOTS = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, LanProbeEntry> LAN_PROBES =
      new ConcurrentHashMap<>();
  static volatile boolean lanDirectEnabled = false;

  private static final class LanProbeEntry {
    final boolean reachable;
    final long checkedAt;

    LanProbeEntry(boolean reachable, long checkedAt) {
      this.reachable = reachable;
      this.checkedAt = checkedAt;
    }
  }

  static {
    Dispatcher d = new Dispatcher();
    d.setMaxRequests(64);
    d.setMaxRequestsPerHost(24);
    CLIENT =
        new OkHttpClient.Builder()
            .dispatcher(d)
            .connectionPool(new ConnectionPool(24, 45, TimeUnit.SECONDS))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build();
    LAN_PROBE_CLIENT =
        new OkHttpClient.Builder()
            .connectTimeout(800, TimeUnit.MILLISECONDS)
            .readTimeout(800, TimeUnit.MILLISECONDS)
            .writeTimeout(800, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build();
  }

  static boolean isLanDirectEnabled(Context ctx) {
    return ctx != null && ctx.getSharedPreferences("options", 0).getBoolean(PREF_PC_LAN_DIRECT, false);
  }

  static boolean isFastIndexEnabled(Context ctx) {
    return ctx != null && ctx.getSharedPreferences("options", 0).getBoolean(PREF_PC_FAST_INDEX, false);
  }

  static boolean isQrPairingEnabled(Context ctx) {
    return ctx != null && ctx.getSharedPreferences("options", 0).getBoolean(PREF_QR_PAIRING, false);
  }

  /** LAN 직결 URL은 사설 네트워크(RFC1918·Tailscale 100.x·localhost·.local)만 허용한다. */
  static boolean isPrivateLanUrl(String url) {
    if (url == null || url.isEmpty()) return false;
    HttpUrl u = HttpUrl.parse(url.trim());
    if (u == null) return false;
    if (!"http".equals(u.scheme()) && !"https".equals(u.scheme())) return false;
    String h = u.host().toLowerCase(Locale.ROOT);
    if ("localhost".equals(h)
        || "127.0.0.1".equals(h)
        || "::1".equals(h)
        || "[::1]".equals(h)
        || h.endsWith(".local")) return true;
    String[] parts = h.split("\\.");
    if (parts.length == 4) {
      try {
        int a = Integer.parseInt(parts[0]);
        int b = Integer.parseInt(parts[1]);
        int c = Integer.parseInt(parts[2]);
        int d = Integer.parseInt(parts[3]);
        if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255)
          return false;
        if (a == 10) return true;
        if (a == 192 && b == 168) return true;
        if (a == 172 && b >= 16 && b <= 31) return true;
        if (a == 100 && b >= 64 && b <= 127) return true; // Tailscale direct peer
      } catch (NumberFormatException ignored) {
      }
    }
    return false;
  }

  static void registerLanRoot(String remoteRootUrl, String lanRootUrl) {
    if (remoteRootUrl == null || remoteRootUrl.isEmpty()) return;
    String key = remoteRootUrl.endsWith("/") ? remoteRootUrl : remoteRootUrl + "/";
    if (lanRootUrl == null || lanRootUrl.trim().isEmpty()) {
      LAN_ROOTS.remove(key);
      return;
    }
    String clean = lanRootUrl.trim();
    if (!isPrivateLanUrl(clean)) return;
    if (!clean.endsWith("/")) clean += "/";
    LAN_ROOTS.put(key, clean);
    LAN_PROBES.remove(clean);
  }

  static void clearLanRoots() {
    LAN_ROOTS.clear();
    LAN_PROBES.clear();
  }

  static void invalidateLanReachability() {
    LAN_PROBES.clear();
  }

  static void syncLanSettings(Context ctx, Library db) {
    if (ctx == null) return;
    android.content.SharedPreferences p = ctx.getSharedPreferences("options", 0);
    lanDirectEnabled = p.getBoolean(PREF_PC_LAN_DIRECT, false);
    LAN_ROOTS.clear();
    if (db != null) {
      for (Library.Source s : db.remoteSources()) {
        String lan = p.getString("sourceLanUrl-" + s.id, "");
        if (lan != null && !lan.isEmpty()) registerLanRoot(s.url, lan);
      }
    }
    LAN_PROBES.clear();
  }

  /**
   * LAN 직결 모드가 켜져 있고 해당 PC 서버의 LAN 주소가 450ms 안에 응답하면
   * 전송 경로만 LAN 주소로 치환한다(DB 키·보관 파일명은 항상 원본 HTTPS 주소 유지).
   */
  static String resolveTransportUrl(String canonicalUrl, String auth) {
    if (!lanDirectEnabled || canonicalUrl == null || LAN_ROOTS.isEmpty() || isPikPak(canonicalUrl)) {
      return canonicalUrl;
    }
    String matchedRemote = null;
    String matchedLan = null;
    for (Map.Entry<String, String> e : LAN_ROOTS.entrySet()) {
      if (canonicalUrl.startsWith(e.getKey())) {
        if (matchedRemote == null || e.getKey().length() > matchedRemote.length()) {
          matchedRemote = e.getKey();
          matchedLan = e.getValue();
        }
      }
    }
    if (matchedRemote == null || matchedLan == null) return canonicalUrl;
    long now = System.currentTimeMillis();
    LanProbeEntry cached = LAN_PROBES.get(matchedLan);
    boolean reachable;
    if (cached != null && now - cached.checkedAt < LAN_PROBE_TTL_MS) {
      reachable = cached.reachable;
    } else {
      reachable = probeLanRoot(matchedLan, auth);
      LAN_PROBES.put(matchedLan, new LanProbeEntry(reachable, System.currentTimeMillis()));
    }
    if (!reachable) return canonicalUrl;
    return matchedLan + canonicalUrl.substring(matchedRemote.length());
  }

  private static boolean probeLanRoot(String lanRoot, String auth) {
    try {
      Request.Builder rb = new Request.Builder().url(lanRoot).head();
      if (auth != null && !auth.isEmpty()) rb.header("Authorization", auth);
      try (Response res = LAN_PROBE_CLIENT.newCall(rb.build()).execute()) {
        int code = res.code();
        return code == 200 || code == 204 || code == 207 || code == 301 || code == 302 || code == 405;
      }
    } catch (Exception ignored) {
      return false;
    }
  }

  static final class FastIndexItem {
    final String relPath;
    final String cover;
    final long size;
    final long mtime;

    FastIndexItem(String relPath, long size, long mtime, String cover) {
      this.relPath = relPath;
      this.size = size;
      this.mtime = mtime;
      this.cover = cover == null ? "" : cover;
    }
  }

  static final class FastIndexResult {
    final boolean notModified;
    final String etag;
    final List<FastIndexItem> items;

    FastIndexResult(boolean notModified, String etag, List<FastIndexItem> items) {
      this.notModified = notModified;
      this.etag = etag == null ? "" : etag;
      this.items = items;
    }
  }

  /**
   * PC 서버 2.0의 단일 경량 JSON 인덱스(.ccomics/index.json)를 ETag 조건부 요청으로 조회한다.
   * 서버가 인덱스를 아직 제공하지 않으면(404 등) null을 반환해 기존 PROPFIND로 자동 폴백한다.
   */
  static FastIndexResult fetchFastIndex(String rootUrl, String auth, String prevEtag)
      throws IOException {
    if (!isUrl(rootUrl) || isPikPak(rootUrl)) return null;
    String base = rootUrl.endsWith("/") ? rootUrl : rootUrl + "/";
    String canonicalIndex = base + ".ccomics/index.json";
    String wireUrl = resolveTransportUrl(canonicalIndex, auth);
    Request.Builder rb = new Request.Builder().url(wireUrl).get();
    if (auth != null && !auth.isEmpty()) rb.header("Authorization", auth);
    if (prevEtag != null && !prevEtag.isEmpty()) rb.header("If-None-Match", prevEtag);
    try (Response res = call(rb.build())) {
      if (res.code() == 304) return new FastIndexResult(true, prevEtag, Collections.emptyList());
      if (res.code() == 401 || res.code() == 403) throw fail(res.code(), canonicalIndex);
      if (res.code() != 200) return null;
      ResponseBody body = res.body();
      if (body == null) return null;
      String raw = body.string();
      String etag = res.header("ETag", "");
      JSONObject obj = new JSONObject(raw);
      JSONArray arr = obj.optJSONArray("files");
      if (arr == null) return null;
      List<FastIndexItem> items = new ArrayList<>(arr.length());
      for (int i = 0; i < arr.length(); i++) {
        JSONObject it = arr.optJSONObject(i);
        if (it == null) continue;
        String path = it.optString("path", "").trim();
        if (path.isEmpty()) continue;
        items.add(
            new FastIndexItem(
                path, it.optLong("size", 0L), it.optLong("mtime", 0L), it.optString("cover", "")));
      }
      return new FastIndexResult(false, etag, items);
    } catch (IOException e) {
      if (!wireUrl.equals(canonicalIndex)) {
        invalidateLanReachability();
        return fetchFastIndexDirect(canonicalIndex, auth, prevEtag);
      }
      throw e;
    } catch (Exception ignored) {
      return null;
    }
  }

  private static FastIndexResult fetchFastIndexDirect(
      String canonicalIndex, String auth, String prevEtag) throws IOException {
    Request.Builder rb = new Request.Builder().url(canonicalIndex).get();
    if (auth != null && !auth.isEmpty()) rb.header("Authorization", auth);
    if (prevEtag != null && !prevEtag.isEmpty()) rb.header("If-None-Match", prevEtag);
    try (Response res = call(rb.build())) {
      if (res.code() == 304) return new FastIndexResult(true, prevEtag, Collections.emptyList());
      if (res.code() == 401 || res.code() == 403) throw fail(res.code(), canonicalIndex);
      if (res.code() != 200) return null;
      ResponseBody body = res.body();
      if (body == null) return null;
      JSONObject obj = new JSONObject(body.string());
      JSONArray arr = obj.optJSONArray("files");
      if (arr == null) return null;
      List<FastIndexItem> items = new ArrayList<>(arr.length());
      for (int i = 0; i < arr.length(); i++) {
        JSONObject it = arr.optJSONObject(i);
        if (it == null) continue;
        String path = it.optString("path", "").trim();
        if (path.isEmpty()) continue;
        items.add(
            new FastIndexItem(
                path, it.optLong("size", 0L), it.optLong("mtime", 0L), it.optString("cover", "")));
      }
      return new FastIndexResult(false, res.header("ETag", ""), items);
    } catch (IOException e) {
      throw e;
    } catch (Exception ignored) {
      return null;
    }
  }

  /** PC 서버가 사전 생성해 둔 경량 표지 썸네일(.ccomics/covers/<name>)을 1회 GET으로 내려받는다. */
  static byte[] fetchPrebuiltCover(String rootUrl, String auth, String coverName) {
    if (!isUrl(rootUrl) || coverName == null || coverName.isEmpty() || coverName.contains("/") || coverName.contains("..")) {
      return null;
    }
    String base = rootUrl.endsWith("/") ? rootUrl : rootUrl + "/";
    String canonical = base + ".ccomics/covers/" + coverName;
    String wire = resolveTransportUrl(canonical, auth);
    Request.Builder rb = new Request.Builder().url(wire).get();
    if (auth != null && !auth.isEmpty()) rb.header("Authorization", auth);
    try (Response res = call(rb.build())) {
      if (res.code() != 200 || res.body() == null) return null;
      byte[] bytes = res.body().bytes();
      return bytes.length > 64 && bytes.length <= (2 << 20) ? bytes : null;
    } catch (Exception ignored) {
      return null;
    }
  }

  /** 상대 경로(예: "만화/원피스 1권.zip")를 원본 rootUrl 기준 정상 인코딩된 URL로 합친다. */
  static String buildChildUrl(String rootUrl, String relPath) {
    HttpUrl base = HttpUrl.parse(rootUrl.endsWith("/") ? rootUrl : rootUrl + "/");
    if (base == null) return rootUrl + relPath;
    HttpUrl.Builder b = base.newBuilder();
    for (String seg : relPath.replace('\\', '/').split("/")) {
      if (!seg.isEmpty()) b.addPathSegment(seg);
    }
    return b.build().toString();
  }

  static void waitPikPakCooldownIfNeeded(String url) throws InterruptedIOException {
    if (!isPikPak(url)) return;
    long until = PIKPAK_COOLDOWN_UNTIL.get();
    long left = until - System.currentTimeMillis();
    if (left <= 0L) return;
    try {
      Thread.sleep(Math.min(left, 6000L));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException();
    }
  }

  static void notePikPakRateLimit(String url, long delayMs) {
    if (!isPikPak(url) || delayMs <= 0L) return;
    long until = System.currentTimeMillis() + Math.min(delayMs, 6000L);
    PIKPAK_COOLDOWN_UNTIL.accumulateAndGet(until, Math::max);
  }

  /** WebDAV 302 리디렉션으로 얻은 CDN 직링크 캐시(같은 파일 재접속 시 게이트웨이 왕복 생략). */
  static final class DirectTarget {
    final String directUrl;
    final boolean needsAuth;
    final String etag;
    final String lastMod;
    final long size;
    final long expiresAt;

    DirectTarget(
        String directUrl, boolean needsAuth, String etag, String lastMod, long size, long ttlMs) {
      this.directUrl = directUrl;
      this.needsAuth = needsAuth;
      this.etag = etag == null ? "" : etag;
      this.lastMod = lastMod == null ? "" : lastMod;
      this.size = size;
      this.expiresAt = System.currentTimeMillis() + ttlMs;
    }

    boolean alive() {
      return System.currentTimeMillis() < expiresAt;
    }
  }

  private static final long DIRECT_TTL_MS = 8L * 60L * 1000L;
  private static final ConcurrentHashMap<String, DirectTarget> DIRECT_CACHE =
      new ConcurrentHashMap<>();

  static void rememberDirect(
      String origUrl, String directUrl, boolean needsAuth, String etag, String lastMod, long size) {
    if (origUrl == null || directUrl == null || origUrl.isEmpty() || directUrl.isEmpty()) return;
    if (DIRECT_CACHE.size() > 256) {
      long now = System.currentTimeMillis();
      DIRECT_CACHE.entrySet().removeIf(e -> e.getValue().expiresAt <= now);
      if (DIRECT_CACHE.size() > 256) DIRECT_CACHE.clear();
    }
    DIRECT_CACHE.put(
        origUrl, new DirectTarget(directUrl, needsAuth, etag, lastMod, size, DIRECT_TTL_MS));
  }

  static DirectTarget cachedDirect(String origUrl) {
    if (origUrl == null || origUrl.isEmpty()) return null;
    DirectTarget t = DIRECT_CACHE.get(origUrl);
    if (t == null) return null;
    if (!t.alive()) {
      DIRECT_CACHE.remove(origUrl, t);
      return null;
    }
    return t;
  }

  static void forgetDirect(String origUrl) {
    if (origUrl != null && !origUrl.isEmpty()) DIRECT_CACHE.remove(origUrl);
  }

  static boolean sameHostUrl(String a, String b) {
    HttpUrl ua = HttpUrl.parse(a), ub = HttpUrl.parse(b);
    return ua != null
        && ub != null
        && ua.host().equalsIgnoreCase(ub.host())
        && ua.port() == ub.port()
        && ua.scheme().equalsIgnoreCase(ub.scheme());
  }

  static long parseContentRangeTotal(String cr) {
    if (cr == null) return -1;
    int slash = cr.lastIndexOf('/');
    if (slash < 0) return -1;
    try {
      long v = Long.parseLong(cr.substring(slash + 1).trim());
      return v > 0 ? v : -1;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /** Content-Range: bytes start-end/total 에서 {start, end, total} 을 파싱한다. 형식이 다르면 null. */
  static long[] parseContentRange(String cr) {
    if (cr == null) return null;
    String s = cr.trim();
    if (!s.regionMatches(true, 0, "bytes ", 0, 6)) return null;
    int dash = s.indexOf('-', 6);
    int slash = s.indexOf('/', Math.max(6, dash + 1));
    if (dash < 7 || slash < dash + 2) return null;
    try {
      long start = Long.parseLong(s.substring(6, dash).trim());
      long end = Long.parseLong(s.substring(dash + 1, slash).trim());
      String totStr = s.substring(slash + 1).trim();
      long total = "*".equals(totStr) ? -1L : Long.parseLong(totStr);
      if (start < 0 || end < start) return null;
      return new long[] {start, end, total};
    } catch (NumberFormatException e) {
      return null;
    }
  }

  static boolean isUrl(String url) {
    return url != null && (url.startsWith("https://") || url.startsWith("http://"));
  }

  static boolean isPikPak(String url) {
    if (!isUrl(url)) return false;
    HttpUrl u = HttpUrl.parse(url);
    if (u == null) return false;
    String h = u.host().toLowerCase(Locale.ROOT);
    return h.equals("dav.pikpak.ai")
        || h.endsWith(".pikpak.ai")
        || h.equals("dav.mypikpak.com")
        || h.endsWith(".mypikpak.com")
        || h.equals("dav.pikpakdrive.com")
        || h.endsWith(".pikpakdrive.com");
  }

  /** 원격 폴더 주소를 사용자에게 읽기 쉬운 이름으로 요약한다. */
  static String displayName(String url) {
    if (!isUrl(url)) return url == null ? "" : url;
    HttpUrl u = HttpUrl.parse(url);
    if (u == null) return url;
    List<String> segs = new ArrayList<>();
    for (String s : u.pathSegments()) if (!s.isEmpty()) segs.add(s);
    if (isPikPak(url)) {
      if (segs.isEmpty()) return "PikPak · 최상위";
      return "PikPak · /" + String.join("/", segs);
    }
    String path = segs.isEmpty() ? "" : "/" + String.join("/", segs);
    return "PC 원격 · " + u.host() + path;
  }

  /** 주소 입력을 https://…/ 형식으로 정규화한다. 스킴이 없으면 https://를 붙인다. */
  static HttpUrl parseEndpoint(String raw) {
    if (raw == null) return null;
    String s = raw.trim();
    if (s.isEmpty()) return null;
    if (!s.contains("://")) s = "https://" + s;
    HttpUrl u = HttpUrl.parse(s);
    if (u == null || !u.isHttps()) return null;
    return u;
  }

  static String auth(String user, String pass) {
    return user == null || user.isEmpty() ? "" : Credentials.basic(user, pass == null ? "" : pass, StandardCharsets.UTF_8);
  }

  static final class Entry {
    String url, name;
    boolean dir;
    long size, modified;
  }

  private static final MediaType XML = MediaType.get("application/xml; charset=utf-8");
  private static final String PROPFIND =
      "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:propfind xmlns:D=\"DAV:\"><D:prop>"
          + "<D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:displayname/></D:prop></D:propfind>";

  /** 폴더 바로 아래 항목을 돌려준다(폴더 자신은 뺀다). 429·5xx·일시 끊김은 짧게 재시도한다. */
  static List<Entry> list(String dirUrl, String auth) throws IOException {
    String canonicalDir = dirUrl.endsWith("/") ? dirUrl : dirUrl + "/";
    HttpUrl canonicalBase = HttpUrl.get(canonicalDir);
    String wireDir = resolveTransportUrl(canonicalDir, auth);
    boolean usedLan = !wireDir.equals(canonicalDir);
    HttpUrl wireBase = HttpUrl.get(wireDir);
    IOException last = null;
    for (int attempt = 0; attempt < 4; attempt++) {
      Request.Builder req =
          new Request.Builder()
              .url(wireBase)
              .header("Depth", "1")
              .method("PROPFIND", RequestBody.create(PROPFIND, XML));
      if (!auth.isEmpty()) req.header("Authorization", auth);
      try (Response res = call(req.build())) {
        if ((res.code() == 429 || res.code() >= 500) && attempt < 3) {
          last = fail(res.code(), dirUrl);
          sleepRetry(res, attempt);
          continue;
        }
        if (res.code() != 207 && res.code() != 200) throw fail(res.code(), dirUrl);
        ResponseBody body = res.body();
        if (body == null) throw new IOException(targetName(dirUrl) + "가 빈 응답을 보냈습니다.");
        List<Entry> parsed = parse(wireBase, body.byteStream());
        if (usedLan) {
          for (Entry e : parsed) {
            if (e.url != null && e.url.startsWith(wireDir)) {
              e.url = canonicalDir + e.url.substring(wireDir.length());
            }
          }
        }
        return parsed;
      } catch (FileNotFoundException e) {
        throw e;
      } catch (InterruptedIOException e) {
        if (usedLan) {
          invalidateLanReachability();
          usedLan = false;
          wireDir = canonicalDir;
          wireBase = canonicalBase;
          continue;
        }
        if (e instanceof SocketTimeoutException && attempt < 3) {
          last = e;
          sleepRetry(null, attempt);
          continue;
        }
        throw e;
      } catch (IOException e) {
        if (usedLan) {
          invalidateLanReachability();
          usedLan = false;
          wireDir = canonicalDir;
          wireBase = canonicalBase;
          continue;
        }
        if (attempt >= 3 || (e.getMessage() != null && e.getMessage().contains("비밀번호"))) throw e;
        last = e;
        sleepRetry(null, attempt);
      }
    }
    throw last != null ? last : fail(429, dirUrl);
  }

  static long retryDelayMs(Response res, int attempt) {
    if (res != null) {
      String ra = res.header("Retry-After");
      if (ra != null) {
        try {
          long sec = Long.parseLong(ra.trim());
          if (sec > 0) return Math.min(8000L, sec * 1000L);
        } catch (NumberFormatException ignored) {
        }
      }
    }
    return Math.min(6000L, 1200L * (attempt + 1));
  }

  private static void sleepRetry(Response res, int attempt) throws InterruptedIOException {
    try {
      Thread.sleep(retryDelayMs(res, attempt));
    } catch (InterruptedException e) {
      throw new InterruptedIOException();
    }
  }

  static List<Entry> parse(HttpUrl base, InputStream in) throws IOException {
    List<Entry> out = new ArrayList<>();
    try {
      XmlPullParser p = Xml.newPullParser();
      p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
      p.setInput(in, "UTF-8");
      Entry cur = null;
      String displayName = null;
      StringBuilder text = null;
      for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
        if (ev == XmlPullParser.START_TAG) {
          String n = p.getName();
          if ("response".equals(n)) {
            cur = new Entry();
            displayName = null;
          } else if ("collection".equals(n) && cur != null) cur.dir = true;
          text = new StringBuilder();
        } else if (ev == XmlPullParser.TEXT) {
          if (text != null) text.append(p.getText());
        } else if (ev == XmlPullParser.END_TAG && cur != null) {
          String n = p.getName();
          String v = text == null ? "" : text.toString().trim();
          if ("href".equals(n)) {
            HttpUrl u = base.resolve(v);
            if (u != null) {
              // TLS 종단 프록시가 href에 http://를 돌려줘도 원래 HTTPS 같은 호스트면 https로 맞춘다.
              if (base.isHttps()
                  && !u.isHttps()
                  && u.host().equalsIgnoreCase(base.host())) {
                HttpUrl.Builder b = u.newBuilder().scheme("https");
                if (u.port() == 80) b.port(443);
                u = b.build();
              }
              cur.url = u.toString();
            }
          } else if ("getcontentlength".equals(n)) {
            try {
              cur.size = Long.parseLong(v);
            } catch (NumberFormatException ignored) {
            }
          } else if ("getlastmodified".equals(n)) {
            cur.modified = httpDate(v);
          } else if ("displayname".equals(n)) {
            if (!v.isEmpty()) displayName = v;
          } else if ("response".equals(n)) {
            if (cur.url != null && !same(cur.url, base.toString())) {
              HttpUrl u = HttpUrl.get(cur.url);
              List<String> seg = u.pathSegments();
              String name = "";
              for (int i = seg.size() - 1; i >= 0 && name.isEmpty(); i--) name = seg.get(i);
              if (name.isEmpty() && displayName != null) name = displayName;
              cur.name = name;
              if (!name.isEmpty() && !name.startsWith(".")) out.add(cur);
            }
            cur = null;
            displayName = null;
          }
          text = null;
        }
      }
    } catch (org.xmlpull.v1.XmlPullParserException e) {
      throw new IOException(targetName(base.toString()) + " 목록 형식을 읽지 못했습니다.");
    }
    return out;
  }

  private static boolean same(String a, String b) {
    HttpUrl ua = HttpUrl.parse(a), ub = HttpUrl.parse(b);
    if (ua != null && ub != null) {
      if (!ua.host().equalsIgnoreCase(ub.host()) || ua.port() != ub.port()) return false;
      return normalizedSegments(ua).equals(normalizedSegments(ub));
    }
    return a.replaceAll("/+$", "").equals(b.replaceAll("/+$", ""));
  }

  private static List<String> normalizedSegments(HttpUrl u) {
    List<String> raw = u.pathSegments();
    int end = raw.size();
    while (end > 0 && raw.get(end - 1).isEmpty()) end--;
    return raw.subList(0, end);
  }

  private static long httpDate(String v) {
    if (v == null || v.isEmpty()) return 0;
    try {
      return ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME)
          .toInstant()
          .toEpochMilli();
    } catch (Exception ignored) {
    }
    try {
      return OffsetDateTime.parse(v, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
          .toInstant()
          .toEpochMilli();
    } catch (Exception ignored) {
    }
    try {
      return Instant.parse(v).toEpochMilli();
    } catch (Exception ignored) {
      return 0;
    }
  }

  private static String targetName(String url) {
    return isPikPak(url) ? "PikPak 서버" : "PC 서버";
  }

  static Response call(Request req) throws IOException {
    return call(CLIENT, req);
  }

  static Response call(OkHttpClient client, Request req) throws IOException {
    String url = req.url().toString();
    waitPikPakCooldownIfNeeded(url);
    try {
      Response res = client.newCall(req).execute();
      if (res.code() == 429) notePikPakRateLimit(url, retryDelayMs(res, 0));
      return res;
    } catch (UnknownHostException | ConnectException | SocketTimeoutException e) {
      if (isPikPak(url))
        throw new IOException("PikPak 서버에 연결할 수 없습니다. 인터넷 연결과 서버 주소를 확인하세요.");
      throw new IOException("PC에 연결할 수 없습니다. PC 전원과 Ccomics PC 서버 실행을 확인하세요.");
    }
  }

  static IOException fail(int code) {
    return fail(code, "");
  }

  static IOException fail(int code, String url) {
    boolean pikpak = isPikPak(url);
    if (code == 401 || code == 403) {
      if (pikpak)
        return new IOException(
            "PikPak WebDAV 인증에 실패했습니다. 프리미엄 상태와 WebDAV 아이디·비밀번호를 확인하세요.");
      return new IOException("PC 서버 계정 또는 비밀번호가 맞지 않습니다.");
    }
    if (code == 404) {
      if (pikpak) return new FileNotFoundException("PikPak 폴더에서 파일 또는 경로를 찾을 수 없습니다.");
      return new FileNotFoundException("PC 폴더에서 파일을 찾을 수 없습니다.");
    }
    if (code == 429) {
      if (pikpak) return new IOException("PikPak 요청이 잠시 제한되었습니다(429). 잠시 뒤 다시 시도하세요.");
      return new IOException("서버 요청이 잠시 제한되었습니다(429). 잠시 뒤 다시 시도하세요.");
    }
    if (code == 502 || code == 503 || code == 504) {
      if (pikpak) return new IOException("PikPak 서버가 일시적으로 응답하지 않습니다(" + code + "). 잠시 뒤 다시 시도하세요.");
      return new IOException("PC에 연결할 수 없습니다. PC 전원과 Ccomics PC 서버 실행을 확인하세요.");
    }
    return new IOException(targetName(url) + " 응답 오류 (" + code + ")");
  }

  /**
   * 원격 ZIP 한 파일의 휴대폰 쪽 보관본. 읽기 화면에서 열면 읽는 위치부터 한 번의 긴 요청으로 뒤쪽을 계속
   * 받아 두고(streamAhead), 받은 조각은 캐시 파일에 남겨 다시 열 때 바로 읽는다. 같은 파일은 하나를 함께 쓴다.
   */
  static final class Cache implements Runnable {
    static final int CHUNK = 64 << 10, LOOK = 8;
    static final long BUDGET = 1536L << 20;
    static final Map<String, Cache> OPEN = new HashMap<>();
    private static final ConcurrentHashMap<String, Object> KEY_LOCKS = new ConcurrentHashMap<>();
    private static volatile long lastPruneAt;

    static String keyFor(String url) {
      return Integer.toHexString(url.hashCode()) + "-" + Integer.toHexString(url.length());
    }

    static Object keyLock(String key) {
      return KEY_LOCKS.computeIfAbsent(key, k -> new Object());
    }

    final String url, auth, key, stamp;
    volatile String directUrl;
    volatile boolean directNeedsAuth;
    final File data, map;
    final long length;
    final int chunks;
    int refs;
    BitSet have = new BitSet();
    final RandomAccessFile raf;
    Thread worker;
    Call call;
    volatile boolean closed, stream;
    int want = -1;
    IOException error;

    static File dir(android.content.Context ctx) {
      File d = new File(ctx.getCacheDir(), "remote");
      d.mkdirs();
      return d;
    }

    static Cache open(android.content.Context ctx, String url, String auth) throws IOException {
      return open(ctx, url, auth, -1L);
    }

    static Cache open(android.content.Context ctx, String url, String auth, long knownSize)
        throws IOException {
      String key = keyFor(url);
      // 서로 다른 파일의 네트워크 fetchTail은 전역 OPEN 잠금 밖에서 완전 병렬로 실행한다.
      synchronized (keyLock(key)) {
        synchronized (OPEN) {
          Cache c = OPEN.get(key);
          if (c != null) {
            c.refs++;
            return c;
          }
        }
        File d = dir(ctx);
        Cache fresh = new Cache(d, url, auth, key, knownSize);
        synchronized (OPEN) {
          fresh.refs = 1;
          OPEN.put(key, fresh);
        }
        long now = System.currentTimeMillis();
        if (now - lastPruneAt >= 30_000L) {
          lastPruneAt = now;
          synchronized (OPEN) {
            prune(d);
          }
        }
        return fresh;
      }
    }

    /** 같은 이름의 원격 파일이 교체됐을 때 열려 있지 않은 스트리밍 임시 캐시와 직링크 캐시를 비운다. */
    static void invalidate(android.content.Context ctx, String url) {
      if (url == null || url.isEmpty()) return;
      forgetDirect(url);
      if (ctx == null) return;
      String key = keyFor(url);
      synchronized (keyLock(key)) {
        synchronized (OPEN) {
          if (OPEN.containsKey(key)) return;
        }
        File d = dir(ctx);
        new File(d, key + ".part").delete();
        new File(d, key + ".map").delete();
      }
    }

    private static String keyOf(File f) {
      String n = f.getName();
      int dot = n.lastIndexOf('.');
      return dot < 0 ? n : n.substring(0, dot);
    }

    /** 보관본 합계가 한도를 넘으면 오래 안 쓴 것부터 지운다(열려 있는 책은 제외). */
    static void prune(File dir) {
      File[] files = dir.listFiles((d, n) -> n.endsWith(".part"));
      if (files == null) return;
      Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
      long total = 0;
      for (File f : files) {
        total += f.length();
        if (total > BUDGET && !OPEN.containsKey(keyOf(f))) {
          f.delete();
          new File(dir, keyOf(f) + ".map").delete();
        }
      }
    }

    /** 임시 파일 정리: 열려 있지 않은 원격 보관본을 모두 지운다. */
    static void clear(android.content.Context ctx) {
      synchronized (OPEN) {
        File[] files = dir(ctx).listFiles();
        if (files != null) for (File f : files) if (!OPEN.containsKey(keyOf(f))) f.delete();
      }
    }

    private Cache(File dir, String url, String auth, String key, long knownSize) throws IOException {
      this.url = url;
      this.auth = auth;
      this.key = key;
      data = new File(dir, key + ".part");
      map = new File(dir, key + ".map");
      // 끝부분(ZIP 목차)을 먼저 받으며 전체 크기·수정 시각·최종 리디렉션(CDN) 주소를 확인한다.
      TailResult tr = fetchTail(url, auth, knownSize);
      byte[] tail = tr.tail;
      long size = tr.size;
      String mark = tr.mark;
      this.directUrl = tr.directUrl;
      this.directNeedsAuth = tr.directNeedsAuth;
      length = size;
      stamp = mark;
      chunks = (int) ((length + CHUNK - 1) / CHUNK);
      if (data.isFile() && map.isFile()) {
        try (DataInputStream in = new DataInputStream(new FileInputStream(map))) {
          if (stamp.equals(in.readUTF())) {
            byte[] bits = new byte[in.readInt()];
            in.readFully(bits);
            have = BitSet.valueOf(bits);
          }
        } catch (IOException ignored) {
          have = new BitSet();
        }
      }
      if (have.isEmpty()) {
        data.delete();
        map.delete();
      }
      raf = new RandomAccessFile(data, "rw");
      if (raf.length() != length) raf.setLength(length);
      data.setLastModified(System.currentTimeMillis());
      long tailStart = length - tail.length;
      raf.seek(tailStart);
      raf.write(tail);
      int first = (int) (tailStart / CHUNK);
      if ((long) first * CHUNK < tailStart) first++;
      for (int c = first; c < chunks; c++) have.set(c);
    }

    private static final class TailResult {
      final byte[] tail;
      final long size;
      final String mark;
      final String directUrl;
      final boolean directNeedsAuth;

      TailResult(byte[] tail, long size, String mark, String directUrl, boolean directNeedsAuth) {
        this.tail = tail;
        this.size = size;
        this.mark = mark;
        this.directUrl = directUrl;
        this.directNeedsAuth = directNeedsAuth;
      }
    }

    private static boolean sameHost(String a, String b) {
      return sameHostUrl(a, b);
    }

    private static TailResult makeTail(String origUrl, Response res, byte[] tail, long total, String lastMod) {
      String resolved = res.request().url().toString();
      boolean keepAuth = sameHost(origUrl, resolved);
      String lm = lastMod != null && !lastMod.isEmpty() ? lastMod : res.header("Last-Modified", "");
      String etag = res.header("ETag", "");
      rememberDirect(origUrl, resolved, keepAuth, etag, lm, total);
      return new TailResult(tail, total, total + "|" + etag + "|" + lm, resolved, keepAuth);
    }

    private static long parseContentRangeTotal(String cr) {
      return WebDav.parseContentRangeTotal(cr);
    }

    private static TailResult fetchTail(String url, String auth, long knownSize) throws IOException {
      long tailSpan = 4L * CHUNK;
      // 0) PROPFIND 등으로 전체 크기를 이미 알고 있으면 명시적 bytes=start-end 1회 요청으로 끝낸다(bytes=- 미지원 서버도 1-RTT).
      if (knownSize > 0) {
        long tailStart = Math.max(0L, knownSize - tailSpan);
        for (int attempt = 0; attempt < 3; attempt++) {
          Request.Builder req =
              new Request.Builder()
                  .url(url)
                  .header("Range", "bytes=" + tailStart + "-" + (knownSize - 1));
          if (!auth.isEmpty()) req.header("Authorization", auth);
          try (Response res = call(req.build())) {
            if ((res.code() == 429 || res.code() == 503) && attempt < 2) {
              sleepRetry(res, attempt);
              continue;
            }
            if (res.code() == 206) {
              long total = parseContentRangeTotal(res.header("Content-Range", ""));
              if (total == knownSize) {
                ResponseBody body = res.body();
                if (body == null) throw new IOException(targetName(url) + "가 빈 응답을 보냈습니다.");
                return makeTail(url, res, body.bytes(), total, res.header("Last-Modified", ""));
              }
            } else if (res.code() == 200 && tailStart == 0) {
              ResponseBody body = res.body();
              if (body != null && body.contentLength() <= tailSpan) {
                byte[] all = body.bytes();
                return makeTail(url, res, all, all.length, res.header("Last-Modified", ""));
              }
            }
            if (res.code() == 401 || res.code() == 403 || res.code() == 404)
              throw fail(res.code(), url);
            break; // 파일 크기가 바뀌었거나 예외 응답이면 일반 탐색으로 폴백
          }
        }
      }
      // 1) 1회 왕복으로 끝부분을 바로 요청(bytes=-N).
      for (int attempt = 0; attempt < 3; attempt++) {
        Request.Builder req =
            new Request.Builder().url(url).header("Range", "bytes=-" + tailSpan);
        if (!auth.isEmpty()) req.header("Authorization", auth);
        try (Response res = call(req.build())) {
          if ((res.code() == 429 || res.code() == 503) && attempt < 2) {
            sleepRetry(res, attempt);
            continue;
          }
          if (res.code() == 206) {
            long total = parseContentRangeTotal(res.header("Content-Range", ""));
            if (total > 0) {
              ResponseBody body = res.body();
              if (body == null) throw new IOException(targetName(url) + "가 빈 응답을 보냈습니다.");
              return makeTail(url, res, body.bytes(), total, res.header("Last-Modified", ""));
            }
          }
          if (res.code() == 200) {
            long cl = res.body() != null ? res.body().contentLength() : -1;
            if (cl > 0 && cl <= tailSpan) {
              byte[] all = res.body().bytes();
              return makeTail(url, res, all, all.length, res.header("Last-Modified", ""));
            }
          }
          if (res.code() == 401 || res.code() == 403 || res.code() == 404)
            throw fail(res.code(), url);
          break; // 400/416/501/200(대용량) 등은 명시적 Range 폴백으로 처리
        }
      }
      // 2) 폴백: HEAD 또는 bytes=0-0으로 전체 크기를 먼저 확인한 뒤 명시적 bytes=start-end 요청.
      long total = -1;
      String lastMod = "";
      String resolvedUrl = url;
      boolean resolvedNeedsAuth = true;
      Request.Builder headReq = new Request.Builder().url(url).head();
      if (!auth.isEmpty()) headReq.header("Authorization", auth);
      try (Response res = call(headReq.build())) {
        if (res.code() == 401 || res.code() == 403 || res.code() == 404)
          throw fail(res.code(), url);
        if (res.isSuccessful()) {
          String cl = res.header("Content-Length", "");
          try {
            long v = Long.parseLong(cl.trim());
            if (v > 0) total = v;
          } catch (NumberFormatException ignored) {
          }
          lastMod = res.header("Last-Modified", "");
          resolvedUrl = res.request().url().toString();
          resolvedNeedsAuth = sameHost(url, resolvedUrl);
        }
      }
      if (total <= 0) {
        Request.Builder probe = new Request.Builder().url(url).header("Range", "bytes=0-0");
        if (!auth.isEmpty()) probe.header("Authorization", auth);
        try (Response res = call(probe.build())) {
          if (res.code() == 206) {
            total = parseContentRangeTotal(res.header("Content-Range", ""));
            if (lastMod.isEmpty()) lastMod = res.header("Last-Modified", "");
            resolvedUrl = res.request().url().toString();
            resolvedNeedsAuth = sameHost(url, resolvedUrl);
          } else if (res.code() == 200 && res.body() != null && res.body().contentLength() > 0) {
            total = res.body().contentLength();
            if (lastMod.isEmpty()) lastMod = res.header("Last-Modified", "");
            resolvedUrl = res.request().url().toString();
            resolvedNeedsAuth = sameHost(url, resolvedUrl);
          } else {
            throw fail(res.code() == 200 ? 416 : res.code(), url);
          }
        }
      }
      if (total <= 0) throw new IOException(targetName(url) + "가 파일 크기를 알려 주지 않았습니다.");
      long tailStart = Math.max(0L, total - tailSpan);
      for (int attempt = 0; attempt < 3; attempt++) {
        Request.Builder req =
            new Request.Builder()
                .url(resolvedUrl)
                .header("Range", "bytes=" + tailStart + "-" + (total - 1));
        if (resolvedNeedsAuth && !auth.isEmpty()) req.header("Authorization", auth);
        try (Response res = call(req.build())) {
          if ((res.code() == 429 || res.code() == 503) && attempt < 2) {
            sleepRetry(res, attempt);
            continue;
          }
          if (res.code() != 206 && !(res.code() == 200 && tailStart == 0))
            throw fail(res.code() == 200 ? 416 : res.code(), url);
          ResponseBody body = res.body();
          if (body == null) throw new IOException(targetName(url) + "가 빈 응답을 보냈습니다.");
          return makeTail(url, res, body.bytes(), total, lastMod);
        }
      }
      throw fail(429, url);
    }

    long chunkEnd(int c) {
      return Math.min(length, (long) (c + 1) * CHUNK);
    }

    /** 읽기 화면에서 연 책은 읽는 위치부터 끝까지 미리 받는다. 표지 확인 같은 짧은 열기는 필요한 조각만 받는다. */
    synchronized void streamAhead() {
      stream = true;
      if (want < 0) want = 0;
      ensureWorker();
    }

    synchronized void ensureWorker() {
      if (worker == null && !closed && have.cardinality() < chunks) {
        error = null;
        worker = new Thread(this, "ccomics-remote");
        worker.setDaemon(true);
        worker.start();
      }
    }

    synchronized int read(long pos, ByteBuffer dst) throws IOException {
      if (pos >= length) return -1;
      int c = (int) (pos / CHUNK);
      long deadline = System.currentTimeMillis() + 45000;
      while (!have.get(c)) {
        if (closed) throw new ClosedChannelException();
        if (error != null && worker == null) {
          IOException e = error;
          error = null;
          throw e;
        }
        if (want != c) {
          want = c;
          notifyAll();
        }
        ensureWorker();
        long left = deadline - System.currentTimeMillis();
        if (left <= 0)
          throw new IOException(
              (isPikPak(url) ? "PikPak" : "PC") + " 응답이 너무 느립니다. 잠시 뒤 다시 열어 주세요.");
        try {
          wait(Math.min(left, 1000));
        } catch (InterruptedException e) {
          throw new InterruptedIOException();
        }
      }
      want = c;
      int n = (int) Math.min(dst.remaining(), chunkEnd(c) - pos);
      byte[] buf = new byte[n];
      raf.seek(pos);
      raf.readFully(buf);
      dst.put(buf);
      return n;
    }

    /** 읽는 순서대로 곧 볼 페이지들의 조각 범위(Mihon·Komga 클라이언트처럼 페이지 순서로 미리 받기). */
    final List<int[]> ahead = new ArrayList<>();

    synchronized void prefetch(List<long[]> ranges) {
      ahead.clear();
      for (long[] r : ranges) {
        long a = Math.max(0, r[0]), b = Math.min(length, r[1]);
        if (b > a) ahead.add(new int[] {(int) (a / CHUNK), (int) ((b - 1) / CHUNK)});
      }
      notifyAll();
      ensureWorker();
    }

    private int span(int from, int last) {
      int e = from;
      while (e + 1 <= last && e + 1 < chunks && !have.get(e + 1)) e++;
      return e;
    }

    /** 다음에 받을 {첫 조각, 끝 조각, 우선순위}. 0=지금 읽는 곳, 1=곧 볼 페이지, 2=남는 시간에 나머지. */
    private synchronized int[] pick() {
      if (want >= 0 && want < chunks && !have.get(want)) {
        int last = want + LOOK - 1;
        for (int[] r : ahead) if (want >= r[0] && want <= r[1]) last = Math.max(last, r[1]);
        return new int[] {want, span(want, last), 0};
      }
      for (int[] r : ahead) {
        int c = have.nextClearBit(r[0]);
        if (c <= r[1] && c < chunks) return new int[] {c, span(c, r[1]), 1};
      }
      if (stream) {
        int c = have.nextClearBit(Math.max(0, want));
        if (c >= chunks) c = have.nextClearBit(0);
        if (c < chunks) return new int[] {c, span(c, chunks - 1), 2};
      }
      return null;
    }

    public void run() {
      int failures = 0;
      while (true) {
        int start, end, level;
        synchronized (this) {
          int[] p = closed ? null : pick();
          if (p == null) {
            worker = null;
            if (!closed) save();
            notifyAll();
            return;
          }
          start = p[0];
          end = p[1];
          level = p[2];
        }
        String fetchUrl = directUrl != null ? directUrl : url;
        boolean useAuth = directUrl == null || directNeedsAuth;
        Request.Builder req =
            new Request.Builder()
                .url(fetchUrl)
                .header("Range", "bytes=" + (long) start * CHUNK + "-" + (chunkEnd(end) - 1));
        if (useAuth && !auth.isEmpty()) req.header("Authorization", auth);
        try {
          waitPikPakCooldownIfNeeded(url);
        } catch (InterruptedIOException ie) {
          if (closed) continue;
        }
        Call current = CLIENT.newCall(req.build());
        synchronized (this) {
          call = current;
        }
        try (Response res = current.execute()) {
          if (res.code() == 429) notePikPakRateLimit(url, retryDelayMs(res, failures));
          if ((res.code() == 401 || res.code() == 403 || res.code() == 404 || res.code() == 410)
              && directUrl != null
              && !directUrl.equals(url)) {
            // CDN 임시 서명 링크가 만료됐으면 원래 WebDAV 주소로 재발급받는다(무한 루프 방지).
            directUrl = null;
            directNeedsAuth = true;
            forgetDirect(url);
            if (++failures < 4) continue;
            throw fail(res.code(), url);
          }
          if (res.code() != 206) throw fail(res.code() == 200 ? 416 : res.code(), url);
          if (directUrl == null) {
            String resolved = res.request().url().toString();
            directUrl = resolved;
            directNeedsAuth = sameHost(url, resolved);
          }
          ResponseBody body = res.body();
          if (body == null) throw new IOException(targetName(url) + "가 빈 응답을 보냈습니다.");
          InputStream in = body.byteStream();
          byte[] buf = new byte[CHUNK];
          for (int c = start; c <= end; c++) {
            int size = (int) (chunkEnd(c) - (long) c * CHUNK), got = 0;
            while (got < size) {
              int n = in.read(buf, got, size - got);
              if (n < 0) throw new EOFException();
              got += n;
            }
            failures = 0;
            synchronized (this) {
              if (closed) break;
              raf.seek((long) c * CHUNK);
              raf.write(buf, 0, size);
              have.set(c);
              notifyAll();
              // 더 급한 조각(지금 읽는 곳·곧 볼 페이지)이 이 요청 뒤쪽에 없으면 끊고 그쪽부터 받는다.
              int[] p = pick();
              if (p != null && p[2] < level && !(p[0] > c && p[0] <= end)) break;
            }
          }
        } catch (IOException e) {
          if (closed) continue;
          if (failures >= 1 && directUrl != null && !directUrl.equals(url)) {
            directUrl = null;
            directNeedsAuth = true;
            forgetDirect(url);
          }
          boolean authFail = e.getMessage() != null && e.getMessage().contains("비밀번호");
          boolean rateLimited = e.getMessage() != null && e.getMessage().contains("(429)");
          int maxFail = rateLimited ? 6 : 4;
          if (++failures >= maxFail || authFail) {
            synchronized (this) {
              error =
                  e instanceof UnknownHostException
                          || e instanceof ConnectException
                          || e instanceof SocketTimeoutException
                      ? new IOException(
                          isPikPak(url)
                              ? "PikPak 서버에 연결할 수 없습니다. 인터넷 연결과 서버 주소를 확인하세요."
                              : "PC에 연결할 수 없습니다. PC 전원과 Ccomics PC 서버 실행을 확인하세요.")
                      : e;
              worker = null;
              if (!closed) save();
              notifyAll();
              return;
            }
          }
          try {
            Thread.sleep((rateLimited ? 1500L : 700L) * failures);
          } catch (InterruptedException ignored) {
          }
        }
      }
    }

    private synchronized void save() {
      try (DataOutputStream out = new DataOutputStream(new FileOutputStream(map))) {
        out.writeUTF(stamp);
        byte[] bits = have.toByteArray();
        out.writeInt(bits.length);
        out.write(bits);
      } catch (IOException ignored) {
      }
    }

    void release() {
      // 같은 키의 재열기만 직렬화하고, 다른 파일의 open()을 막지 않도록 전역 OPEN 잠금 밖에서 정리한다.
      synchronized (keyLock(key)) {
        synchronized (OPEN) {
          if (--refs > 0) return;
          OPEN.remove(key);
        }
        Call c;
        Thread w;
        synchronized (this) {
          closed = true;
          c = call;
          w = worker;
          notifyAll();
        }
        if (c != null) c.cancel();
        if (w != null && w != Thread.currentThread())
          try {
            w.join(5000);
          } catch (InterruptedException ignored) {
          }
        synchronized (this) {
          save();
          try {
            raf.close();
          } catch (IOException ignored) {
          }
        }
      }
    }
  }

  /**
   * 표지·쪽수 색인 전용 무디스크(메모리) 부분 읽기 채널.
   * 디스크 .part/.map 생성, 전역 잠금, 종료 스레드 없이 끝 64KB(목차)와 정확한 표지 바이트 범위만 읽어 속도를 극대화한다.
   */
  static final class QuickChannel implements SeekableByteChannel {
    // Archive.validateDirectoryInfo가 최대 65,557바이트를 읽으므로 68KB를 한 번에 받아 21B 추가 요청과 과도한 전송을 모두 없앤다.
    private static final int TAIL_SPAN = 68 << 10;
    private static final int READ_WINDOW = 64 << 10;
    private static final long MAX_MEM_BYTES = 24L << 20;

    private static final class Segment {
      final long start;
      final byte[] data;

      Segment(long start, byte[] data) {
        this.start = start;
        this.data = data;
      }

      long end() {
        return start + data.length;
      }
    }

    final String url, auth;
    volatile String directUrl;
    volatile boolean directNeedsAuth;
    final long length;
    private final List<Segment> segments = new ArrayList<>(4);
    private long memBytes;
    private long pos;
    private boolean open = true;

    QuickChannel(String url, String auth, long knownSize) throws IOException {
      this.url = resolveTransportUrl(url, auth);
      this.auth = auth == null ? "" : auth;
      long[] sizeOut = new long[1];
      byte[] tail = fetchInitialTail(knownSize, sizeOut);
      this.length = sizeOut[0];
      addSegment(this.length - tail.length, tail);
    }

    private void addSegment(long start, byte[] data) {
      if (data == null || data.length == 0) return;
      if (memBytes + data.length > MAX_MEM_BYTES && segments.size() > 1) {
        // 끝 목차 세그먼트(index 0)는 유지하고 오래된 중간 세그먼트만 비운다.
        while (memBytes + data.length > MAX_MEM_BYTES && segments.size() > 1) {
          Segment removed = segments.remove(1);
          memBytes -= removed.data.length;
        }
      }
      segments.add(new Segment(start, data));
      memBytes += data.length;
    }

    private byte[] fetchInitialTail(long knownSize, long[] sizeOut) throws IOException {
      long tailSpan = TAIL_SPAN;
      // 0) 직링크 캐시가 살아 있고 크기가 일치하면(중첩 권 등 knownSize<=0 포함) 게이트웨이 302 왕복을 생략한다.
      DirectTarget cached = cachedDirect(url);
      if (cached != null && cached.size > 0 && (knownSize <= 0 || cached.size == knownSize)) {
        long targetSize = cached.size;
        long start = Math.max(0L, targetSize - tailSpan);
        byte[] hit =
            tryFetchExactRange(
                cached.directUrl, cached.needsAuth, start, targetSize - 1, targetSize);
        if (hit != null) {
          this.directUrl = cached.directUrl;
          this.directNeedsAuth = cached.needsAuth;
          sizeOut[0] = targetSize;
          return hit;
        }
        forgetDirect(url);
      }
      // 1) PROPFIND로 크기를 이미 알면 명시적 bytes=start-end 1회 요청으로 끝 128KB만 받는다.
      if (knownSize > 0) {
        long start = Math.max(0L, knownSize - tailSpan);
        long expectedLen = knownSize - start;
        for (int attempt = 0; attempt < 4; attempt++) {
          Request.Builder req =
              new Request.Builder()
                  .url(url)
                  .header("Range", "bytes=" + start + "-" + (knownSize - 1));
          if (!auth.isEmpty()) req.header("Authorization", auth);
          try (Response res = call(req.build())) {
            if ((res.code() == 429 || res.code() >= 500) && attempt < 3) {
              sleepRetry(res, attempt);
              continue;
            }
            if (res.code() == 206) {
              long total = parseContentRangeTotal(res.header("Content-Range", ""));
              if (total == knownSize) {
                ResponseBody body = res.body();
                if (body == null) {
                  if (attempt < 3) {
                    pauseRetry(attempt);
                    continue;
                  }
                  throw new IOException(targetName(url) + "가 빈 응답을 보냈습니다.");
                }
                byte[] bytes = body.bytes();
                if (bytes.length != expectedLen) {
                  if (attempt < 3) {
                    pauseRetry(attempt);
                    continue;
                  }
                  throw new EOFException(targetName(url) + " 응답이 중간에 끊겼습니다.");
                }
                recordResolved(res, total);
                sizeOut[0] = total;
                return bytes;
              }
            } else if (res.code() == 200 && start == 0) {
              ResponseBody body = res.body();
              if (body != null && body.contentLength() <= tailSpan) {
                byte[] all = body.bytes();
                if (all.length > 0) {
                  recordResolved(res, all.length);
                  sizeOut[0] = all.length;
                  return all;
                }
              }
            }
            if (res.code() == 401 || res.code() == 403 || res.code() == 404)
              throw fail(res.code(), url);
            break;
          } catch (FileNotFoundException e) {
            throw e;
          } catch (InterruptedIOException e) {
            if (e instanceof SocketTimeoutException && attempt < 3) {
              pauseRetry(attempt);
              continue;
            }
            throw e;
          } catch (IOException e) {
            if (attempt < 3 && (e.getMessage() == null || !e.getMessage().contains("비밀번호"))) {
              pauseRetry(attempt);
              continue;
            }
            throw e;
          }
        }
      }
      // 2) suffix range bytes=-131072
      for (int attempt = 0; attempt < 4; attempt++) {
        Request.Builder req = new Request.Builder().url(url).header("Range", "bytes=-" + tailSpan);
        if (!auth.isEmpty()) req.header("Authorization", auth);
        try (Response res = call(req.build())) {
          if ((res.code() == 429 || res.code() >= 500) && attempt < 3) {
            sleepRetry(res, attempt);
            continue;
          }
          if (res.code() == 206) {
            long[] cr = parseContentRange(res.header("Content-Range", ""));
            long total = cr != null ? cr[2] : parseContentRangeTotal(res.header("Content-Range", ""));
            if (total > 0) {
              ResponseBody body = res.body();
              if (body == null) {
                if (attempt < 3) {
                  pauseRetry(attempt);
                  continue;
                }
                throw new IOException(targetName(url) + "가 빈 응답을 보냈습니다.");
              }
              byte[] bytes = body.bytes();
              if (bytes.length == 0 || (cr != null && bytes.length != (cr[1] - cr[0] + 1))) {
                if (attempt < 3) {
                  pauseRetry(attempt);
                  continue;
                }
                throw new EOFException(targetName(url) + " 응답이 중간에 끊겼습니다.");
              }
              recordResolved(res, total);
              sizeOut[0] = total;
              return bytes;
            }
          }
          if (res.code() == 200 && res.body() != null) {
            long cl = res.body().contentLength();
            if (cl > 0 && cl <= tailSpan) {
              byte[] all = res.body().bytes();
              if (all.length == cl) {
                recordResolved(res, all.length);
                sizeOut[0] = all.length;
                return all;
              }
            }
          }
          if (res.code() == 401 || res.code() == 403 || res.code() == 404)
            throw fail(res.code(), url);
          break;
        } catch (FileNotFoundException e) {
          throw e;
        } catch (InterruptedIOException e) {
          if (e instanceof SocketTimeoutException && attempt < 3) {
            pauseRetry(attempt);
            continue;
          }
          throw e;
        } catch (IOException e) {
          if (attempt < 3 && (e.getMessage() == null || !e.getMessage().contains("비밀번호"))) {
            pauseRetry(attempt);
            continue;
          }
          throw e;
        }
      }
      // 3) 폴백: HEAD 또는 bytes=0-0으로 전체 크기 확인 후 명시적 끝 범위 요청
      long total = -1;
      String resolvedUrl = url;
      boolean resolvedNeedsAuth = true;
      Request.Builder headReq = new Request.Builder().url(url).head();
      if (!auth.isEmpty()) headReq.header("Authorization", auth);
      try (Response res = call(headReq.build())) {
        if (res.code() == 401 || res.code() == 403 || res.code() == 404)
          throw fail(res.code(), url);
        if (res.isSuccessful()) {
          try {
            long v = Long.parseLong(res.header("Content-Length", "").trim());
            if (v > 0) total = v;
          } catch (NumberFormatException ignored) {
          }
          resolvedUrl = res.request().url().toString();
          resolvedNeedsAuth = sameHostUrl(url, resolvedUrl);
        }
      }
      if (total <= 0) {
        Request.Builder probe = new Request.Builder().url(url).header("Range", "bytes=0-0");
        if (!auth.isEmpty()) probe.header("Authorization", auth);
        try (Response res = call(probe.build())) {
          if (res.code() == 206) {
            total = parseContentRangeTotal(res.header("Content-Range", ""));
            resolvedUrl = res.request().url().toString();
            resolvedNeedsAuth = sameHostUrl(url, resolvedUrl);
          } else if (res.code() == 200 && res.body() != null && res.body().contentLength() > 0) {
            total = res.body().contentLength();
            resolvedUrl = res.request().url().toString();
            resolvedNeedsAuth = sameHostUrl(url, resolvedUrl);
          } else {
            throw fail(res.code() == 200 ? 416 : res.code(), url);
          }
        }
      }
      if (total <= 0) throw new IOException(targetName(url) + "가 파일 크기를 알려 주지 않았습니다.");
      long start = Math.max(0L, total - tailSpan);
      this.directUrl = resolvedUrl;
      this.directNeedsAuth = resolvedNeedsAuth;
      byte[] tail = fetchRangeDirect(start, total - 1);
      sizeOut[0] = total;
      return tail;
    }

    private void recordResolved(Response res, long total) {
      String resolved = res.request().url().toString();
      boolean keepAuth = sameHostUrl(url, resolved);
      this.directUrl = resolved;
      this.directNeedsAuth = keepAuth;
      rememberDirect(
          url,
          resolved,
          keepAuth,
          res.header("ETag", ""),
          res.header("Last-Modified", ""),
          total);
    }

    private byte[] tryFetchExactRange(
        String targetUrl, boolean useAuth, long start, long end, long expectedTotal)
        throws IOException {
      Request.Builder req =
          new Request.Builder().url(targetUrl).header("Range", "bytes=" + start + "-" + end);
      if (useAuth && !auth.isEmpty()) req.header("Authorization", auth);
      try (Response res = call(req.build())) {
        if (res.code() == 206) {
          long[] cr = parseContentRange(res.header("Content-Range", ""));
          if (cr != null && cr[0] == start && (expectedTotal <= 0 || cr[2] == expectedTotal)) {
            ResponseBody body = res.body();
            if (body != null) {
              byte[] data = body.bytes();
              if (data.length == (end - start + 1)) return data;
            }
          }
        } else if (res.code() == 200 && start == 0 && end == expectedTotal - 1) {
          ResponseBody body = res.body();
          if (body != null) {
            byte[] data = body.bytes();
            if (data.length == expectedTotal) return data;
          }
        }
        return null;
      } catch (IOException ignored) {
        return null;
      }
    }

    private byte[] fetchRangeDirect(long start, long end) throws IOException {
      IOException last = null, hard = null;
      for (int attempt = 0; attempt < 5 && hard == null; attempt++) {
        String target = directUrl != null ? directUrl : url;
        boolean useAuth = directUrl == null || directNeedsAuth;
        Request.Builder req =
            new Request.Builder().url(target).header("Range", "bytes=" + start + "-" + end);
        if (useAuth && !auth.isEmpty()) req.header("Authorization", auth);
        try (Response res = call(req.build())) {
          if ((res.code() == 401 || res.code() == 403 || res.code() == 404 || res.code() == 410)
              && directUrl != null
              && !directUrl.equals(url)) {
            directUrl = null;
            directNeedsAuth = true;
            forgetDirect(url);
            continue;
          }
          if ((res.code() == 429 || res.code() >= 500) && attempt < 4) {
            last = fail(res.code(), url);
            sleepRetry(res, attempt);
            continue;
          }
          if (res.code() != 206 && !(res.code() == 200 && start == 0 && end == length - 1)) {
            hard = fail(res.code() == 200 ? 416 : res.code(), url);
            break;
          }
          if (res.code() == 206) {
            // 서버가 요청과 다른 구간을 돌려주면 엉뚱한 위치에 끼워 표지가 깨지므로 다시 받는다.
            long[] cr = parseContentRange(res.header("Content-Range", ""));
            if (cr != null && cr[0] != start) {
              last = new IOException(targetName(url) + "가 요청과 다른 구간을 보냈습니다.");
              directUrl = null;
              directNeedsAuth = true;
              forgetDirect(url);
              pauseRetry(attempt);
              continue;
            }
          }
          ResponseBody body = res.body();
          byte[] data = body == null ? new byte[0] : body.bytes();
          long expectedLen = end - start + 1;
          if (data.length != expectedLen && end >= start) {
            last = new EOFException(targetName(url) + " 응답이 중간에 끊겼습니다.");
            if (attempt >= 1 && directUrl != null && !directUrl.equals(url)) {
              directUrl = null;
              directNeedsAuth = true;
              forgetDirect(url);
            }
            pauseRetry(attempt);
            continue;
          }
          if (directUrl == null) recordResolved(res, length);
          return data;
        } catch (FileNotFoundException | InterruptedIOException e) {
          if (e instanceof java.net.SocketTimeoutException && attempt < 4) {
            last = e;
            pauseRetry(attempt);
            continue;
          }
          throw e;
        } catch (IOException e) {
          // 연결 끊김·응답 도중 끊김·일시 시간 초과는 짧게 쉬고 다시 받는다.
          if (attempt >= 1 && directUrl != null && !directUrl.equals(url)) {
            directUrl = null;
            directNeedsAuth = true;
            forgetDirect(url);
          }
          if (attempt >= 4) throw e;
          last = e;
          pauseRetry(attempt);
        }
      }
      if (hard != null) throw hard;
      throw last != null ? last : fail(429, url);
    }

    private static void pauseRetry(int attempt) throws InterruptedIOException {
      try {
        Thread.sleep(Math.min(4000L, 500L * (attempt + 1)));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException();
      }
    }

    private boolean isCovered(long start, long endExclusive) {
      long cursor = start;
      while (cursor < endExclusive) {
        long advanced = cursor;
        for (int i = 0; i < segments.size(); i++) {
          Segment s = segments.get(i);
          if (cursor >= s.start && cursor < s.end()) {
            if (s.end() > advanced) advanced = s.end();
          }
        }
        if (advanced <= cursor) return false;
        cursor = advanced;
      }
      return true;
    }

    /** 필요한 정확한 바이트 구간(예: 표지 1장)을 단 1회의 Range 요청으로 메모리에 미리 올려둔다. */
    synchronized void prefetchRange(long start, long endExclusive) throws IOException {
      if (!open) throw new ClosedChannelException();
      long a = Math.max(0L, start);
      long b = Math.min(length, endExclusive);
      if (b <= a || isCovered(a, b)) return;
      // 이미 받은 끝부분과 겹치는 부분은 잘라내 중복 전송을 막는다.
      for (int i = 0; i < segments.size(); i++) {
        Segment s = segments.get(i);
        if (a < s.start && b > s.start && b <= s.end()) b = s.start;
        else if (a >= s.start && a < s.end() && b > s.end()) a = s.end();
      }
      if (b <= a || isCovered(a, b)) return;
      byte[] data = fetchRangeDirect(a, b - 1);
      addSegment(a, data);
    }

    private Segment findSegment(long at) {
      for (int i = segments.size() - 1; i >= 0; i--) {
        Segment s = segments.get(i);
        if (at >= s.start && at < s.end()) return s;
      }
      return null;
    }

    public synchronized int read(ByteBuffer dst) throws IOException {
      if (!open) throw new ClosedChannelException();
      if (!dst.hasRemaining()) return 0;
      if (pos >= length) return -1;
      int total = 0;
      while (dst.hasRemaining() && pos < length) {
        Segment s = findSegment(pos);
        if (s == null) {
          long wantEnd = Math.min(length, pos + Math.max(dst.remaining(), READ_WINDOW));
          // 다음 기존 세그먼트 시작을 넘지 않도록 잘라 중복 수신을 방지한다.
          for (int i = 0; i < segments.size(); i++) {
            Segment existing = segments.get(i);
            if (existing.start > pos && existing.start < wantEnd) wantEnd = existing.start;
          }
          byte[] data = fetchRangeDirect(pos, wantEnd - 1);
          if (data.length == 0) break;
          s = new Segment(pos, data);
          addSegment(pos, data);
        }
        int off = (int) (pos - s.start);
        int n = Math.min(dst.remaining(), s.data.length - off);
        dst.put(s.data, off, n);
        pos += n;
        total += n;
      }
      return total == 0 ? -1 : total;
    }

    public int write(ByteBuffer src) {
      throw new NonWritableChannelException();
    }

    public synchronized long position() {
      return pos;
    }

    public synchronized SeekableByteChannel position(long p) {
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

    public synchronized void close() {
      open = false;
      segments.clear();
      memBytes = 0;
    }
  }

  /** 원격 ZIP을 위치만 따로 갖고 Cache에서 읽는다. */
  static final class Channel implements SeekableByteChannel {
    final Cache cache;
    long pos;
    boolean open = true;

    Channel(android.content.Context ctx, String url, String auth) throws IOException {
      this(ctx, url, auth, -1L);
    }

    Channel(android.content.Context ctx, String url, String auth, long knownSize)
        throws IOException {
      cache = Cache.open(ctx, url, auth, knownSize);
    }

    public int read(ByteBuffer dst) throws IOException {
      if (!open) throw new ClosedChannelException();
      if (!dst.hasRemaining()) return 0;
      int total = 0;
      while (dst.hasRemaining()) {
        int n = cache.read(pos, dst);
        if (n < 0) break;
        pos += n;
        total += n;
      }
      return total == 0 ? -1 : total;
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
      return cache.length;
    }

    public SeekableByteChannel truncate(long n) {
      throw new NonWritableChannelException();
    }

    public boolean isOpen() {
      return open;
    }

    public void close() {
      if (!open) return;
      open = false;
      // 받던 요청을 끊고 기다리는 정리는 화면을 멈추지 않도록 따로 한다.
      Thread t = new Thread(cache::release, "ccomics-remote-close");
      t.setDaemon(true);
      t.start();
    }
  }
}
