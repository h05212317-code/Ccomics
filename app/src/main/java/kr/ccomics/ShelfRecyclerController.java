package kr.ccomics;

import android.graphics.Outline;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import java.util.*;

/**
 * 대규모 서재용 RecyclerView + GridLayoutManager + DiffUtil 고속 렌더러.
 * 설정의 '고속 서재 렌더링 (RecyclerView)'이 켜져 있을 때 활성화되며(기본 OFF),
 * 별점 섹션 헤더(전체 스팬)와 작품·권 타일을 단일 계층으로 재활용한다.
 */
final class ShelfRecyclerController {
  static final String PREF_RECYCLER_SHELF = "recyclerShelfEnabled";

  static boolean isEnabled(android.content.Context ctx) {
    return ctx != null
        && ctx.getSharedPreferences("options", 0).getBoolean(PREF_RECYCLER_SHELF, false);
  }

  static final class Entry {
    final boolean header;
    final int rating;
    final int count;
    final int secIndex;
    final Main.CoverItem item;

    Entry(int secIndex, int rating, int count) {
      this.header = true;
      this.secIndex = secIndex;
      this.rating = rating;
      this.count = count;
      this.item = null;
    }

    Entry(Main.CoverItem item) {
      this.header = false;
      this.secIndex = -1;
      this.rating = -1;
      this.count = 0;
      this.item = item;
    }

    String stableKey() {
      if (header) return "H:" + rating + ":" + secIndex;
      return "B:" + item.book.id + ":" + item.book.grp;
    }
  }

  final Main host;
  final RecyclerView recycler;
  final GridLayoutManager layoutManager;
  final ShelfAdapter adapter;
  final boolean volumes;
  int widthDp;
  int cols;
  int coverHeightPx;

  ShelfRecyclerController(
      Main host,
      List<Entry> initialEntries,
      boolean volumes,
      boolean floatingPadding) {
    this.host = host;
    this.volumes = volumes;
    this.widthDp = host.coverWidthDp();
    this.cols = computeCols(widthDp, host.dp(host.getResources().getConfiguration().screenWidthDp));
    this.coverHeightPx = Math.round(host.dp(widthDp) * 1.42f);

    this.recycler = new RecyclerView(host);
    this.recycler.setClipToPadding(false);
    this.recycler.setItemAnimator(null);
    this.recycler.setHasFixedSize(false);
    int padH = host.dp(14);
    this.recycler.setPadding(padH, host.dp(4), padH, host.dp(floatingPadding ? 96 : 24));

    this.layoutManager = new GridLayoutManager(host, cols);
    this.adapter = new ShelfAdapter(new ArrayList<>(initialEntries));
    this.layoutManager.setSpanSizeLookup(
        new GridLayoutManager.SpanSizeLookup() {
          @Override
          public int getSpanSize(int position) {
            if (position >= 0 && position < adapter.items.size() && adapter.items.get(position).header) {
              return layoutManager.getSpanCount();
            }
            return 1;
          }
        });
    this.recycler.setLayoutManager(layoutManager);
    this.recycler.setAdapter(adapter);
    this.recycler.addOnLayoutChangeListener(
        (v, l, t, r, b, ol, ot, or2, ob) -> {
          int w = r - l;
          if (w > 0 && w != or2 - ol) updateSpanForWidth(w);
        });
  }

  private int computeCols(int thumbDp, int totalPx) {
    int avail = Math.max(host.dp(160), totalPx - host.dp(28));
    int unit = Math.max(host.dp(72), host.dp(thumbDp) + host.dp(10));
    return Math.max(2, Math.min(8, avail / unit));
  }

  void updateSpanForWidth(int totalPx) {
    int nextCols = computeCols(widthDp, totalPx);
    int avail = Math.max(host.dp(160), totalPx - host.dp(28));
    int tileW = Math.max(host.dp(72), avail / nextCols - host.dp(8));
    int nextCoverH = Math.round(tileW * 1.42f);
    if (nextCols != cols || Math.abs(nextCoverH - coverHeightPx) >= 2) {
      cols = nextCols;
      coverHeightPx = nextCoverH;
      layoutManager.setSpanCount(cols);
      adapter.notifyDataSetChanged();
    }
  }

  void applyThumbWidth(int newWidthDp) {
    this.widthDp = newWidthDp;
    int w = recycler.getWidth() > 0
        ? recycler.getWidth()
        : host.dp(host.getResources().getConfiguration().screenWidthDp);
    updateSpanForWidth(w);
  }

  void applyCoverScaleType() {
    ImageView.ScaleType scaleType =
        host.coverFill() ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER;
    for (int i = 0; i < recycler.getChildCount(); i++) {
      RecyclerView.ViewHolder vh = recycler.getChildViewHolder(recycler.getChildAt(i));
      if (vh instanceof TileVH) ((TileVH) vh).img.setScaleType(scaleType);
    }
  }

  void submitEntries(List<Entry> next) {
    final List<Entry> oldList = adapter.items;
    final List<Entry> newList = new ArrayList<>(next);
    DiffUtil.DiffResult diff =
        DiffUtil.calculateDiff(
            new DiffUtil.Callback() {
              @Override
              public int getOldListSize() {
                return oldList.size();
              }

              @Override
              public int getNewListSize() {
                return newList.size();
              }

              @Override
              public boolean areItemsTheSame(int o, int n) {
                return oldList.get(o).stableKey().equals(newList.get(n).stableKey());
              }

              @Override
              public boolean areContentsTheSame(int o, int n) {
                Entry a = oldList.get(o), b = newList.get(n);
                if (a.header != b.header) return false;
                if (a.header) return a.rating == b.rating && a.count == b.count;
                return a.item.title.equals(b.item.title)
                    && String.valueOf(a.item.subtitle).equals(String.valueOf(b.item.subtitle))
                    && a.item.remoteState == b.item.remoteState;
              }
            });
    adapter.items = newList;
    diff.dispatchUpdatesTo(adapter);
  }

  static List<Entry> fromSections(List<Main.StarSection> sections, boolean showHeaders) {
    List<Entry> out = new ArrayList<>();
    for (int s = 0; s < sections.size(); s++) {
      Main.StarSection sec = sections.get(s);
      if (showHeaders && sec.rating >= 0) out.add(new Entry(s, sec.rating, sec.items.size()));
      for (Main.CoverItem item : sec.items) out.add(new Entry(item));
    }
    return out;
  }

  static List<Entry> fromCovers(List<Main.CoverItem> covers) {
    List<Entry> out = new ArrayList<>(covers.size());
    for (Main.CoverItem item : covers) out.add(new Entry(item));
    return out;
  }

  private static final class HeaderVH extends RecyclerView.ViewHolder {
    final View divider;
    final TextView stars;
    final TextView sort;
    final TextView count;

    HeaderVH(LinearLayout root, View divider, TextView stars, TextView sort, TextView count) {
      super(root);
      this.divider = divider;
      this.stars = stars;
      this.sort = sort;
      this.count = count;
    }
  }

  private static final class TileVH extends RecyclerView.ViewHolder {
    final LinearLayout root;
    final ImageView img;
    final TextView name;
    final TextView sub;
    int boundRemoteState = -1;
    int boundRemoteThemeHash;

    TileVH(LinearLayout root, ImageView img, TextView name, TextView sub) {
      super(root);
      this.root = root;
      this.img = img;
      this.name = name;
      this.sub = sub;
    }
  }

  final class ShelfAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
    List<Entry> items;

    ShelfAdapter(List<Entry> items) {
      this.items = items;
    }

    @Override
    public int getItemCount() {
      return items.size();
    }

    @Override
    public int getItemViewType(int position) {
      return items.get(position).header ? 0 : 1;
    }

    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
      if (viewType == 0) {
        LinearLayout box = host.col();
        box.setPadding(host.dp(4), host.dp(8), host.dp(4), host.dp(6));
        View div = new View(host);
        div.setBackgroundColor(host.surface);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, host.dp(1));
        dlp.bottomMargin = host.dp(10);
        box.addView(div, dlp);

        LinearLayout line = host.row();
        TextView stars = host.label("", 18, host.ink, true);
        host.weight(line, stars);
        TextView sort = host.label("", 13, host.muted, true);
        sort.setPadding(host.dp(6), host.dp(4), host.dp(7), host.dp(4));
        sort.setOnClickListener(v -> host.pickSort());
        line.addView(sort);
        TextView count = host.label("", 14, host.countAccentColor(), true);
        line.addView(count);
        box.addView(line, -1, -2);
        return new HeaderVH(box, div, stars, sort, count);
      }

      LinearLayout tile = host.col();
      int m = host.dp(4);
      RecyclerView.LayoutParams rlp = new RecyclerView.LayoutParams(-1, -2);
      rlp.setMargins(m, m, m, host.dp(10));
      tile.setLayoutParams(rlp);

      ImageView img = new ImageView(host);
      img.setScaleType(
          host.coverFill() ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
      img.setBackgroundColor(host.surface);
      img.setOutlineProvider(
          new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
              outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), host.dp(7));
            }
          });
      img.setClipToOutline(true);
      tile.addView(img, new LinearLayout.LayoutParams(-1, coverHeightPx));

      TextView name = host.label("", 14, host.ink, true);
      name.setMaxLines(2);
      name.setEllipsize(TextUtils.TruncateAt.END);
      name.setPadding(host.dp(2), host.dp(6), host.dp(2), 0);
      tile.addView(name, -1, -2);

      TextView sub = host.label("", 12, host.muted, false);
      host.one(sub);
      sub.setPadding(host.dp(2), host.dp(2), host.dp(2), 0);
      tile.addView(sub, -1, -2);

      return new TileVH(tile, img, name, sub);
    }

    @Override
    public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
      Entry entry = items.get(position);
      if (holder instanceof HeaderVH) {
        HeaderVH h = (HeaderVH) holder;
        h.divider.setVisibility(entry.secIndex == 0 ? View.GONE : View.VISIBLE);
        h.stars.setText(host.styledStars(entry.rating));
        boolean showCount = host.showShelfCount();
        if (entry.secIndex == 0) {
          h.sort.setVisibility(View.VISIBLE);
          h.sort.setText(host.sortLabel(host.currentSort(), host.currentSortDesc()));
          h.sort.setPadding(host.dp(6), host.dp(4), host.dp(showCount ? 7 : 2), host.dp(4));
        } else {
          h.sort.setVisibility(View.GONE);
        }
        h.count.setTextColor(host.countAccentColor());
        h.count.setText(String.valueOf(entry.count));
        h.count.setVisibility(showCount ? View.VISIBLE : View.GONE);
        return;
      }

      TileVH h = (TileVH) holder;
      Main.CoverItem item = entry.item;
      if (h.img.getLayoutParams().height != coverHeightPx) {
        h.img.getLayoutParams().height = coverHeightPx;
        h.img.requestLayout();
      }
      ImageView.ScaleType wantScale =
          host.coverFill() ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER;
      if (h.img.getScaleType() != wantScale) h.img.setScaleType(wantScale);
      host.loadCover(h.img, item.book);
      h.name.setText(item.title);
      h.sub.setText(item.subtitle);

      int themeHash = host.muted ^ (host.dark ? 1 : 0);
      if (h.boundRemoteState != item.remoteState || h.boundRemoteThemeHash != themeHash) {
        h.boundRemoteState = item.remoteState;
        h.boundRemoteThemeHash = themeHash;
        host.applyRemoteIcon(h.sub, item.remoteState);
      }

      h.root.setOnClickListener(
          v -> {
            if (volumes) {
              host.open(item.book);
            } else {
              List<Library.Book> group = host.groups.get(item.book.grp);
              if (group != null && group.size() == 1) {
                host.open(group.get(0));
              } else {
                host.detachDownloadAutoOpen();
                host.selected = item.book.grp;
                host.volumeIndex = host.volumeOffset = 0;
                host.renderNow(false);
              }
            }
          });
      h.root.setOnLongClickListener(
          v -> {
            host.manage(item.book);
            return true;
          });
    }
  }
}
