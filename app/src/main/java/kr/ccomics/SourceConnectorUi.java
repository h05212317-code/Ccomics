package kr.ccomics;

import android.app.AlertDialog;
import android.net.Uri;
import android.view.*;
import android.widget.*;
import java.util.*;

/**
 * PC 서버 QR 페어링(ccomics://pair) · PC LAN 직결 주소 설정 및 연결 코드 파서.
 * Main.java 비대화를 줄이고 네트워크 연결 UI 로직을 분리한다.
 */
final class SourceConnectorUi {
  static final class PairingPayload {
    final String url;
    final String lanUrl;
    final String user;
    final String pass;

    PairingPayload(String url, String lanUrl, String user, String pass) {
      this.url = url == null ? "" : url.trim();
      this.lanUrl = lanUrl == null ? "" : lanUrl.trim();
      this.user = user == null ? "" : user.trim();
      this.pass = pass == null ? "" : pass;
    }
  }

  /**
   * ccomics://pair?url=...&lan=...&user=...&pass=... 또는
   * https://user:pass@host/ccomics/?lan=http://192.168.0.5:17820/ccomics/ 형식을 파싱한다.
   */
  static PairingPayload parsePairingInput(String raw) {
    if (raw == null) return null;
    String s = raw.trim();
    if (s.isEmpty()) return null;
    if (s.toLowerCase(Locale.ROOT).startsWith("ccomics://pair")) {
      return parsePairingUri(Uri.parse(s));
    }
    okhttp3.HttpUrl u = okhttp3.HttpUrl.parse(s);
    if (u == null || !u.isHttps()) return null;
    String lan = u.queryParameter("lan");
    String user = u.username();
    String pass = u.password();
    okhttp3.HttpUrl clean = u.newBuilder().username("").password("").query(null).build();
    String baseUrl = clean.toString();
    if (!baseUrl.endsWith("/")) baseUrl += "/";
    String cleanLan =
        (lan != null && WebDav.isPrivateLanUrl(lan))
            ? (lan.endsWith("/") ? lan : lan + "/")
            : "";
    return new PairingPayload(baseUrl, cleanLan, user, pass);
  }

  static PairingPayload parsePairingUri(Uri uri) {
    if (uri == null || !"ccomics".equalsIgnoreCase(uri.getScheme())) return null;
    if (!"pair".equalsIgnoreCase(uri.getHost())) return null;
    String rawUrl = uri.getQueryParameter("url");
    if (rawUrl == null || rawUrl.trim().isEmpty()) return null;
    okhttp3.HttpUrl parsed = okhttp3.HttpUrl.parse(rawUrl.trim());
    if (parsed == null || !parsed.isHttps()) return null;
    String baseUrl = parsed.newBuilder().username("").password("").query(null).build().toString();
    if (!baseUrl.endsWith("/")) baseUrl += "/";
    String lan = uri.getQueryParameter("lan");
    String cleanLan =
        (lan != null && WebDav.isPrivateLanUrl(lan))
            ? (lan.endsWith("/") ? lan : lan + "/")
            : "";
    String user = uri.getQueryParameter("user");
    String pass = uri.getQueryParameter("pass");
    return new PairingPayload(baseUrl, cleanLan, user, pass);
  }

  static void handlePairingIntentUri(Main host, Uri uri) {
    PairingPayload payload = parsePairingUri(uri);
    if (payload == null) return;
    if (!WebDav.isQrPairingEnabled(host)) {
      host.dialog()
          .setTitle("QR 코드 연결 꺼짐")
          .setMessage(
              "현재 'QR 코드 원클릭 연결 허용' 설정이 꺼져 있습니다.\n설정 → 원격 · 다운로드에서 켠 뒤 QR 코드를 다시 스캔하세요.")
          .setPositiveButton("설정 열기", (d, w) -> host.settings())
          .setNegativeButton("닫기", null)
          .show();
      return;
    }
    StringBuilder msg = new StringBuilder();
    msg.append("아래 PC 원격 폴더를 Ccomics에 연결할까요?\n\n");
    msg.append("• 외부 주소: ").append(payload.url);
    if (!payload.lanUrl.isEmpty()) {
      msg.append("\n• 집 LAN 직결: ").append(payload.lanUrl);
    }
    if (!payload.user.isEmpty()) {
      msg.append("\n• 계정: ").append(payload.user);
    }
    host.dialog()
        .setTitle("QR 코드 PC 서버 연결")
        .setMessage(msg.toString())
        .setPositiveButton(
            "연결",
            (d, w) -> {
              host.toast("PC 서버 연결을 확인하는 중…");
              new Thread(
                  () -> {
                    try {
                      String auth = WebDav.auth(payload.user, payload.pass);
                      if (!payload.lanUrl.isEmpty() && WebDav.lanDirectEnabled) {
                        WebDav.registerLanRoot(payload.url, payload.lanUrl);
                      }
                      WebDav.list(payload.url, auth);
                      long id = host.db.register(payload.url, payload.user, payload.pass);
                      host.db.reconnect(id);
                      if (!payload.lanUrl.isEmpty()) {
                        host.prefs.edit().putString("sourceLanUrl-" + id, payload.lanUrl).apply();
                        WebDav.syncLanSettings(host, host.db);
                      }
                      host.runOnUiThread(
                          () -> {
                            if (host.isDestroyed()) return;
                            host.setSourceMode(id, Main.SOURCE_ON);
                            host.closeSettings();
                            host.toast("PC 원격 폴더를 연결했습니다.");
                            host.scan(Collections.singletonList(id));
                          });
                    } catch (Exception ex) {
                      host.runOnUiThread(
                          () -> {
                            if (!host.isDestroyed())
                              host.alert("QR 연결 실패", Library.reason(ex));
                          });
                    }
                  })
                  .start();
            })
        .setNegativeButton("취소", null)
        .show();
  }

  static void editLanUrlDialog(Main host, Library.Source src) {
    LinearLayout box = host.col();
    host.pad(box, 22, 8);
    TextView note =
        host.label(
            "집 Wi-Fi에 있을 때 외부 중계(Funnel) 대신 사용할 내부 LAN 주소를 입력하세요.\n예: http://192.168.0.10:17820/ccomics/\n(비우면 LAN 직결 해제)",
            12,
            host.muted,
            false);
    note.setPadding(0, 0, 0, host.dp(8));
    box.addView(note);
    EditText lanEdit = new EditText(host);
    lanEdit.setSingleLine();
    lanEdit.setHint("http://192.168.x.x:17820/ccomics/");
    lanEdit.setText(host.prefs.getString("sourceLanUrl-" + src.id, ""));
    box.addView(lanEdit);

    host.dialog()
        .setTitle("집 Wi-Fi LAN 직결 주소")
        .setView(box)
        .setPositiveButton(
            "저장",
            (d, w) -> {
              String raw = lanEdit.getText().toString().trim();
              if (raw.isEmpty()) {
                host.prefs.edit().remove("sourceLanUrl-" + src.id).apply();
                WebDav.syncLanSettings(host, host.db);
                host.refreshSettingsView();
                host.toast("LAN 직결 주소를 해제했습니다.");
                return;
              }
              if (!raw.contains("://")) raw = "http://" + raw;
              if (!raw.endsWith("/")) raw += "/";
              if (!WebDav.isPrivateLanUrl(raw)) {
                host.alert(
                    "주소 확인",
                    "사설 LAN 주소(192.168.x.x, 10.x.x.x, 172.16~31.x.x, 100.x.x.x)만 입력할 수 있습니다.");
                return;
              }
              host.prefs.edit().putString("sourceLanUrl-" + src.id, raw).apply();
              WebDav.syncLanSettings(host, host.db);
              host.refreshSettingsView();
              host.toast("LAN 직결 주소를 저장했습니다.");
            })
        .setNegativeButton("취소", null)
        .show();
  }
}
