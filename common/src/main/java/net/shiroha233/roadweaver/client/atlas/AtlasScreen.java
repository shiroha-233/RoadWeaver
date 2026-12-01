package net.shiroha233.roadweaver.client.atlas;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.client.map.ClientMapAccessGuard;
import net.shiroha233.roadweaver.client.map.RevocableMapScreen;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import net.shiroha233.roadweaver.network.payload.AtlasPackets;

/** 主世界的只读沙盘和俯视地图。 */
public final class AtlasScreen extends Screen implements RevocableMapScreen {
  private final AtlasCamera camera = new AtlasCamera();
  private final AtlasScene scene = new AtlasScene();
  private Button view;
  private Button roads;
  private Button places;
  private boolean showRoads = true;
  private boolean showPlaces = true;
  private boolean initialized;
  private boolean centerOnSurface;
  private double downX;
  private double downY;
  private int dragging = -1;
  private boolean moved;
  private Pick selected;

  private record Pick(int x, int y, int z, double pinX, double pinY, double pinZ,
                      Component name, Component status) {
    Pick(int x, int y, int z, Component name, Component status) {
      this(x, y, z, x, y, z, name, status);
    }
  }

  public AtlasScreen() { super(tr("title")); }

  public static void receive(AtlasPackets.Part p) {
    if (Minecraft.getInstance().gui.screen() instanceof AtlasScreen screen
        && ClientMapAccessGuard.isAllowedOrUnknown()) {
      screen.scene.accept(p);
    }
  }

  public static void receive(AtlasPackets.Coverage p) {
    if (Minecraft.getInstance().gui.screen() instanceof AtlasScreen screen
        && ClientMapAccessGuard.isAllowedOrUnknown()) {
      screen.scene.accept(p);
    }
  }

  private static Component tr(String key, Object... args) {
    return Component.translatable("gui.roadweaver.atlas." + key, args);
  }

  @Override protected void init() {
    if (!initialized) { center(); initialized = true; }
    camera.resize(width, height);
    view = button(8, 8, 48, tr(camera.overhead ? "to3d" : "to2d"), this::switchView);
    button(60, 8, 68, tr("center"), this::center);
    roads = button(width - 127, 8, 57, layer("roads", showRoads), () -> {
      showRoads = !showRoads; roads.setMessage(layer("roads", showRoads));
    });
    places = button(width - 66, 8, 58, layer("places", showPlaces), () -> {
      showPlaces = !showPlaces; places.setMessage(layer("places", showPlaces));
    });
  }

  private static Component layer(String name, boolean enabled) {
    return tr(enabled ? "layer_on" : "layer_off", tr(name));
  }

  private Button button(int x, int y, int w, Component text, Runnable action) {
    return addRenderableWidget(Button.builder(text, ignored -> action.run())
        .bounds(x, y, w, 20).build());
  }

  private void center() {
    if (minecraft.player != null) {
      camera.x = minecraft.player.getX();
      camera.y = Math.clamp(minecraft.player.getY(), minecraft.level.getMinY(), minecraft.level.getMaxY() + 1);
      camera.z = minecraft.player.getZ();
      centerOnSurface = true;
      alignToSurface();
    }
  }

  private double surfaceY(double x, double z, double fallback) {
    int bx = (int)Math.floor(x), bz = (int)Math.floor(z);
    AtlasTile tile = scene.at(bx, bz);
    if (tile == null) { return fallback; }
    int index = tile.columnAt(bx, bz);
    return tile.source[index] == AtlasTile.MISSING ? fallback : tile.surface[index];
  }

  private void alignToSurface() {
    if (centerOnSurface) { camera.y = surfaceY(camera.x, camera.z, camera.y); }
  }

  private void anchorCenter() {
    double sx = width * .5, sy = height * .5;
    var hit = ground(sx, sy);
    double plane = hit == null ? camera.y : hit.height();
    if (selected != null && Math.hypot(camera.screenX(selected.pinX, selected.pinZ, width) - sx,
        camera.screenY(selected.pinX, selected.pinY, selected.pinZ, height) - sy) <= 1) { plane = selected.pinY; }
    double x = camera.worldX(sx, sy, plane, width, height);
    double z = camera.worldZ(sx, sy, plane, width, height);
    camera.x = x; camera.z = z; camera.y = plane;
    centerOnSurface = false;
  }

  private void switchView() {
    anchorCenter();
    camera.overhead = !camera.overhead;
    view.setMessage(tr(camera.overhead ? "to3d" : "to2d"));
  }

  @Override public void tick() {
    if (minecraft.level == null || minecraft.level.dimension() != Level.OVERWORLD
        || !ClientMapAccessGuard.isAllowedOrUnknown()) {
      onClose();
      return;
    }
    alignToSurface();
    scene.tick();
  }

  @Override public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float partial) {
    if (minecraft.level == null || minecraft.level.dimension() != Level.OVERWORLD) { return; }
    scene.render(g, minecraft, camera, width, height, showRoads, minecraft.level.getMinY(),
        minecraft.level.getMaxY() + 1);
    g.nextStratum();
    if (showPlaces) {
      scene.forEachMarker(m -> {
        int x = sx(m.x(), m.z());
        int y = sy(m.x(), m.y(), m.z());
        if (x >= 0 && y >= 0 && x < width && y < height) {
          g.fill(x - 3, y - 3, x + 4, y + 4, 0xff443a29);
          g.fill(x - 2, y - 2, x + 3, y + 3, 0xffffdc93);
        }
      });
    }
    if (minecraft.player != null) {
      var player = minecraft.player;
      int x = sx(player.getX(), player.getZ());
      int y = sy(player.getX(), surfaceY(player.getX(), player.getZ(), player.getY()), player.getZ());
      g.fill(x-3,y-3,x+4,y+4,0xff163a34); g.fill(x-2,y-2,x+3,y+3,0xffa2f1c4);
    }
    if (selected != null) {
      int x = sx(selected.pinX, selected.pinZ);
      int y = sy(selected.pinX, selected.pinY, selected.pinZ);
      g.outline(x-5,y-5,11,11,0xffffedbb);
      Component info = tr("selection", selected.name, selected.x, selected.y, selected.z,
          selected.status);
      g.fill(6,height-34,Math.min(width-6,14+font.width(info)),height-20,0xe421302e);
      g.text(font,info,10,height-31,0xffffedcf,false);
    }
    g.fill(0,height-17,width,height,0xe41d2929);
    g.text(font,tr(camera.overhead ? "hint2d" : "hint3d"),8,height-12,0xffdce6da,false);
    Component pos = tr("position", (int)Math.floor(camera.x), (int)Math.floor(camera.z));
    if (font.width(pos) + font.width(tr("hint3d")) + 32 < width) {
      g.text(font,pos,width-8-font.width(pos),height-12,0xffb8cec3,false);
    }
    super.extractRenderState(g, mx, my, partial);
  }

  private int sx(double x, double z) { return (int)Math.round(camera.screenX(x,z,width)); }
  private int sy(double x, double y, double z) {
    return (int)Math.round(camera.screenY(x,y,z,height));
  }

  private AtlasCamera.Hit ground(double sx, double sy) {
    if (minecraft.level == null) { return null; }
    return camera.ground(sx, sy, width, height, minecraft.level.getMinY(),
        minecraft.level.getMaxY() + 1, scene::at);
  }

  private void select(double mx, double my) {
    Pick[] best = {null};
    double[] radius = {7};
    if (showRoads) {
      scene.forEachRoadNear(camera, width, height, mx, my, l -> {
          int x = sx(l.x(),l.z()), y = sy(l.x(),l.y(),l.z());
          double dx = sx(l.bx(),l.bz()) - x, dy = sy(l.bx(),l.by(),l.bz()) - y;
          double t = Math.clamp(((mx-x)*dx+(my-y)*dy)/Math.max(1,dx*dx+dy*dy),0,1);
          double distance = Math.hypot(x+t*dx-mx, y+t*dy-my);
          if (distance < radius[0]) {
            radius[0] = distance;
            double wx = l.x() + t * (l.bx() - l.x()), wy = l.y() + t * (l.by() - l.y());
            double wz = l.z() + t * (l.bz() - l.z());
            best[0] = new Pick((int)Math.round(wx), (int)Math.round(wy), (int)Math.round(wz),
                wx, wy, wz, tr("roads"), tr(l.kind()));
          }
      });
    }
    if (showPlaces) {
      scene.forEachMarker(m -> {
          double d = Math.hypot(sx(m.x(),m.z())-mx,sy(m.x(),m.y(),m.z())-my);
          if (d <= radius[0]) {
            best[0] = new Pick(m.x(),m.y(),m.z(),Component.literal(m.name()),tr(m.status()));
            radius[0] = d;
          }
      });
    }
    if (best[0] != null) { selected = best[0]; return; }
    var hit = ground(mx, my);
    if (hit == null) {
      double x = camera.worldX(mx, my, camera.y, width, height);
      double z = camera.worldZ(mx, my, camera.y, width, height);
      selected = new Pick((int)Math.floor(x), (int)Math.floor(camera.y), (int)Math.floor(z),
          x, camera.y, z, tr("unknown"), Component.empty());
      return;
    }
    String source = switch (hit.tile().source[hit.column()]) {
      case AtlasTile.EXPLORED -> "explored";
      case AtlasTile.SEED -> "seed";
      default -> "grid";
    };
    selected = new Pick(hit.x(), (int)Math.ceil(hit.height()) - 1, hit.z(),
        camera.worldX(mx, my, hit.height(), width, height), hit.height(),
        camera.worldZ(mx, my, hit.height(), width, height), tr(source),
        tr("precision", hit.tile().precision[hit.column()]));
  }

  @Override public boolean mouseClicked(MouseButtonEvent e, boolean twice) {
    if (super.mouseClicked(e,twice)) { return true; }
    if (e.button() == InputConstants.MOUSE_BUTTON_LEFT
        || (e.button() == InputConstants.MOUSE_BUTTON_RIGHT && !camera.overhead)) {
      dragging = e.button(); downX = e.x(); downY = e.y(); moved = false;
      return true;
    }
    return false;
  }

  @Override public boolean mouseDragged(MouseButtonEvent e, double dx, double dy) {
    if (dragging != e.button()) { return super.mouseDragged(e,dx,dy); }
    if (!moved) {
      dx = e.x() - downX;
      dy = e.y() - downY;
      if (Math.hypot(dx, dy) <= 2) { return true; }
      moved = true;
      if (dragging == InputConstants.MOUSE_BUTTON_RIGHT) { anchorCenter(); }
    }
    if (dragging == InputConstants.MOUSE_BUTTON_LEFT) { centerOnSurface = false; camera.pan(dx,dy); }
    else if (!camera.overhead) {
      camera.yaw -= dx * .012;
      camera.pitch = Math.clamp(camera.pitch + dy * .009, AtlasCamera.MIN_PITCH, Math.toRadians(80));
    }
    return true;
  }

  @Override public boolean mouseReleased(MouseButtonEvent e) {
    if (dragging == e.button()) {
      if (dragging == InputConstants.MOUSE_BUTTON_LEFT && !moved) { select(e.x(),e.y()); }
      dragging = -1; return true;
    }
    return super.mouseReleased(e);
  }

  @Override public boolean mouseScrolled(double x, double y, double dx, double dy) {
    var hit = ground(x,y);
    centerOnSurface = false;
    camera.zoom(dy,x,y,hit == null ? camera.y : hit.height(),width,height);
    return true;
  }

  @Override public boolean keyPressed(KeyEvent e) {
    if (e.key() == com.mojang.blaze3d.platform.InputConstants.KEY_V) { switchView(); return true; }
    return super.keyPressed(e);
  }

  @Override public boolean isPauseScreen() { return false; }
  @Override public void removed() { scene.close(); super.removed(); }
  @Override public void onMapAccessRevoked() { ClientMapAccessGuard.notifyDenied(minecraft); }
}
