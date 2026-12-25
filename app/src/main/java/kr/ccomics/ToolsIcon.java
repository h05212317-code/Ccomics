package kr.ccomics;

import android.content.Context;
import android.graphics.*;
import android.view.View;

final class ToolsIcon extends View {
  final String symbol;
  final int ink;
  final Paint p = new Paint(1);
  final Path path = new Path();

  ToolsIcon(Context c, String symbol, int color, String label) {
    super(c);
    this.symbol = symbol;
    ink = color;
    setContentDescription(label);
    setFocusable(true);
  }

  protected void onDraw(Canvas c) {
    float s = getResources().getDisplayMetrics().density;
    c.save();
    c.translate(getWidth() / 2f - 12 * s, getHeight() / 2f - 12 * s);
    c.scale(s, s);
    p.setColor(ink);
    p.setStrokeWidth(1.7f);
    p.setStyle(Paint.Style.STROKE);
    p.setStrokeCap(Paint.Cap.ROUND);
    p.setStrokeJoin(Paint.Join.ROUND);
    switch (symbol) {
      case "search":
        c.drawCircle(10.5f, 10.5f, 6.3f, p);
        line(c, 15, 15, 20, 20);
        break;
      case "add":
        line(c, 12, 4, 12, 20);
        line(c, 4, 12, 20, 12);
        break;
      case "sort":
        line(c, 4, 7, 20, 7);
        line(c, 4, 12, 16, 12);
        line(c, 4, 17, 12, 17);
        break;
      case "sort_desc":
        line(c, 3, 7, 14, 7);
        line(c, 3, 12, 11, 12);
        line(c, 3, 17, 8, 17);
        line(c, 17, 6, 17, 18);
        line(c, 14, 15, 17, 18);
        line(c, 20, 15, 17, 18);
        break;
      case "sort_asc":
        line(c, 3, 7, 14, 7);
        line(c, 3, 12, 11, 12);
        line(c, 3, 17, 8, 17);
        line(c, 17, 18, 17, 6);
        line(c, 14, 9, 17, 6);
        line(c, 20, 9, 17, 6);
        break;
      case "arrange":
        c.drawRoundRect(4, 4, 10, 10, 1.5f, 1.5f, p);
        c.drawRoundRect(14, 4, 20, 10, 1.5f, 1.5f, p);
        c.drawRoundRect(4, 14, 10, 20, 1.5f, 1.5f, p);
        c.drawRoundRect(14, 14, 20, 20, 1.5f, 1.5f, p);
        break;
      case "check":
        line(c, 5, 12, 10, 17);
        line(c, 10, 17, 19, 7);
        break;
      case "back":
        line(c, 5, 12, 19, 12);
        line(c, 5, 12, 11, 6);
        line(c, 5, 12, 11, 18);
        break;
      case "more":
        p.setStyle(Paint.Style.FILL);
        for (int x = 5; x <= 19; x += 7) c.drawCircle(x, 12, 1.65f, p);
        break;
      case "settings":
        c.drawCircle(12f, 12f, 2.9f, p);
        path.reset();
        final int teeth = 8;
        final float rIn = 6.15f, rOut = 8.65f;
        for (int i = 0; i < teeth; i++) {
          double base = i * (2.0 * Math.PI / teeth);
          double a1 = base - 0.22, a2 = base - 0.14, a3 = base + 0.14, a4 = base + 0.22;
          float x1 = 12f + (float) (rIn * Math.cos(a1)), y1 = 12f + (float) (rIn * Math.sin(a1));
          float x2 = 12f + (float) (rOut * Math.cos(a2)), y2 = 12f + (float) (rOut * Math.sin(a2));
          float x3 = 12f + (float) (rOut * Math.cos(a3)), y3 = 12f + (float) (rOut * Math.sin(a3));
          float x4 = 12f + (float) (rIn * Math.cos(a4)), y4 = 12f + (float) (rIn * Math.sin(a4));
          if (i == 0) path.moveTo(x1, y1);
          else path.lineTo(x1, y1);
          path.lineTo(x2, y2);
          path.lineTo(x3, y3);
          path.lineTo(x4, y4);
        }
        path.close();
        c.drawPath(path, p);
        break;
      case "book":
        line(c, 3, 5, 10, 7);
        line(c, 10, 7, 12, 9);
        line(c, 12, 9, 14, 7);
        line(c, 14, 7, 21, 5);
        line(c, 3, 5, 3, 18);
        line(c, 3, 18, 10, 20);
        line(c, 10, 20, 12, 22);
        line(c, 12, 22, 14, 20);
        line(c, 14, 20, 21, 18);
        line(c, 21, 18, 21, 5);
        line(c, 12, 9, 12, 22);
        break;
      case "chevron_down":
        line(c, 7, 10, 12, 15);
        line(c, 12, 15, 17, 10);
        break;
      case "chevron_right":
        line(c, 9, 6, 15, 12);
        line(c, 15, 12, 9, 18);
        break;
      case "play":
        p.setStyle(Paint.Style.FILL);
        path.reset();
        path.moveTo(9f, 6.5f);
        path.lineTo(18f, 12f);
        path.lineTo(9f, 17.5f);
        path.close();
        c.drawPath(path, p);
        break;
    }
    c.restore();
  }

  void line(Canvas c, int a, int b, int d, int e) {
    c.drawLine(a, b, d, e, p);
  }
}
