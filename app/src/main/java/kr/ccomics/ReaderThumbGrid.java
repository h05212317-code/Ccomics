package kr.ccomics;

import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.util.LruCache;
import android.view.*;
import android.widget.*;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import java.util.*;
import java.util.concurrent.*;

/**
 * 뷰어 내 전체 페이지 썸네일 그리드 점프 오버레이.
 * RecyclerView + 경량 백그라운드 썸네일 캐시로 대용량 권에서도 지연 없이 원하는 페이지로 바로 이동한다.
 */
final class ReaderThumbGrid {
  static final String PREF_READER_THUMB_GRID = "readerThumbGridEnabled";

  final Main host;
  final Reader reader;
  final View root;
  final ExecutorService loader;
  final LruCache<Integer, Bitmap> thumbCache;
  final Set<Integer> bookmarks;
  volatile boolean closed;

  static boolean isEnabled(android.content.Context ctx) {
    return ctx != null
        && ctx.getSharedPreferences("options", 0).getBoolean(PREF_READER_THUMB_GRID, false);
  }

  ReaderThumbGrid(Main host, Reader reader, Runnable onDismiss) {
    this.host = host;
    this.reader = reader;
    this.loader =
        Executors.newFixedThreadPool(
            2,
            r -> {
              Thread t = new Thread(r, "ccomics-thumb-grid");
              t.setDaemon(true);
              return t;
            });
    this.thumbCache =
        new LruCache<Integer, Bitmap>(16 << 20) {
          @Override
          protected int sizeOf(Integer key, Bitmap value) {
            return value == null ? 0 : value.getAllocationByteCount();
          }
        };
    this.bookmarks = new HashSet<>();
    if (host.db != null) {
      for (String p :
          host.db.strings("SELECT page FROM marks WHERE book=?", "" + reader.book.id)) {
        try {
          bookmarks.add(Integer.parseInt(p));
        } catch (NumberFormatException ignored) {
        }
      }
    }

    LinearLayout container = host.col();
    container.setBackgroundColor(0xf6151816);
    container.setClickable(true);
    container.setFocusable(true);

    LinearLayout bar = host.row();
    bar.setPadding(host.dp(8), host.dp(8), host.dp(14), host.dp(8));
    bar.setMinimumHeight(host.dp(54));
    ToolsIcon backBtn = new ToolsIcon(host, "back", 0xfff5f5f0, "닫기");
    backBtn.setOnClickListener(v -> onDismiss.run());
    bar.addView(backBtn, host.dp(44), host.dp(44));

    TextView title = host.label("페이지 목록", 18, 0xfff5f5f0, true);
    title.setPadding(host.dp(6), 0, host.dp(8), 0);
    host.weight(bar, title);

    TextView countView =
        host.label((reader.page + 1) + " / " + reader.count() + "쪽", 13, 0xffa6c8af, true);
    bar.addView(countView);
    container.addView(bar, -1, -2);

    View div = new View(host);
    div.setBackgroundColor(0x28ffffff);
    container.addView(div, new LinearLayout.LayoutParams(-1, host.dp(1)));

    int screenW = host.getResources().getConfiguration().screenWidthDp;
    int cols = Math.max(3, Math.min(6, screenW / 118));
    RecyclerView rv = new RecyclerView(host);
    rv.setClipToPadding(false);
    rv.setPadding(host.dp(10), host.dp(10), host.dp(10), host.dp(24));
    GridLayoutManager glm = new GridLayoutManager(host, cols);
    rv.setLayoutManager(glm);
    ThumbAdapter adapter = new ThumbAdapter(cols, onDismiss);
    rv.setAdapter(adapter);
    rv.scrollToPosition(Math.max(0, reader.page - cols));
    container.addView(rv, new LinearLayout.LayoutParams(-1, 0, 1));

    ViewCompat.setOnApplyWindowInsetsListener(
        container,
        (view, windowInsets) -> {
          Insets safe =
              Insets.max(
                  windowInsets.getInsets(
                      WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()),
                  windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()));
          view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
          return windowInsets;
        });

    this.root = container;
  }

  void close() {
    closed = true;
    loader.shutdownNow();
    thumbCache.evictAll();
  }

  private final class ThumbHolder extends RecyclerView.ViewHolder {
    final FrameLayout card;
    final ImageView img;
    final TextView pageLabel;
    final TextView markBadge;
    int boundPage = -1;

    ThumbHolder(FrameLayout card, ImageView img, TextView pageLabel, TextView markBadge) {
      super(card);
      this.card = card;
      this.img = img;
      this.pageLabel = pageLabel;
      this.markBadge = markBadge;
    }
  }

  private final class ThumbAdapter extends RecyclerView.Adapter<ThumbHolder> {
    final int cols;
    final Runnable onDismiss;

    ThumbAdapter(int cols, Runnable onDismiss) {
      this.cols = cols;
      this.onDismiss = onDismiss;
    }

    @Override
    public int getItemCount() {
      return reader.count();
    }

    @Override
    public ThumbHolder onCreateViewHolder(ViewGroup parent, int viewType) {
      int availW =
          parent.getWidth() > 0
              ? parent.getWidth() - host.dp(20)
              : host.dp(host.getResources().getConfiguration().screenWidthDp - 20);
      int cellW = Math.max(host.dp(84), availW / cols - host.dp(10));
      int cellH = Math.round(cellW * 1.42f);

      FrameLayout card = new FrameLayout(host);
      RecyclerView.LayoutParams rlp = new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cellH);
      int m = host.dp(5);
      rlp.setMargins(m, m, m, m);
      card.setLayoutParams(rlp);
      card.setClipToOutline(true);

      ImageView img = new ImageView(host);
      img.setScaleType(ImageView.ScaleType.CENTER_CROP);
      img.setBackgroundColor(0xff232824);
      card.addView(img, new FrameLayout.LayoutParams(-1, -1));

      TextView pageLabel = host.label("", 12, 0xffffffff, true);
      pageLabel.setPadding(host.dp(7), host.dp(3), host.dp(7), host.dp(3));
      GradientDrawable pill = new GradientDrawable();
      pill.setColor(0xb8121513);
      pill.setCornerRadius(host.dp(8));
      pageLabel.setBackground(pill);
      FrameLayout.LayoutParams plp =
          new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
      plp.bottomMargin = host.dp(6);
      card.addView(pageLabel, plp);

      TextView markBadge = host.label("★", 12, 0xfff2c14e, true);
      markBadge.setPadding(host.dp(5), host.dp(2), host.dp(5), host.dp(2));
      GradientDrawable mb = new GradientDrawable();
      mb.setColor(0xb8121513);
      mb.setCornerRadius(host.dp(8));
      markBadge.setBackground(mb);
      FrameLayout.LayoutParams mlp =
          new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
      mlp.setMargins(0, host.dp(5), host.dp(5), 0);
      card.addView(markBadge, mlp);

      return new ThumbHolder(card, img, pageLabel, markBadge);
    }

    @Override
    public void onBindViewHolder(ThumbHolder h, int pos) {
      h.boundPage = pos;
      boolean current = pos == reader.page;
      GradientDrawable border = new GradientDrawable();
      border.setColor(0xff232824);
      border.setCornerRadius(host.dp(8));
      border.setStroke(host.dp(current ? 2 : 1), current ? host.accent : 0x26ffffff);
      h.card.setBackground(border);
      h.pageLabel.setText(String.valueOf(pos + 1));
      h.pageLabel.setTextColor(current ? 0xffa6c8af : 0xffffffff);
      h.markBadge.setVisibility(bookmarks.contains(pos) ? View.VISIBLE : View.GONE);
      h.card.setOnClickListener(
          v -> {
            reader.seek(pos);
            onDismiss.run();
          });

      Bitmap cached = thumbCache.get(pos);
      if (cached != null && !cached.isRecycled()) {
        h.img.setImageBitmap(cached);
        return;
      }
      h.img.setImageDrawable(null);
      loader.execute(
          () -> {
            if (closed || reader.closed) return;
            try {
              Bitmap bmp = reader.archive.decodeThumb(pos, 180, 260);
              if (bmp != null) {
                thumbCache.put(pos, bmp);
                host.handler.post(
                    () -> {
                      if (!closed && h.boundPage == pos && !bmp.isRecycled()) {
                        h.img.setImageBitmap(bmp);
                      }
                    });
              }
            } catch (Exception | OutOfMemoryError ignored) {
            }
          });
    }
  }
}
