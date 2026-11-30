package net.shiroha233.roadweaver.client.map.render;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.joml.Matrix3x2fStack;

/** 绘制地图线段与三角形。 */
public final class RenderUtils {
  private RenderUtils() {}

  /** 将一条实线作为一个矩形提交给界面渲染器。 */
  public static void drawThickLine(
      GuiGraphicsExtractor g, int x1, int y1, int x2, int y2, int color,
      int thickness, int left, int top, int right, int bottom) {
    drawStroke(g, x1, y1, x2, y2, color, thickness, 0, 0, left, top, right, bottom);
  }

  /** 按原始端点对齐虚线，并跳过视口外的线段。 */
  public static void drawThickDashedLine(
      GuiGraphicsExtractor g, int x1, int y1, int x2, int y2, int color, int thickness,
      int dash, int gap, int left, int top, int right, int bottom) {
    drawStroke(g, x1, y1, x2, y2, color, thickness, Math.max(1, dash), Math.max(1, gap),
        left, top, right, bottom);
  }

  private static void drawStroke(
      GuiGraphicsExtractor g, int x1, int y1, int x2, int y2, int color, int thickness,
      int dash, int gap, int left, int top, int right, int bottom) {
    int half = Math.max(1, thickness) / 2;
    int margin = half + 1;
    if (Math.max(x1, x2) < left - margin || Math.min(x1, x2) > right + margin
        || Math.max(y1, y2) < top - margin || Math.min(y1, y2) > bottom + margin) {
      return;
    }
    long dx = (long) x2 - x1;
    long dy = (long) y2 - y1;
    long steps = Math.max(Math.abs(dx), Math.abs(dy));
    if (steps == 0) {
      g.fill(x1 - half, y1 - half, x1 + half + 1, y1 + half + 1, color);
      return;
    }

    double stepX = (double) dx / steps;
    double stepY = (double) dy / steps;
    long start = 0;
    long end = steps;
    if (dx != 0) {
      double a = (left - margin - (double) x1) / stepX;
      double b = (right + margin - (double) x1) / stepX;
      start = Math.max(start, (long) Math.floor(Math.min(a, b)));
      end = Math.min(end, (long) Math.ceil(Math.max(a, b)));
    }
    if (dy != 0) {
      double a = (top - margin - (double) y1) / stepY;
      double b = (bottom + margin - (double) y1) / stepY;
      start = Math.max(start, (long) Math.floor(Math.min(a, b)));
      end = Math.min(end, (long) Math.ceil(Math.max(a, b)));
    }
    if (start > end) {
      return;
    }

    Matrix3x2fStack pose = g.pose();
    pose.pushMatrix();
    try {
      pose.translate((float) (x1 + start * stepX + 0.5), (float) (y1 + start * stepY + 0.5));
      pose.rotate((float) Math.atan2(dy, dx));
      pose.scale((float) Math.hypot(stepX, stepY), 1);
      pose.translate(-0.5f, -0.5f);
      if (dash == 0) {
        g.fill(-half, -half, (int) (end - start) + half + 1, half + 1, color);
      } else {
        long period = (long) dash + gap;
        for (long offset = start - start % period; offset <= end; offset += period) {
          long dashStart = Math.max(start, offset);
          long dashEnd = Math.min(end + 1, offset + dash);
          if (dashStart < dashEnd) {
            g.fill((int) (dashStart - start), -half, (int) (dashEnd - start), half + 1, color);
          }
        }
      }
    } finally {
      pose.popMatrix();
    }
  }

  /** 绘制地图上的实心三角形。 */
  public static void fillTriangle(
      GuiGraphicsExtractor g, int x1, int y1, int x2, int y2, int x3, int y3,
      int color, int left, int top, int right, int bottom) {
    if (y2 < y1) {
      int tx = x1;
      int ty = y1;
      x1 = x2;
      y1 = y2;
      x2 = tx;
      y2 = ty;
    }
    if (y3 < y1) {
      int tx = x1;
      int ty = y1;
      x1 = x3;
      y1 = y3;
      x3 = tx;
      y3 = ty;
    }
    if (y3 < y2) {
      int tx = x2;
      int ty = y2;
      x2 = x3;
      y2 = y3;
      x3 = tx;
      y3 = ty;
    }
    if (y1 == y3) {
      return;
    }
    float inv13 = (x3 - x1) / (float) (y3 - y1);
    float inv12 = y2 != y1 ? (x2 - x1) / (float) (y2 - y1) : 0f;
    float inv23 = y3 != y2 ? (x3 - x2) / (float) (y3 - y2) : 0f;
    for (int y = Math.max(top, y1); y <= Math.min(bottom, y3); y++) {
      float edgeA = y < y2 ? x1 + inv12 * (y - y1) : x2 + inv23 * (y - y2);
      float edgeB = x1 + inv13 * (y - y1);
      int start = Math.max(left, Math.round(Math.min(edgeA, edgeB)));
      int end = Math.min(right, Math.round(Math.max(edgeA, edgeB)));
      if (start <= end) {
        g.fill(start, y, end + 1, y + 1, color);
      }
    }
  }
}

