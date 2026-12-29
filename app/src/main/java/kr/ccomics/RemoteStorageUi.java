package kr.ccomics;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.util.*;

/**
 * 원격 보관함(오프라인 저장본) 관리 다이얼로그 UI.
 * Main.java에서 분리된 전담 UI 모듈.
 */
final class RemoteStorageUi {
  static void show(Main host) {
    AlertDialog.Builder builder = host.dialog();
    LinearLayout rootBox = host.col();
    host.pad(rootBox, 18, 8);

    TextView summaryView = host.label("", 14, host.ink, true);
    rootBox.addView(summaryView);

    TextView captionView =
        host.label("PC가 꺼져 있거나 PikPak이 일반 상태여도 바로 열립니다. 지워도 원본은 유지됩니다.", 12, host.muted, false);
    captionView.setPadding(0, host.dp(3), 0, host.dp(10));
    rootBox.addView(captionView);

    HorizontalScrollView chipScroll = new HorizontalScrollView(builder.getContext());
    chipScroll.setHorizontalScrollBarEnabled(false);
    LinearLayout chipRow = host.row();
    chipScroll.addView(chipRow);
    LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(-1, -2);
    chipLp.bottomMargin = host.dp(8);
    rootBox.addView(chipScroll, chipLp);

    View topDivider = new View(host);
    topDivider.setBackgroundColor(host.surface);
    rootBox.addView(topDivider, new LinearLayout.LayoutParams(-1, host.dp(1)));

    ScrollView scroll = new ScrollView(builder.getContext());
    LinearLayout listBox = host.col();
    scroll.addView(listBox);
    LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(-1, -2, 1);
    rootBox.addView(scroll, scrollLp);

    final int[] sortMode = {Main.CACHE_SORT_SIZE};
    final Set<String> expanded = new HashSet<>();
    final Set<String> checked = new LinkedHashSet<>();
    final List<Main.RemoteCacheGroup> currentGroups = new ArrayList<>();
    final AlertDialog[] holder = new AlertDialog[1];
    final int danger = host.dark ? 0xffff7b7b : 0xffc62828;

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
            for (Main.RemoteCacheGroup g : currentGroups)
              for (Main.RemoteCacheEntry e : g.items)
                if (checked.contains(e.item.fileName)) selBytes += e.item.bytes;
            pos.setText("선택 삭제 (" + checked.size() + " · " + RemoteBooks.formatSize(selBytes) + ")");
            pos.setTextColor(danger);
          }
        };

    java.util.function.BiFunction<String, Boolean, TextView> makeChip =
        (text, highlight) -> {
          TextView chip = host.label(text, 12, highlight ? host.accent : host.ink, true);
          host.pad(chip, 11, 7);
          chip.setBackground(host.shape(host.surface, 16));
          LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
          lp.rightMargin = host.dp(8);
          chip.setLayoutParams(lp);
          return chip;
        };

    java.util.function.Consumer<Main.RemoteCacheEntry> confirmDeleteEntry =
        entry ->
            host.dialog()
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
                      host.deleteRemoteCacheFiles(Collections.singletonList(entry.item.fileName));
                      host.toast("보관함에서 삭제했습니다.");
                      rebuildRef[0].run();
                    })
                .setNegativeButton("취소", null)
                .show();

    java.util.function.Consumer<Main.RemoteCacheGroup> confirmDeleteGroup =
        group ->
            host.dialog()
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
                      for (Main.RemoteCacheEntry e : group.items) {
                        files.add(e.item.fileName);
                        checked.remove(e.item.fileName);
                      }
                      host.deleteRemoteCacheFiles(files);
                      host.toast("\"" + group.title + "\" 보관함을 비웠습니다.");
                      rebuildRef[0].run();
                    })
                .setNegativeButton("취소", null)
                .show();

    renderOnlyRef[0] =
        () -> {
          Main.sortRemoteCacheGroups(currentGroups, sortMode[0]);

          Set<String> validFiles = new HashSet<>();
          int completeCount = 0, partialCount = 0;
          long totalBytes = 0;
          List<String> doneFiles = new ArrayList<>();
          long doneBytes = 0;
          List<String> partialFiles = new ArrayList<>();
          long partialBytes = 0;
          for (Main.RemoteCacheGroup g : currentGroups) {
            totalBytes += g.totalBytes;
            completeCount += g.completeCount;
            partialCount += g.partialCount;
            for (Main.RemoteCacheEntry e : g.items) {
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
                makeChip.apply("정렬: " + Main.CACHE_SORT_NAMES[sortMode[0]] + " ▾", false);
            sortChip.setOnClickListener(
                v -> {
                  sortMode[0] = (sortMode[0] + 1) % Main.CACHE_SORT_NAMES.length;
                  renderOnlyRef[0].run();
                });
            chipRow.addView(sortChip);

            if (!doneFiles.isEmpty()) {
              long fDoneBytes = doneBytes;
              TextView doneChip =
                  makeChip.apply(
                      "완독 비우기 ("
                          + doneFiles.size()
                          + " · "
                          + RemoteBooks.formatSize(fDoneBytes)
                          + ")",
                      true);
              doneChip.setOnClickListener(
                  v ->
                      host.dialog()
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
                                host.deleteRemoteCacheFiles(doneFiles);
                                host.toast("완독 책 " + doneFiles.size() + "권을 비웠습니다.");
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
                      host.dialog()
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
                                host.deleteRemoteCacheFiles(partialFiles);
                                host.toast("미완료 파일 " + partialFiles.size() + "건을 정리했습니다.");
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
                host.label(
                    "보관함에 저장된 원격 책이 없습니다.\nPC·PikPak 원격 책을 열거나 미리 받으면 이곳에 저장됩니다.",
                    13,
                    host.muted,
                    false);
            empty.setGravity(Gravity.CENTER);
            host.pad(empty, 8, 28);
            listBox.addView(empty, -1, -2);
            updateButtons.run();
            return;
          }

          for (int gi = 0; gi < currentGroups.size(); gi++) {
            Main.RemoteCacheGroup group = currentGroups.get(gi);
            if (gi > 0) {
              View div = new View(host);
              div.setBackgroundColor(host.surface);
              listBox.addView(div, new LinearLayout.LayoutParams(-1, host.dp(1)));
            }

            boolean isExpanded = expanded.contains(group.grp);
            LinearLayout headerRow = host.row();
            host.pad(headerRow, 2, 10);
            headerRow.setMinimumHeight(host.dp(58));

            ImageView thumb = new ImageView(host);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackground(host.shape(host.surface, 4));
            thumb.setClipToOutline(true);
            if (group.coverBook != null) host.loadCover(thumb, group.coverBook);
            else thumb.setImageResource(R.drawable.book_blank);
            LinearLayout.LayoutParams tlp =
                new LinearLayout.LayoutParams(host.dp(34), host.dp(48));
            tlp.rightMargin = host.dp(10);
            headerRow.addView(thumb, tlp);

            LinearLayout meta = host.col();
            TextView titleView = host.label(group.title, 15, host.ink, true);
            titleView.setMaxLines(2);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            meta.addView(titleView);
            String subText =
                group.items.size()
                    + (group.orphan ? "개  ·  " : "권  ·  ")
                    + RemoteBooks.formatSize(group.totalBytes)
                    + (isExpanded ? "  ·  접기 ▴" : "  ·  목록 보기 ▾");
            TextView subView = host.label(subText, 12, host.muted, false);
            subView.setPadding(0, host.dp(3), 0, 0);
            host.one(subView);
            meta.addView(subView);
            host.weight(headerRow, meta);

            TextView clearGrpBtn = host.label("비우기", 13, danger, true);
            host.pad(clearGrpBtn, 10, 10);
            clearGrpBtn.setMinimumHeight(host.dp(44));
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
              LinearLayout subList = host.col();
              subList.setBackground(host.shape(host.surface, 8));
              subList.setPadding(host.dp(6), host.dp(4), host.dp(4), host.dp(4));
              LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
              slp.bottomMargin = host.dp(8);
              for (int ei = 0; ei < group.items.size(); ei++) {
                Main.RemoteCacheEntry entry = group.items.get(ei);
                LinearLayout volRow = host.row();
                host.pad(volRow, 2, 6);
                volRow.setMinimumHeight(host.dp(46));

                CheckBox cb = new CheckBox(builder.getContext());
                cb.setChecked(checked.contains(entry.item.fileName));
                cb.setOnCheckedChangeListener(
                    (btn, isChecked) -> {
                      if (isChecked) checked.add(entry.item.fileName);
                      else checked.remove(entry.item.fileName);
                      updateButtons.run();
                    });
                volRow.addView(cb, new LinearLayout.LayoutParams(-2, -2));

                LinearLayout vmeta = host.col();
                TextView vTitle = host.label(entry.shortTitle, 14, host.ink, true);
                host.one(vTitle);
                vmeta.addView(vTitle);
                TextView vSub =
                    host.label(
                        entry.subtitle,
                        12,
                        !entry.item.complete || entry.missing || group.orphan ? danger : host.muted,
                        false);
                vSub.setPadding(0, host.dp(2), 0, 0);
                host.one(vSub);
                vmeta.addView(vSub);
                host.weight(volRow, vmeta);

                TextView delBtn = host.label("삭제", 12, danger, true);
                host.pad(delBtn, 8, 8);
                delBtn.setMinimumHeight(host.dp(40));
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
          host.worker.execute(
              () -> {
                List<Main.RemoteCacheGroup> loaded = host.buildRemoteCacheGroups(modeSnapshot);
                host.runOnUiThread(
                    () -> {
                      if (host.isDestroyed() || gen != loadGen[0]) return;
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
                    for (Main.RemoteCacheGroup g : currentGroups)
                      for (Main.RemoteCacheEntry e : g.items)
                        if (checked.contains(e.item.fileName)) selBytes += e.item.bytes;
                    host.dialog()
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
                              host.deleteRemoteCacheFiles(toDelete);
                              host.toast(toDelete.size() + "개 항목을 보관함에서 삭제했습니다.");
                              rebuildRef[0].run();
                            })
                        .setNegativeButton("취소", null)
                        .show();
                  } else {
                    long[] u = RemoteBooks.usage(host);
                    host.dialog()
                        .setTitle("보관함 비우기")
                        .setMessage(
                            "보관함 전체 ("
                                + RemoteBooks.formatSize(u[1])
                                + ")을 휴대폰에서 지웁니다. 다시 읽으려면 원격 폴더에서 다시 받아야 합니다.")
                        .setPositiveButton(
                            "지우기",
                            (d2, w2) -> {
                              checked.clear();
                              host.clearAllRemoteCache();
                              host.toast("원격 보관함을 비웠습니다.");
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
}
