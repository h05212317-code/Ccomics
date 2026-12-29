// Ccomics PC 서버 설정 2.0: 폴더 관리, LAN 직결 토글, QR 코드 페어링, 비밀번호 재발급, 인덱스 갱신, Funnel 상태 점검.
// 빌드: pc-server\settings\build.ps1 (Windows에 들어 있는 .NET Framework csc.exe 사용, 추가 설치 없음)
using System;
using System.Collections;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Management;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;

/// <summary>Windows 탐색기와 같은 모양의 폴더 선택 창(IFileOpenDialog, 폴더 모드).</summary>
static class FolderPicker {
  [System.Runtime.InteropServices.ComImport, System.Runtime.InteropServices.Guid("DC1C5A9C-E88A-4dde-A5A1-60F82A20AEF7")]
  class FileOpenDialogCom { }

  [System.Runtime.InteropServices.ComImport, System.Runtime.InteropServices.Guid("42f85136-db7e-439c-85f1-e4075d135fc8"),
   System.Runtime.InteropServices.InterfaceType(System.Runtime.InteropServices.ComInterfaceType.InterfaceIsIUnknown)]
  interface IFileDialog {
    [System.Runtime.InteropServices.PreserveSig] int Show(IntPtr parent);
    void SetFileTypes(uint c, IntPtr f);
    void SetFileTypeIndex(uint i);
    void GetFileTypeIndex(out uint i);
    void Advise(IntPtr e, out uint c);
    void Unadvise(uint c);
    void SetOptions(uint o);
    void GetOptions(out uint o);
    void SetDefaultFolder(IShellItem i);
    void SetFolder(IShellItem i);
    void GetFolder(out IShellItem i);
    void GetCurrentSelection(out IShellItem i);
    void SetFileName([System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.LPWStr)] string n);
    void GetFileName([System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.LPWStr)] out string n);
    void SetTitle([System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.LPWStr)] string t);
    void SetOkButtonLabel([System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.LPWStr)] string t);
    void SetFileNameLabel([System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.LPWStr)] string t);
    void GetResult(out IShellItem i);
  }

  [System.Runtime.InteropServices.ComImport, System.Runtime.InteropServices.Guid("43826D1E-E718-42EE-BC55-A1E261C37BFE"),
   System.Runtime.InteropServices.InterfaceType(System.Runtime.InteropServices.ComInterfaceType.InterfaceIsIUnknown)]
  interface IShellItem {
    void BindToHandler(IntPtr pbc, ref Guid bhid, ref Guid riid, out IntPtr ppv);
    void GetParent(out IShellItem i);
    void GetDisplayName(uint sigdn, [System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.LPWStr)] out string name);
  }

  public static string Pick(IntPtr owner, string title) {
    var dlg = (IFileDialog)new FileOpenDialogCom();
    uint opts;
    dlg.GetOptions(out opts);
    dlg.SetOptions(opts | 0x20 | 0x40 | 0x800);
    dlg.SetTitle(title);
    dlg.SetOkButtonLabel("이 폴더 추가");
    if (dlg.Show(owner) != 0) return null;
    IShellItem item;
    dlg.GetResult(out item);
    string path;
    item.GetDisplayName(0x80058000, out path);
    return path;
  }
}

/// <summary>외부 라이브러리 없는 순수 C# QR 코드 생성기 (ISO/IEC 18004, Error Correction Level L, Version 1~10, Byte Mode).</summary>
static class MiniQr {
  // Version 1..10 EC-L: { totalCodewords, ecCodewordsPerBlock, numBlocks }
  static readonly int[,] Specs = {
    {0, 0, 0},
    {26, 7, 1},     // v1 (21x21, cap 17B)
    {44, 10, 1},    // v2 (25x25, cap 32B)
    {70, 15, 1},    // v3 (29x29, cap 53B)
    {100, 20, 1},   // v4 (33x33, cap 78B)
    {134, 26, 1},   // v5 (37x37, cap 106B)
    {172, 18, 2},   // v6 (41x41, cap 134B)
    {196, 20, 2},   // v7 (45x45, cap 154B)
    {242, 24, 2},   // v8 (49x49, cap 192B)
    {292, 30, 2},   // v9 (53x53, cap 230B)
    {346, 18, 4}    // v10 (57x57, cap 271B)
  };

  static readonly int[][] AlignPos = {
    new int[0], new int[0],
    new[] {6, 18}, new[] {6, 22}, new[] {6, 26}, new[] {6, 30},
    new[] {6, 34}, new[] {6, 22, 38}, new[] {6, 24, 42}, new[] {6, 26, 46}, new[] {6, 28, 50}
  };

  static readonly int[] VersionInfoBits = {
    0, 0, 0, 0, 0, 0, 0, 0x07C94, 0x085BC, 0x09A99, 0x0A4D3
  };

  public static Bitmap Render(string text, int scale, int quiet) {
    bool[,] m = Encode(text);
    int n = m.GetLength(0);
    int sz = (n + quiet * 2) * scale;
    var bmp = new Bitmap(sz, sz);
    using (var g = Graphics.FromImage(bmp)) {
      g.Clear(Color.White);
      for (int y = 0; y < n; y++) {
        for (int x = 0; x < n; x++) {
          if (m[y, x]) g.FillRectangle(Brushes.Black, (x + quiet) * scale, (y + quiet) * scale, scale, scale);
        }
      }
    }
    return bmp;
  }

  public static bool[,] Encode(string text) {
    byte[] raw = Encoding.UTF8.GetBytes(text);
    int ver = -1;
    for (int v = 1; v <= 10; v++) {
      int dataCap = Specs[v, 0] - Specs[v, 1] * Specs[v, 2];
      int headerBits = 4 + (v <= 9 ? 8 : 16);
      if ((headerBits + raw.Length * 8 + 7) / 8 <= dataCap) { ver = v; break; }
    }
    if (ver < 0) throw new InvalidOperationException("QR 코드로 담기에 주소가 너무 깁니다.");

    int totalCw = Specs[ver, 0], ecPerBlock = Specs[ver, 1], numBlocks = Specs[ver, 2];
    int dataCw = totalCw - ecPerBlock * numBlocks;

    var bits = new List<int>(dataCw * 8);
    AppendBits(bits, 0x4, 4); // Byte mode
    AppendBits(bits, raw.Length, ver <= 9 ? 8 : 16);
    foreach (byte b in raw) AppendBits(bits, b, 8);
    int padTerm = Math.Min(4, dataCw * 8 - bits.Count);
    for (int i = 0; i < padTerm; i++) bits.Add(0);
    while (bits.Count % 8 != 0) bits.Add(0);
    byte[] dataBytes = new byte[dataCw];
    for (int i = 0; i < bits.Count / 8; i++) {
      int v = 0;
      for (int b = 0; b < 8; b++) v = (v << 1) | bits[i * 8 + b];
      dataBytes[i] = (byte)v;
    }
    int pos = bits.Count / 8;
    for (int k = 0; pos < dataCw; k++, pos++) dataBytes[pos] = (byte)((k & 1) == 0 ? 0xEC : 0x11);

    // Split into blocks + compute Reed-Solomon EC
    int shortBlockLen = dataCw / numBlocks;
    int numLongBlocks = dataCw % numBlocks;
    int numShortBlocks = numBlocks - numLongBlocks;
    var dataBlocks = new byte[numBlocks][];
    var ecBlocks = new byte[numBlocks][];
    byte[] rsGen = RsGenerator(ecPerBlock);
    int offset = 0;
    for (int b = 0; b < numBlocks; b++) {
      int len = shortBlockLen + (b >= numShortBlocks ? 1 : 0);
      dataBlocks[b] = new byte[len];
      Array.Copy(dataBytes, offset, dataBlocks[b], 0, len);
      offset += len;
      ecBlocks[b] = RsCompute(dataBlocks[b], rsGen);
    }

    var allCw = new List<byte>(totalCw);
    int maxDataLen = shortBlockLen + (numLongBlocks > 0 ? 1 : 0);
    for (int i = 0; i < maxDataLen; i++)
      for (int b = 0; b < numBlocks; b++)
        if (i < dataBlocks[b].Length) allCw.Add(dataBlocks[b][i]);
    for (int i = 0; i < ecPerBlock; i++)
      for (int b = 0; b < numBlocks; b++) allCw.Add(ecBlocks[b][i]);

    int n = ver * 4 + 17;
    bool[,] func = new bool[n, n];
    bool[,] mod = new bool[n, n];
    DrawFunctionPatterns(ver, n, mod, func);
    PlaceData(n, mod, func, allCw);

    // Evaluate all 8 masks and choose lowest penalty
    int bestMask = 0, bestPen = int.MaxValue;
    bool[,] bestMod = null;
    for (int mask = 0; mask < 8; mask++) {
      bool[,] cand = (bool[,])mod.Clone();
      ApplyMask(n, cand, func, mask);
      WriteFormat(n, cand, mask);
      int pen = Penalty(n, cand);
      if (pen < bestPen) { bestPen = pen; bestMask = mask; bestMod = cand; }
    }
    return bestMod;
  }

  static void AppendBits(List<int> bits, int val, int len) {
    for (int i = len - 1; i >= 0; i--) bits.Add((val >> i) & 1);
  }

  static byte GfMul(int x, int y) {
    int z = 0;
    for (int i = 7; i >= 0; i--) {
      z = (z << 1) ^ ((z >> 7) * 0x11D);
      z ^= ((y >> i) & 1) * x;
    }
    return (byte)z;
  }

  static byte[] RsGenerator(int degree) {
    byte[] res = new byte[degree];
    res[degree - 1] = 1;
    int root = 1;
    for (int i = 0; i < degree; i++) {
      for (int j = 0; j < degree; j++) {
        res[j] = GfMul(res[j], root);
        if (j + 1 < degree) res[j] ^= res[j + 1];
      }
      root = GfMul(root, 0x02);
    }
    return res;
  }

  static byte[] RsCompute(byte[] data, byte[] gen) {
    byte[] rem = new byte[gen.Length];
    foreach (byte b in data) {
      byte factor = (byte)(b ^ rem[0]);
      Array.Copy(rem, 1, rem, 0, rem.Length - 1);
      rem[rem.Length - 1] = 0;
      for (int j = 0; j < gen.Length; j++) rem[j] ^= GfMul(gen[j], factor);
    }
    return rem;
  }

  static void SetFunc(bool[,] mod, bool[,] func, int y, int x, bool dark) {
    mod[y, x] = dark;
    func[y, x] = true;
  }

  static void DrawFinder(bool[,] mod, bool[,] func, int n, int cy, int cx) {
    for (int dy = -4; dy <= 4; dy++) {
      for (int dx = -4; dx <= 4; dx++) {
        int y = cy + dy, x = cx + dx;
        if (y < 0 || y >= n || x < 0 || x >= n) continue;
        int d = Math.Max(Math.Abs(dy), Math.Abs(dx));
        SetFunc(mod, func, y, x, d != 2 && d != 4);
      }
    }
  }

  static void DrawFunctionPatterns(int ver, int n, bool[,] mod, bool[,] func) {
    for (int i = 0; i < n; i++) {
      SetFunc(mod, func, 6, i, (i & 1) == 0);
      SetFunc(mod, func, i, 6, (i & 1) == 0);
    }
    DrawFinder(mod, func, n, 3, 3);
    DrawFinder(mod, func, n, 3, n - 4);
    DrawFinder(mod, func, n, n - 4, 3);
    int[] ap = AlignPos[ver];
    for (int i = 0; i < ap.Length; i++) {
      for (int j = 0; j < ap.Length; j++) {
        if ((i == 0 && j == 0) || (i == 0 && j == ap.Length - 1) || (i == ap.Length - 1 && j == 0)) continue;
        int cy = ap[i], cx = ap[j];
        for (int dy = -2; dy <= 2; dy++)
          for (int dx = -2; dx <= 2; dx++)
            SetFunc(mod, func, cy + dy, cx + dx, Math.Max(Math.Abs(dy), Math.Abs(dx)) != 1);
      }
    }
    // Format reserve
    for (int i = 0; i <= 5; i++) { SetFunc(mod, func, 8, i, false); SetFunc(mod, func, i, 8, false); }
    SetFunc(mod, func, 8, 7, false); SetFunc(mod, func, 8, 8, false); SetFunc(mod, func, 7, 8, false);
    for (int i = 0; i < 8; i++) SetFunc(mod, func, 8, n - 1 - i, false);
    for (int i = 0; i < 7; i++) SetFunc(mod, func, n - 1 - i, 8, false);
    SetFunc(mod, func, n - 8, 8, true); // dark module
    if (ver >= 7) {
      int vbits = VersionInfoBits[ver];
      for (int i = 0; i < 18; i++) {
        bool bit = ((vbits >> i) & 1) != 0;
        int a = n - 11 + (i % 3), b = i / 3;
        SetFunc(mod, func, a, b, bit);
        SetFunc(mod, func, b, a, bit);
      }
    }
  }

  static void PlaceData(int n, bool[,] mod, bool[,] func, List<byte> cw) {
    int idx = 0, totalBits = cw.Count * 8;
    for (int right = n - 1; right >= 1; right -= 2) {
      if (right == 6) right = 5;
      for (int vert = 0; vert < n; vert++) {
        bool upward = (((right + 1) & 2) == 0);
        int y = upward ? (n - 1 - vert) : vert;
        for (int j = 0; j < 2; j++) {
          int x = right - j;
          if (!func[y, x]) {
            bool dark = false;
            if (idx < totalBits) dark = ((cw[idx >> 3] >> (7 - (idx & 7))) & 1) != 0;
            mod[y, x] = dark;
            idx++;
          }
        }
      }
    }
  }

  static void ApplyMask(int n, bool[,] mod, bool[,] func, int mask) {
    for (int y = 0; y < n; y++) {
      for (int x = 0; x < n; x++) {
        if (func[y, x]) continue;
        bool inv = false;
        switch (mask) {
          case 0: inv = ((y + x) & 1) == 0; break;
          case 1: inv = (y & 1) == 0; break;
          case 2: inv = (x % 3) == 0; break;
          case 3: inv = ((y + x) % 3) == 0; break;
          case 4: inv = (((y / 2) + (x / 3)) & 1) == 0; break;
          case 5: inv = ((y * x) % 2 + (y * x) % 3) == 0; break;
          case 6: inv = ((((y * x) % 2) + ((y * x) % 3)) & 1) == 0; break;
          case 7: inv = ((((y + x) % 2) + ((y * x) % 3)) & 1) == 0; break;
        }
        if (inv) mod[y, x] = !mod[y, x];
      }
    }
  }

  static void WriteFormat(int n, bool[,] mod, int mask) {
    int data = (1 << 3) | mask; // EC level L = 01
    int rem = data;
    for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >> 9) * 0x537);
    int bits = ((data << 10) | rem) ^ 0x5412;
    for (int i = 0; i <= 5; i++) mod[8, i] = ((bits >> i) & 1) != 0;
    mod[8, 7] = ((bits >> 6) & 1) != 0;
    mod[8, 8] = ((bits >> 7) & 1) != 0;
    mod[7, 8] = ((bits >> 8) & 1) != 0;
    for (int i = 9; i < 15; i++) mod[14 - i, 8] = ((bits >> i) & 1) != 0;
    for (int i = 0; i < 8; i++) mod[n - 1 - i, 8] = ((bits >> i) & 1) != 0;
    for (int i = 8; i < 15; i++) mod[8, n - 15 + i] = ((bits >> i) & 1) != 0;
  }

  static int Penalty(int n, bool[,] m) {
    int p = 0;
    for (int y = 0; y < n; y++) {
      int run = 1;
      for (int x = 1; x < n; x++) {
        if (m[y, x] == m[y, x - 1]) { run++; if (run == 5) p += 3; else if (run > 5) p++; }
        else run = 1;
      }
    }
    for (int x = 0; x < n; x++) {
      int run = 1;
      for (int y = 1; y < n; y++) {
        if (m[y, x] == m[y - 1, x]) { run++; if (run == 5) p += 3; else if (run > 5) p++; }
        else run = 1;
      }
    }
    for (int y = 0; y < n - 1; y++)
      for (int x = 0; x < n - 1; x++)
        if (m[y, x] == m[y, x + 1] && m[y, x] == m[y + 1, x] && m[y, x] == m[y + 1, x + 1]) p += 3;
    return p;
  }
}

static class Program {
  [STAThread]
  static void Main() {
    Application.EnableVisualStyles();
    Application.SetCompatibleTextRenderingDefault(false);
    try {
      Application.Run(new SettingsForm());
    } catch (Exception e) {
      MessageBox.Show(e.Message, "Ccomics PC 서버 설정", MessageBoxButtons.OK, MessageBoxIcon.Error);
    }
  }
}

sealed class SettingsForm : Form {
  const string TaskName = "Ccomics PC 서버";
  readonly string baseDir, script, indexScript, configPath;
  Dictionary<string, object> config;
  readonly ListBox folders = new ListBox();
  readonly Label status = new Label();
  readonly Label netInfo = new Label();
  readonly CheckBox lanCheck = new CheckBox();
  readonly Button save = new Button();
  bool dirty;

  public SettingsForm() {
    baseDir = AppDomain.CurrentDomain.BaseDirectory;
    script = Path.Combine(baseDir, @"pc-server\ccomics-server.ps1");
    indexScript = Path.Combine(baseDir, @"pc-server\build-index.ps1");
    configPath = Path.Combine(baseDir, @"pc-server\data\config.json");
    if (!File.Exists(script)) throw new Exception("이 프로그램은 Ccomics 폴더 안에서 실행해야 합니다.\n찾지 못한 파일: " + script);
    if (!File.Exists(configPath)) throw new Exception("서버 설정 파일이 없습니다: " + configPath);
    config = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(File.ReadAllText(configPath, Encoding.UTF8));

    Text = "Ccomics PC 서버 설정";
    Font = new Font("맑은 고딕", 10f);
    AutoScaleMode = AutoScaleMode.Font;
    ClientSize = new Size(680, 540);
    MinimumSize = new Size(560, 440);
    StartPosition = FormStartPosition.CenterScreen;

    var layout = new TableLayoutPanel { Dock = DockStyle.Fill, Padding = new Padding(14), ColumnCount = 2, RowCount = 7 };
    layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
    layout.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
    layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
    layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
    layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
    layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
    layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
    layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
    layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
    Controls.Add(layout);

    status.AutoSize = true;
    status.Font = new Font(Font, FontStyle.Bold);
    status.Margin = new Padding(0, 0, 0, 4);
    layout.Controls.Add(status, 0, 0);
    layout.SetColumnSpan(status, 2);

    netInfo.AutoSize = true;
    netInfo.ForeColor = Color.DimGray;
    netInfo.Margin = new Padding(0, 0, 0, 10);
    layout.Controls.Add(netInfo, 0, 1);
    layout.SetColumnSpan(netInfo, 2);

    var title = new Label { Text = "휴대폰에서 읽을 PC 폴더 (하위 폴더까지 모두 읽음)", AutoSize = true, Margin = new Padding(0, 0, 0, 4) };
    layout.Controls.Add(title, 0, 2);
    layout.SetColumnSpan(title, 2);

    folders.Dock = DockStyle.Fill;
    folders.IntegralHeight = false;
    foreach (var f in (IEnumerable)config["folders"]) folders.Items.Add(f.ToString());
    layout.Controls.Add(folders, 0, 3);

    var side = new FlowLayoutPanel { FlowDirection = FlowDirection.TopDown, AutoSize = true, Margin = new Padding(10, 0, 0, 0) };
    side.Controls.Add(MakeButton("폴더 추가…", AddFolder));
    side.Controls.Add(MakeButton("선택한 폴더 빼기", RemoveFolder));
    side.Controls.Add(MakeButton("인덱스 지금 갱신", RebuildIndex));
    side.Controls.Add(MakeButton("비밀번호 재발급", RotatePassword));
    layout.Controls.Add(side, 1, 3);

    lanCheck.Text = "집 Wi-Fi LAN 직결 허용 (같은 Wi-Fi에서 초고속 다운로드)";
    lanCheck.AutoSize = true;
    lanCheck.Margin = new Padding(0, 8, 0, 4);
    lanCheck.Checked = GetLanEnabled();
    lanCheck.CheckedChanged += (s, e) => { dirty = true; UpdateSave(); RefreshNetInfo(); };
    layout.Controls.Add(lanCheck, 0, 4);
    layout.SetColumnSpan(lanCheck, 2);

    var note = new Label {
      AutoSize = true,
      MaximumSize = new Size(640, 0),
      ForeColor = Color.DimGray,
      Margin = new Padding(0, 4, 0, 10),
      Text = "폴더나 LAN 설정을 바꾸고 저장하면 서버와 빠른 JSON 인덱스가 함께 갱신됩니다.\n"
           + "보안을 위해 클립보드 복사 대신 [QR 코드로 연결]을 권장합니다 (휴대폰 카메라로 스캔)."
    };
    layout.Controls.Add(note, 0, 5);
    layout.SetColumnSpan(note, 2);

    var bottom = new FlowLayoutPanel { FlowDirection = FlowDirection.LeftToRight, AutoSize = true, Dock = DockStyle.Fill };
    save.Text = "저장하고 서버 다시 시작";
    save.AutoSize = true;
    save.Padding = new Padding(8, 4, 8, 4);
    save.Margin = new Padding(0, 0, 8, 8);
    save.Click += (s, e) => SaveAndRestart();
    bottom.Controls.Add(save);
    bottom.Controls.Add(MakeButton("QR 코드로 연결", ShowQrDialog));
    bottom.Controls.Add(MakeButton("연결 코드 복사", CopyCode));
    bottom.Controls.Add(MakeButton("서버 다시 시작", () => Restart(true)));
    layout.Controls.Add(bottom, 0, 6);
    layout.SetColumnSpan(bottom, 2);

    FormClosing += (s, e) => {
      if (!dirty) return;
      var r = MessageBox.Show("바꾼 설정을 저장할까요?", Text, MessageBoxButtons.YesNoCancel, MessageBoxIcon.Question);
      if (r == DialogResult.Cancel) e.Cancel = true;
      else if (r == DialogResult.Yes) SaveAndRestart();
    };
    Shown += (s, e) => { RefreshStatus(); RefreshNetInfo(); };
    UpdateSave();
  }

  bool GetLanEnabled() {
    object v;
    if (config.TryGetValue("lanEnabled", out v) && v != null) {
      bool b;
      if (bool.TryParse(v.ToString(), out b)) return b;
    }
    return false;
  }

  Button MakeButton(string text, Action click) {
    var b = new Button { Text = text, AutoSize = true, Padding = new Padding(8, 4, 8, 4), Margin = new Padding(0, 0, 8, 8) };
    b.Click += (s, e) => click();
    return b;
  }

  int Port { get { return Convert.ToInt32(config["port"]); } }

  string DetectedLanUrl() {
    try {
      foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces()) {
        if (ni.OperationalStatus != OperationalStatus.Up) continue;
        if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback || ni.NetworkInterfaceType == NetworkInterfaceType.Tunnel) continue;
        string desc = (ni.Description ?? "") + " " + (ni.Name ?? "");
        if (desc.IndexOf("Tailscale", StringComparison.OrdinalIgnoreCase) >= 0) continue;
        if (desc.IndexOf("vEthernet", StringComparison.OrdinalIgnoreCase) >= 0) continue;
        foreach (UnicastIPAddressInformation ua in ni.GetIPProperties().UnicastAddresses) {
          if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
          byte[] b = ua.Address.GetAddressBytes();
          if (b[0] == 192 && b[1] == 168 || b[0] == 10 || (b[0] == 172 && b[1] >= 16 && b[1] <= 31)) {
            return "http://" + ua.Address + ":" + Port + "/ccomics/";
          }
        }
      }
    } catch { }
    return "";
  }

  bool CheckFunnelUp() {
    try {
      var p = Process.Start(new ProcessStartInfo("tailscale", "funnel status") {
        CreateNoWindow = true, UseShellExecute = false, RedirectStandardOutput = true, RedirectStandardError = true
      });
      if (p == null) return false;
      string outText = p.StandardOutput.ReadToEnd();
      p.WaitForExit(2000);
      return outText.IndexOf("/ccomics", StringComparison.OrdinalIgnoreCase) >= 0
          || outText.IndexOf(Port.ToString(), StringComparison.OrdinalIgnoreCase) >= 0;
    } catch { return false; }
  }

  bool ServerUp() {
    try {
      using (var c = new TcpClient()) {
        var r = c.BeginConnect("127.0.0.1", Port, null, null);
        return r.AsyncWaitHandle.WaitOne(800) && c.Connected;
      }
    } catch { return false; }
  }

  void RefreshStatus() {
    bool up = ServerUp();
    bool funnel = CheckFunnelUp();
    if (up && funnel) {
      status.Text = "● 서버 실행 중  ·  외부 접속(Funnel) 정상";
      status.ForeColor = Color.SeaGreen;
    } else if (up) {
      status.Text = "● 로컬 서버 실행 중  ·  외부 Funnel 상태 미확인";
      status.ForeColor = Color.DarkGoldenrod;
    } else {
      status.Text = "● 서버 꺼짐  ·  [서버 다시 시작]을 누르세요";
      status.ForeColor = Color.Firebrick;
    }
  }

  void RefreshNetInfo() {
    string lan = DetectedLanUrl();
    string indexFile = Path.Combine(baseDir, @"pc-server\data\meta\index.json");
    string idxStatus = File.Exists(indexFile)
        ? "인덱스 갱신됨(" + File.GetLastWriteTime(indexFile).ToString("HH:mm") + ")"
        : "인덱스 미생성";
    string lanText = lanCheck.Checked
        ? (string.IsNullOrEmpty(lan) ? "LAN IP 미감지" : "LAN 직결: " + lan)
        : "LAN 직결: 꺼짐";
    netInfo.Text = lanText + "   ·   " + idxStatus;
  }

  void UpdateSave() {
    save.Enabled = dirty;
  }

  void AddFolder() {
    string path = FolderPicker.Pick(Handle, "휴대폰에서 읽을 만화 폴더 고르기");
    if (path == null) return;
    if (!(path.Length == 3 && path[1] == ':' && path[2] == '\\')) path = path.TrimEnd('\\');
    foreach (var item in folders.Items) {
      string have = item.ToString();
      string hCmp = have.TrimEnd('\\');
      string pCmp = path.TrimEnd('\\');
      if (string.Equals(hCmp, pCmp, StringComparison.OrdinalIgnoreCase)) { MessageBox.Show("이미 들어 있는 폴더입니다.", Text); return; }
      if (pCmp.StartsWith(hCmp + "\\", StringComparison.OrdinalIgnoreCase)) { MessageBox.Show("이미 들어 있는 \"" + have + "\" 안의 폴더라 따로 넣지 않아도 됩니다.", Text); return; }
    }
    if (!HasComics(path)
        && MessageBox.Show("이 폴더(하위 폴더 포함)에 만화 파일(ZIP·CBZ·PDF·7Z)이 없습니다.\n" + path + "\n\n그래도 추가할까요?", Text,
               MessageBoxButtons.YesNo, MessageBoxIcon.Warning) != DialogResult.Yes)
      return;
    folders.Items.Add(path);
    dirty = true;
    UpdateSave();
  }

  static bool HasComics(string path) {
    try {
      foreach (var f in Directory.EnumerateFiles(path, "*.*", SearchOption.AllDirectories)) {
        string ext = Path.GetExtension(f).ToLowerInvariant();
        if (ext == ".zip" || ext == ".cbz" || ext == ".pdf" || ext == ".7z" || ext == ".cb7") return true;
      }
    } catch { return true; }
    return false;
  }

  void RemoveFolder() {
    if (folders.SelectedIndex < 0) { MessageBox.Show("뺄 폴더를 목록에서 먼저 고르세요.", Text); return; }
    folders.Items.RemoveAt(folders.SelectedIndex);
    dirty = true;
    UpdateSave();
  }

  void PersistConfig() {
    var list = new List<string>();
    foreach (var item in folders.Items) list.Add(item.ToString());
    config["folders"] = list;
    config["lanEnabled"] = lanCheck.Checked;
    string json = new JavaScriptSerializer().Serialize(config);
    string tmp = configPath + ".tmp";
    File.WriteAllText(tmp, json, new UTF8Encoding(false));
    File.Copy(tmp, configPath, true);
    File.Delete(tmp);
  }

  void SaveAndRestart() {
    PersistConfig();
    dirty = false;
    UpdateSave();
    Restart(false);
  }

  void RotatePassword() {
    if (MessageBox.Show("PC 서버 비밀번호를 새로 발급할까요?\n기존에 연결된 휴대폰 앱에서 QR 코드 또는 계정 수정으로 다시 연결해야 합니다.",
        Text, MessageBoxButtons.YesNo, MessageBoxIcon.Warning) != DialogResult.Yes) return;
    byte[] buf = new byte[24];
    using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(buf);
    config["pass"] = Convert.ToBase64String(buf).Replace('+', 'A').Replace('/', 'B').Replace("=", "");
    PersistConfig();
    dirty = false;
    UpdateSave();
    Restart(false);
  }

  void RebuildIndex() {
    if (!File.Exists(indexScript)) { MessageBox.Show("인덱스 스크립트를 찾지 못했습니다.", Text); return; }
    Cursor = Cursors.WaitCursor;
    try {
      Run("powershell.exe", "-NoProfile -ExecutionPolicy Bypass -File \"" + indexScript + "\"");
      RefreshNetInfo();
      MessageBox.Show("빠른 JSON 인덱스와 표지 캐시를 갱신했습니다.", Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
    } finally {
      Cursor = Cursors.Default;
    }
  }

  void Restart(bool ask) {
    Cursor = Cursors.WaitCursor;
    try {
      Run("schtasks.exe", "/End /TN \"" + TaskName + "\"");
      using (var q = new ManagementObjectSearcher("SELECT ProcessId, CommandLine, Name FROM Win32_Process WHERE Name='powershell.exe' OR Name='rclone.exe'")) {
        foreach (ManagementObject p in q.Get()) {
          string cmd = Convert.ToString(p["CommandLine"]) ?? "";
          string name = Convert.ToString(p["Name"]) ?? "";
          bool ours = cmd.IndexOf("ccomics-server.ps1", StringComparison.OrdinalIgnoreCase) >= 0
                   || (name.Equals("rclone.exe", StringComparison.OrdinalIgnoreCase) && cmd.Contains("ccomicslib:"));
          if (!ours) continue;
          try { Process.GetProcessById(Convert.ToInt32(p["ProcessId"])).Kill(); } catch { }
        }
      }
      Thread.Sleep(800);
      Run("schtasks.exe", "/Run /TN \"" + TaskName + "\"");
      for (int i = 0; i < 30 && !ServerUp(); i++) Thread.Sleep(500);
    } finally {
      Cursor = Cursors.Default;
    }
    RefreshStatus();
    RefreshNetInfo();
    MessageBox.Show(ServerUp()
        ? (ask ? "서버를 다시 시작했습니다." : "저장했고 서버를 다시 시작했습니다.\n휴대폰 앱에서 서재를 아래로 당겨 새로고침하세요.")
        : "서버가 15초 안에 켜지지 않았습니다. 폴더 경로가 맞는지 확인하세요.\n기록: " + Path.Combine(baseDir, @"pc-server\data\server.log"),
        Text, MessageBoxButtons.OK, ServerUp() ? MessageBoxIcon.Information : MessageBoxIcon.Warning);
  }

  static void Run(string file, string args) {
    var p = Process.Start(new ProcessStartInfo(file, args) { CreateNoWindow = true, UseShellExecute = false });
    if (p != null) p.WaitForExit(15000);
  }

  string BuildPairingUri() {
    object hostObj;
    if (!config.TryGetValue("host", out hostObj) || string.IsNullOrEmpty(Convert.ToString(hostObj))) return null;
    string httpsUrl = "https://" + hostObj + "/ccomics/";
    var sb = new StringBuilder("ccomics://pair?url=");
    sb.Append(Uri.EscapeDataString(httpsUrl));
    sb.Append("&user=").Append(Uri.EscapeDataString(Convert.ToString(config["user"])));
    sb.Append("&pass=").Append(Uri.EscapeDataString(Convert.ToString(config["pass"])));
    if (lanCheck.Checked) {
      string lan = DetectedLanUrl();
      if (!string.IsNullOrEmpty(lan)) sb.Append("&lan=").Append(Uri.EscapeDataString(lan));
    }
    return sb.ToString();
  }

  void ShowQrDialog() {
    string uri = BuildPairingUri();
    if (string.IsNullOrEmpty(uri)) {
      MessageBox.Show("설정 파일에 PC 주소(host)가 없습니다.", Text);
      return;
    }
    try {
      using (var bmp = MiniQr.Render(uri, 6, 4))
      using (var dlg = new Form()) {
        dlg.Text = "QR 코드로 휴대폰 연결";
        dlg.Font = Font;
        dlg.FormBorderStyle = FormBorderStyle.FixedDialog;
        dlg.MaximizeBox = false;
        dlg.MinimizeBox = false;
        dlg.StartPosition = FormStartPosition.CenterParent;
        dlg.ClientSize = new Size(Math.Max(380, bmp.Width + 48), bmp.Height + 128);

        var pic = new PictureBox {
          Image = (Bitmap)bmp.Clone(),
          SizeMode = PictureBoxSizeMode.CenterImage,
          Location = new Point((dlg.ClientSize.Width - bmp.Width) / 2, 16),
          Size = new Size(bmp.Width, bmp.Height)
        };
        var guide = new Label {
          Text = "1. 휴대폰 Ccomics 설정 → 원격·다운로드 → 'QR 코드 원클릭 연결' 켜기\n2. 휴대폰 기본 카메라로 위 QR 코드를 비추어 Ccomics로 열기\n(비밀번호가 클립보드에 남지 않으며, LAN 직결 주소도 함께 전달됩니다)",
          AutoSize = false,
          TextAlign = ContentAlignment.TopCenter,
          Location = new Point(16, pic.Bottom + 14),
          Size = new Size(dlg.ClientSize.Width - 32, 92),
          ForeColor = Color.DimGray
        };
        dlg.Controls.Add(pic);
        dlg.Controls.Add(guide);
        dlg.ShowDialog(this);
        if (pic.Image != null) pic.Image.Dispose();
      }
    } catch (Exception ex) {
      MessageBox.Show("QR 생성 실패: " + ex.Message, Text);
    }
  }

  void CopyCode() {
    object host;
    if (!config.TryGetValue("host", out host) || string.IsNullOrEmpty(Convert.ToString(host))) {
      MessageBox.Show("설정 파일에 PC 주소(host)가 없습니다.", Text);
      return;
    }
    string code = "https://" + Uri.EscapeDataString(Convert.ToString(config["user"])) + ":" + Uri.EscapeDataString(Convert.ToString(config["pass"]))
                + "@" + host + "/ccomics/";
    if (lanCheck.Checked) {
      string lan = DetectedLanUrl();
      if (!string.IsNullOrEmpty(lan)) code += "?lan=" + Uri.EscapeDataString(lan);
    }
    Clipboard.SetText(code);
    MessageBox.Show("연결 코드를 복사했습니다. 휴대폰 Ccomics → 책 추가 → PC 원격 폴더 연결의 주소 칸에 붙여 넣으세요.\n(비밀번호가 들어 있으니 다른 사람에게 보내지 마세요.)", Text);
  }
}
