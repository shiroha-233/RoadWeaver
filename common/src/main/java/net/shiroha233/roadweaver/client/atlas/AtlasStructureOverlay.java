package net.shiroha233.roadweaver.client.atlas;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;

/** 共用两种视图的结构图标布局与点选范围。 */
final class AtlasStructureOverlay {
  private static final String SPAWN_CABIN_ID = "roadweaver:spawn_cabin";
  private static final int ICON_PADDING = 1;

  private final AtlasCamera camera;
  private final List<Icon> icons = new ArrayList<>();
  private final Consumer<AtlasTile.Marker> place = this::place;
  private int count;
  private int size;
  private int width;
  private int height;
  private int bottom;

  private static final class Icon {
    AtlasTile.Marker marker;
    int x;
    int y;
  }

  AtlasStructureOverlay(AtlasCamera camera) {
    this.camera = camera;
  }

  void extract(GuiGraphicsExtractor graphics, AtlasScene scene, int width, int height, int bottom) {
    this.width = width;
    this.height = height;
    this.bottom = bottom;
    final int fullSize = camera.overhead ? 20 : 24;
    final int spriteSize =
        Math.clamp((int) Math.round(fullSize * Math.sqrt(camera.scale / 4)), 12, fullSize);
    size = spriteSize + 2 * ICON_PADDING;
    int previous = count;
    count = 0;
    scene.forEachMarker(place);
    for (int i = count; i < previous; i++) {
      icons.get(i).marker = null;
    }
    graphics.enableScissor(0, 0, width, bottom);
    for (int i = 0; i < count; i++) {
      final Icon icon = icons.get(i);
      graphics.fill(icon.x, icon.y, icon.x + size, icon.y + size, 0xff000000);
      graphics.blitSprite(RenderPipelines.GUI_TEXTURED, AtlasStructureIcons.get(icon.marker),
          icon.x + ICON_PADDING, icon.y + ICON_PADDING, spriteSize, spriteSize);
    }
    graphics.disableScissor();
  }

  private void place(AtlasTile.Marker marker) {
    if (SPAWN_CABIN_ID.equals(marker.name())) {
      return;
    }
    int x = (int) Math.round(camera.screenX(marker.x(), marker.z(), width)) - size / 2;
    int y = (int) Math.round(camera.screenY(marker.x(), marker.y(), marker.z(), height))
        - size + 1;
    if (x >= width || y >= bottom || x + size <= 0 || y + size <= 0) {
      return;
    }
    if (count == icons.size()) {
      icons.add(new Icon());
    }
    Icon icon = icons.get(count++);
    icon.marker = marker;
    icon.x = x;
    icon.y = y;
  }

  AtlasTile.Marker pick(double x, double y) {
    if (x < 0 || x >= width || y < 0 || y >= bottom) {
      return null;
    }
    for (int i = count - 1; i >= 0; i--) {
      Icon icon = icons.get(i);
      if (x >= icon.x && x < icon.x + size && y >= icon.y && y < icon.y + size) {
        return icon.marker;
      }
    }
    return null;
  }

  void outline(GuiGraphicsExtractor graphics, AtlasTile.Marker marker) {
    for (int i = count - 1; i >= 0; i--) {
      Icon icon = icons.get(i);
      if (marker.equals(icon.marker)) {
        graphics.enableScissor(0, 0, width, bottom);
        graphics.outline(icon.x - 1, icon.y - 1, size + 2, size + 2, 0xffffedbb);
        graphics.disableScissor();
        return;
      }
    }
  }

  void clear() {
    icons.clear();
    count = 0;
  }
}

