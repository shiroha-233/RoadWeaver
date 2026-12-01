package net.shiroha233.roadweaver.client.atlas;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.client.ConfigScreenFactory;
import net.shiroha233.roadweaver.client.map.ClientMapAccessGuard;
import net.shiroha233.roadweaver.client.map.RevocableMapScreen;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;
import net.shiroha233.roadweaver.network.payload.AtlasPackets;
import net.shiroha233.roadweaver.network.platform.ClientNetBridge;

/** 主世界的沙盘、俯视地图与结构传送交互。 */
public final class AtlasScreen extends Screen implements RevocableMapScreen {
  private static final Identifier POPUP_BACKGROUND =
      Identifier.withDefaultNamespace("popup/background");
  private static final Component SETTINGS_TITLE = tr("settings");
  private static final Component HINT_3D = tr("hint3d");
  private static final Component HINT_2D = tr("hint2d");
  private static final Component TELEPORT_TITLE =
      Component.translatable("gui.roadweaver.map.panel.details.teleport");
  private static final Component STRUCTURE_MENU_HINT = tr("structure_menu_hint");
  private static final Component TELEPORT_HERE =
      Component.translatable("gui.roadweaver.map.menu.teleport");
  private static final Component TELEPORT_PENDING = tr("teleport_pending");
  private static final int MIN_BUTTON_WIDTH = 46;
  private static final int BUTTON_HEIGHT = 20;
  private static final int BUTTON_GAP = 4;
  private static final int FOOTER_PADDING = 2;
  private static final int STATUS_MARGIN = 6;
  private static final int PANEL_SIZE = 148;
  private static final int MENU_PADDING = 4;
  private static final int DRAG_THRESHOLD = 2;

  private static int nextTeleportSequence;
  private static AtlasPackets.TeleportRequest pendingTeleport;
  private static SystemToast.SystemToastId teleportToast = new SystemToast.SystemToastId();

  private final AtlasCamera camera = new AtlasCamera();
  private final AtlasStructureOverlay structures = new AtlasStructureOverlay(camera);
  private final ClientLevel level;
  private final Button[] toolbar = new Button[6];
  private AtlasScene scene;
  private Button view;
  private Button roads;
  private Button places;
  private boolean showRoads = true;
  private boolean showPlaces = true;
  private boolean settingsOpen;
  private int footerTop;
  private int toolbarLeft;
  private int selectionInfoRight;
  private boolean initialized;
  private boolean centerOnSurface;
  private double downX;
  private double downY;
  private int dragging = -1;
  private boolean moved;
  private AtlasTile.Marker pressedStructure;
  private Button structureMenu;
  private AtlasPackets.TeleportRequest lastTeleport;
  private Pick selected;

  private record Pick(int x, int y, int z, double pinX, double pinY, double pinZ,
                      Component name, Component status, AtlasTile.Marker structure) {
    Pick(int x, int y, int z, double pinX, double pinY, double pinZ,
        Component name, Component status) {
      this(x, y, z, pinX, pinY, pinZ, name, status, null);
    }

    Pick(AtlasTile.Marker marker) {
      this(marker.x(), marker.y(), marker.z(), marker.x(), marker.y(), marker.z(),
          Component.literal(marker.name()), tr(marker.status()), marker);
    }
  }

  /** 创建当前世界的地图界面。 */
  public AtlasScreen() {
    super(tr("title"));
    level = minecraft.level;
  }

  public static void receive(AtlasPackets.Part p) {
    if (Minecraft.getInstance().gui.screen() instanceof AtlasScreen screen
        && screen.scene != null && screen.canUseMap()) {
      screen.scene.accept(p);
    }
  }

  public static void receive(AtlasPackets.Coverage p) {
    if (Minecraft.getInstance().gui.screen() instanceof AtlasScreen screen
        && screen.scene != null && screen.canUseMap()) {
      screen.scene.accept(p);
    }
  }

  /** 接收当前连接发起的传送回执，包括地图关闭后收到的回执。 */
  public static void receive(AtlasPackets.TeleportResult result) {
    final var request = pendingTeleport;
    if (request != null && request.seq() == result.seq()) {
      finishTeleport(Minecraft.getInstance(), request, result);
    }
  }

  /** 在连接切换时清除传送请求与提示。 */
  public static void resetTeleport(Minecraft client) {
    pendingTeleport = null;
    hideTeleportMessage(client);
  }

  private static Component tr(String key, Object... args) {
    return Component.translatable("gui.roadweaver.atlas." + key, args);
  }

  @Override
  public void added() {
    if (canUseMap()) {
      scene = new AtlasScene();
    }
  }

  private boolean canUseMap() {
    return level != null && minecraft.level == level && level.dimension() == Level.OVERWORLD
        && ClientMapAccessGuard.isAllowedOrUnknown();
  }

  @Override
  protected void init() {
    closeStructureMenu();
    pressedStructure = null;
    structures.clear();
    if (scene != null && !initialized) {
      center();
      initialized = true;
    }
    camera.resize(width, height);
    buildToolbar();
    if (settingsOpen) {
      buildSettings();
    } else {
      for (Button button : toolbar) {
        addRenderableWidget(button);
      }
    }
  }

  private void buildToolbar() {
    view = button(tr(camera.overhead ? "to3d" : "to2d"), this::switchView);
    roads = button(layer("roads", showRoads), () -> setShowRoads(!showRoads));
    places = button(layer("places", showPlaces), () -> setShowPlaces(!showPlaces));
    toolbar[0] = view;
    toolbar[1] = button(tr("center"), this::center);
    toolbar[2] = roads;
    toolbar[3] = places;
    toolbar[4] = button(SETTINGS_TITLE, () -> setSettingsOpen(true));
    toolbar[5] = button(tr("mod_settings"), this::openModSettings);

    int preferredWidth = MIN_BUTTON_WIDTH;
    for (Button button : toolbar) {
      preferredWidth = Math.max(preferredWidth, font.width(button.getMessage()) + 12);
    }
    int singleRowWidth = toolbar.length * (preferredWidth + BUTTON_GAP) - BUTTON_GAP;
    int columns = width - 2 * FOOTER_PADDING >= singleRowWidth ? toolbar.length : 3;
    int buttonWidth = Math.min(preferredWidth,
        (width - 2 * FOOTER_PADDING - (columns - 1) * BUTTON_GAP) / columns);
    int toolbarWidth = columns * (buttonWidth + BUTTON_GAP) - BUTTON_GAP;
    toolbarLeft = (width - toolbarWidth) / 2;
    int toolbarHeight = (toolbar.length / columns) * (BUTTON_HEIGHT + BUTTON_GAP) - BUTTON_GAP;
    footerTop = height - toolbarHeight - 2 * FOOTER_PADDING;
    for (int index = 0; index < toolbar.length; index++) {
      int x = toolbarLeft + index % columns * (buttonWidth + BUTTON_GAP);
      int y = footerTop + FOOTER_PADDING + index / columns * (BUTTON_HEIGHT + BUTTON_GAP);
      toolbar[index].setRectangle(buttonWidth, BUTTON_HEIGHT, x, y);
    }
  }

  private void buildSettings() {
    int x = (width - PANEL_SIZE) / 2 + 14;
    int y = (height - PANEL_SIZE) / 2;
    int optionWidth = PANEL_SIZE - 28;
    addRenderableWidget(CycleButton.builder(
            overhead -> tr(overhead ? "to2d" : "to3d"), camera.overhead)
        .withValues(false, true)
        .create(x, y + 28, optionWidth, BUTTON_HEIGHT, tr("view"),
            (button, overhead) -> setOverhead(overhead)));
    addRenderableWidget(CycleButton.onOffBuilder(showRoads)
        .create(x, y + 52, optionWidth, BUTTON_HEIGHT, tr("roads"),
            (button, enabled) -> setShowRoads(enabled)));
    addRenderableWidget(CycleButton.onOffBuilder(showPlaces)
        .create(x, y + 76, optionWidth, BUTTON_HEIGHT, tr("places"),
            (button, enabled) -> setShowPlaces(enabled)));
    addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> setSettingsOpen(false))
        .bounds(x, y + 112, optionWidth, BUTTON_HEIGHT).build());
  }

  private void openModSettings() {
    if (canUseMap()) {
      minecraft.gui.setScreen(ConfigScreenFactory.createConfigScreen(this));
    }
  }

  private void setSettingsOpen(boolean open) {
    settingsOpen = open;
    dragging = -1;
    pressedStructure = null;
    rebuildWidgets();
    scheduleNarration();
  }

  private void setShowRoads(boolean enabled) {
    showRoads = enabled;
    roads.setMessage(layer("roads", enabled));
  }

  private void setShowPlaces(boolean enabled) {
    showPlaces = enabled;
    places.setMessage(layer("places", enabled));
    if (!enabled) {
      closeStructureMenu();
      pressedStructure = null;
      structures.clear();
      if (selected != null && selected.structure() != null) {
        selected = null;
      }
    }
  }

  @Override
  public Component getNarrationMessage() {
    return settingsOpen ? SETTINGS_TITLE : super.getNarrationMessage();
  }

  @Override
  public void onClose() {
    if (settingsOpen) {
      setSettingsOpen(false);
    } else {
      super.onClose();
    }
  }

  private static Component layer(String name, boolean enabled) {
    return tr(enabled ? "layer_on" : "layer_off", tr(name));
  }

  private static Button button(Component text, Runnable action) {
    return Button.builder(text, ignored -> action.run()).build();
  }

  private void center() {
    camera.cancelZoom();
    if (minecraft.player != null) {
      camera.x = minecraft.player.getX();
      camera.y = minecraft.player.getY();
      camera.z = minecraft.player.getZ();
      centerOnSurface = camera.overhead;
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
    setOverhead(!camera.overhead);
  }

  private void setOverhead(boolean overhead) {
    if (camera.overhead == overhead) {
      return;
    }
    closeStructureMenu();
    camera.cancelZoom();
    anchorCenter();
    camera.overhead = overhead;
    pressedStructure = null;
    structures.clear();
    view.setMessage(tr(camera.overhead ? "to3d" : "to2d"));
  }

  @Override
  public void tick() {
    if (!canUseMap() || scene == null) {
      minecraft.gui.setScreen(null);
      return;
    }
    alignToSurface();
    scene.tick();
  }

  @Override
  public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float partial) {
    if (!canUseMap() || scene == null) {
      return;
    }
    camera.advanceZoom(System.nanoTime());
    float worldPartial = minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false);
    scene.render(g, minecraft, camera, width, height, footerTop, showRoads, showPlaces,
        level.getMinY(), level.getMaxY() + 1, worldPartial);
    g.nextStratum();
    if (showPlaces) {
      structures.extract(g, scene, width, height, footerTop);
    }
    selectionInfoRight = 0;
    if (selected != null) {
      if (selected.structure() != null) {
        structures.outline(g, selected.structure());
      } else {
        int x = sx(selected.pinX, selected.pinZ);
        int y = sy(selected.pinX, selected.pinY, selected.pinZ);
        g.outline(x - 5, y - 5, 11, 11, 0xffffedbb);
      }
      Component info = tr("selection", selected.name, selected.x, selected.y, selected.z,
          selected.status);
      selectionInfoRight = Math.min(width - 6, 14 + font.width(info));
      g.fill(6, footerTop - 17, selectionInfoRight, footerTop - 3, 0xe421302e);
      g.enableScissor(6, footerTop - 17, selectionInfoRight - 4, footerTop - 3);
      g.text(font, info, 10, footerTop - 14, 0xffffedcf, false);
      g.disableScissor();
    }
    extractFooter(g);
    if (settingsOpen) {
      for (Button button : toolbar) {
        button.extractRenderState(g, -1, -1, partial);
      }
      g.nextStratum();
      extractTransparentBackground(g);
      g.nextStratum();
      int x = (width - PANEL_SIZE) / 2;
      int y = (height - PANEL_SIZE) / 2;
      g.blitSprite(RenderPipelines.GUI_TEXTURED, POPUP_BACKGROUND, x, y,
          PANEL_SIZE, PANEL_SIZE);
      g.centeredText(font, SETTINGS_TITLE, width / 2, y + 13, 0xffffffff);
    }
    final boolean menuOpen = structureMenu != null;
    super.extractRenderState(g, menuOpen ? -1 : mx, menuOpen ? -1 : my, partial);
    if (menuOpen) {
      g.nextStratum();
      g.blitSprite(RenderPipelines.GUI_TEXTURED, POPUP_BACKGROUND,
          structureMenu.getX() - MENU_PADDING, structureMenu.getY() - MENU_PADDING,
          structureMenu.getWidth() + 2 * MENU_PADDING,
          structureMenu.getHeight() + 2 * MENU_PADDING);
      structureMenu.extractRenderState(g, mx, my, partial);
    } else if (dragging == -1 && structureMenuTargetAt(mx, my) != null) {
      g.setTooltipForNextFrame(font, STRUCTURE_MENU_HINT, mx, my);
    }
  }

  private void extractFooter(GuiGraphicsExtractor g) {
    g.fill(0, footerTop, width, height, 0xf0101010);
    g.fill(0, footerTop, width, footerTop + 1, 0xff333333);
    Component hint = camera.overhead ? HINT_2D : HINT_3D;
    Component pos = tr("position", (int) Math.floor(camera.x), (int) Math.floor(camera.z));
    int posWidth = font.width(pos);
    int statusY = (footerTop + height - font.lineHeight) / 2 + 1;
    int statusWidth = toolbarLeft - 2 * STATUS_MARGIN;
    if (font.width(hint) <= statusWidth) {
      g.text(font, hint, STATUS_MARGIN, statusY, 0xffdce6da, false);
    }
    if (posWidth <= statusWidth) {
      g.text(font, pos, width - STATUS_MARGIN - posWidth, statusY, 0xffb8cec3, false);
    }
  }

  private int sx(double x, double z) { return (int)Math.round(camera.screenX(x,z,width)); }
  private int sy(double x, double y, double z) {
    return (int)Math.round(camera.screenY(x,y,z,height));
  }

  private AtlasCamera.Hit ground(double sx, double sy) {
    return camera.ground(sx, sy, width, height, level.getMinY(), level.getMaxY() + 1, scene::at);
  }

  private AtlasTile.Marker structureMenuTargetAt(double x, double y) {
    if (camera.overhead || settingsOpen || !showPlaces
        || (x >= 6 && x < selectionInfoRight && y >= footerTop - 17 && y < footerTop - 3)) {
      return null;
    }
    return structures.pick(x, y);
  }

  private void openStructureMenu(AtlasTile.Marker marker, double mouseX, double mouseY) {
    final int menuWidth = Math.min(width, font.width(TELEPORT_HERE) + 12 + 2 * MENU_PADDING);
    final int menuHeight = BUTTON_HEIGHT + 2 * MENU_PADDING;
    if (menuWidth <= 2 * MENU_PADDING || footerTop < menuHeight) {
      return;
    }
    int x = (int) mouseX + MENU_PADDING;
    int y = (int) mouseY + MENU_PADDING;
    if (x + menuWidth > width) {
      x = Math.max(0, (int) mouseX - MENU_PADDING - menuWidth);
    }
    if (y + menuHeight > footerTop) {
      y = Math.max(0, (int) mouseY - MENU_PADDING - menuHeight);
    }
    camera.cancelZoom();
    setDragging(false);
    structureMenu = addWidget(Button.builder(TELEPORT_HERE, button -> {
      closeStructureMenu();
      requestTeleport(marker);
    }).bounds(x + MENU_PADDING, y + MENU_PADDING,
        menuWidth - 2 * MENU_PADDING, BUTTON_HEIGHT).build());
    setInitialFocus(structureMenu);
    scheduleNarration();
  }

  private void closeStructureMenu() {
    if (structureMenu != null) {
      removeWidget(structureMenu);
      structureMenu = null;
    }
  }

  private void requestTeleport(AtlasTile.Marker marker) {
    if (!canUseMap() || minecraft.player == null) {
      return;
    }
    if (pendingTeleport != null) {
      showTeleportMessage(minecraft, TELEPORT_PENDING);
      return;
    }
    final var request = new AtlasPackets.TeleportRequest(
        ++nextTeleportSequence, marker.x(), marker.z());
    pendingTeleport = request;
    if (ClientNetBridge.requestAtlasTeleport(request)) {
      lastTeleport = request;
      showTeleportMessage(minecraft, TELEPORT_PENDING);
    } else {
      pendingTeleport = null;
      showTeleportMessage(minecraft, tr("teleport_unavailable"));
    }
  }

  private static void finishTeleport(Minecraft client, AtlasPackets.TeleportRequest request,
      AtlasPackets.TeleportResult result) {
    pendingTeleport = null;
    if (result.status() == AtlasPackets.TeleportStatus.SUCCESS) {
      hideTeleportMessage(client);
      if (client.gui.screen() instanceof AtlasScreen screen && screen.lastTeleport == request) {
        client.gui.setScreen(null);
      }
      if (client.player != null) {
        client.player.sendOverlayMessage(Component.translatable(
            "gui.roadweaver.map.teleport.success_pos", result.x(), result.y(), result.z()));
      }
      return;
    }
    showTeleportMessage(client, switch (result.status()) {
      case DENIED -> Component.translatable("gui.roadweaver.map.teleport.denied");
      case INVALID_TARGET -> tr("teleport_invalid_target");
      case LOAD_FAILED -> tr("teleport_load_failed");
      case UNSAFE_LANDING -> tr("teleport_unsafe_landing");
      case BUSY -> tr("teleport_busy");
      default -> tr("teleport_unavailable");
    });
  }

  private static void showTeleportMessage(Minecraft client, Component message) {
    SystemToast.addOrUpdate(client.gui.toastManager(), teleportToast, TELEPORT_TITLE, message);
  }

  private static void hideTeleportMessage(Minecraft client) {
    SystemToast.forceHide(client.gui.toastManager(), teleportToast);
    teleportToast = new SystemToast.SystemToastId();
  }

  private void select(double mx, double my) {
    AtlasTile.Marker marker = showPlaces ? structures.pick(mx, my) : null;
    if (marker != null) {
      selected = new Pick(marker);
      return;
    }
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
    if (best[0] != null) { selected = best[0]; return; }
    var hit = ground(mx, my);
    if (hit == null) {
      double x = camera.worldX(mx, my, camera.y, width, height);
      double z = camera.worldZ(mx, my, camera.y, width, height);
      selected = new Pick((int) Math.floor(x), (int) Math.floor(camera.y), (int) Math.floor(z),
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

  @Override
  public boolean mouseClicked(MouseButtonEvent e, boolean twice) {
    if (scene == null) {
      return false;
    }
    if (structureMenu != null) {
      if (e.x() >= structureMenu.getX() - MENU_PADDING
          && e.x() < structureMenu.getRight() + MENU_PADDING
          && e.y() >= structureMenu.getY() - MENU_PADDING
          && e.y() < structureMenu.getBottom() + MENU_PADDING) {
        structureMenu.mouseClicked(e, twice);
      } else {
        closeStructureMenu();
      }
      return true;
    }
    boolean wasSettingsOpen = settingsOpen;
    if (super.mouseClicked(e, twice)) {
      if (wasSettingsOpen != settingsOpen) {
        clearFocus();
        setDragging(false);
      }
      return true;
    }
    if (settingsOpen || e.y() >= footerTop) {
      return true;
    }
    final boolean right = e.button() == InputConstants.MOUSE_BUTTON_RIGHT;
    if (e.button() == InputConstants.MOUSE_BUTTON_LEFT || (right && !camera.overhead)) {
      dragging = e.button();
      downX = e.x();
      downY = e.y();
      moved = false;
      pressedStructure = right ? structureMenuTargetAt(downX, downY) : null;
      return true;
    }
    return false;
  }

  @Override public boolean mouseDragged(MouseButtonEvent e, double dx, double dy) {
    if (dragging != e.button()) { return super.mouseDragged(e,dx,dy); }
    if (!moved) {
      dx = e.x() - downX;
      dy = e.y() - downY;
      if (Math.hypot(dx, dy) <= DRAG_THRESHOLD) {
        return true;
      }
      moved = true;
      pressedStructure = null;
      if (dragging == InputConstants.MOUSE_BUTTON_RIGHT) {
        camera.cancelZoom();
        anchorCenter();
      }
    }
    if (dragging == InputConstants.MOUSE_BUTTON_LEFT) { centerOnSurface = false; camera.pan(dx,dy); }
    else if (!camera.overhead) {
      camera.yaw -= dx * .012;
      camera.pitch = Math.clamp(camera.pitch + dy * .009, AtlasCamera.MIN_PITCH, Math.toRadians(80));
    }
    return true;
  }

  @Override
  public boolean mouseReleased(MouseButtonEvent e) {
    if (dragging != e.button()) {
      return super.mouseReleased(e);
    }
    final AtlasTile.Marker pressed = pressedStructure;
    pressedStructure = null;
    dragging = -1;
    if (!moved && e.y() < footerTop) {
      if (e.button() == InputConstants.MOUSE_BUTTON_LEFT) {
        select(e.x(), e.y());
      } else if (pressed != null && Math.hypot(e.x() - downX, e.y() - downY) <= DRAG_THRESHOLD) {
        final AtlasTile.Marker released = structureMenuTargetAt(e.x(), e.y());
        if (released != null && pressed.x() == released.x() && pressed.z() == released.z()) {
          openStructureMenu(released, e.x(), e.y());
        }
      }
    }
    return true;
  }

  @Override
  public boolean mouseScrolled(double x, double y, double dx, double dy) {
    if (structureMenu != null) {
      return true;
    }
    if (scene == null || settingsOpen || y >= footerTop) {
      return super.mouseScrolled(x, y, dx, dy);
    }
    var hit = ground(x,y);
    centerOnSurface = false;
    camera.zoomSmooth(dy, x, y, hit == null ? camera.y : hit.height(), width, height);
    return true;
  }

  @Override
  public boolean keyPressed(KeyEvent e) {
    if (scene != null && !settingsOpen && e.key() == InputConstants.KEY_V) {
      switchView();
      return true;
    }
    if (structureMenu != null) {
      if (e.isEscape()) {
        closeStructureMenu();
      } else {
        structureMenu.keyPressed(e);
      }
      return true;
    }
    return super.keyPressed(e);
  }

  @Override public boolean isPauseScreen() { return false; }

  @Override
  public void removed() {
    closeStructureMenu();
    dragging = -1;
    pressedStructure = null;
    structures.clear();
    if (scene != null) {
      scene.close();
      scene = null;
    }
    super.removed();
  }

  @Override public void onMapAccessRevoked() { ClientMapAccessGuard.notifyDenied(minecraft); }
}

