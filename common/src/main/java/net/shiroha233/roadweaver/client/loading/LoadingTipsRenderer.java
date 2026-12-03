package net.shiroha233.roadweaver.client.loading;

import dev.architectury.platform.Platform;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;

/**
 * 世界加载界面 Tips 渲染器
 */
public final class LoadingTipsRenderer {

  private static final long INTERVAL_MILLIS = 3000L;
  private static final String TECTONIC_MOD_ID = "tectonic";
  private static final int TOP_WARNING_Y = 10;
  private static final int TOP_WARNING_PADDING_X = 6;
  private static final int TOP_WARNING_PADDING_Y = 4;
  private static final int TOP_WARNING_BG = 0x90000000;
  private static final int TOP_WARNING_COLOR = 0xFFF6D365;
  private static final Component TECTONIC_WARNING =
      Component.translatable("tip.roadweaver.loading.tectonic");
  private static final Component SEED_PREDICTION_WARNING =
      Component.translatable("tip.roadweaver.loading.seed_prediction");

  private static final List<String> TIP_KEYS = List.of(
      "tip.roadweaver.loading.1",
      "tip.roadweaver.loading.2",
      "tip.roadweaver.loading.3",
      "tip.roadweaver.loading.4",
      "tip.roadweaver.loading.5");

  private static int currentIndex = 0;
  private static long lastSwitchTimeMillis = 0L;

  private LoadingTipsRenderer() {
  }

  public static void render(GuiGraphicsExtractor graphics) {
    Minecraft mc = Minecraft.getInstance();
    if (mc == null) {
      return;
    }
    if (TIP_KEYS.isEmpty()) {
      return;
    }

    ModConfig config = ConfigService.get();
    if (config != null && !config.client().loadingTipsEnabled()) {
      return;
    }

    renderWarnings(graphics, mc, config);

    long now = System.currentTimeMillis();
    if (lastSwitchTimeMillis == 0L) {
      lastSwitchTimeMillis = now;
    }
    if (now - lastSwitchTimeMillis >= INTERVAL_MILLIS) {
      lastSwitchTimeMillis = now;
      currentIndex = (currentIndex + 1) % TIP_KEYS.size();
    }

    if (currentIndex >= TIP_KEYS.size()) {
      currentIndex = 0;
    }
    Component tip = currentIndex == 0
        ? Component.translatable(TIP_KEYS.get(currentIndex),
            OpenMapKeyTextBridge.getDisplayText())
        : Component.translatable(TIP_KEYS.get(currentIndex));

    var font = mc.font;
    int sw = mc.getWindow().getGuiScaledWidth();
    int sh = mc.getWindow().getGuiScaledHeight();

    int marginX = 6;
    int marginY = 6;
    int x = sw - font.width(tip) - marginX;
    int y = sh - font.lineHeight - marginY;

    graphics.text(font, tip, x, y, 0xFFFFFF, false);
  }

  public static void reset() {
    currentIndex = 0;
    lastSwitchTimeMillis = 0L;
  }

  private static void renderWarnings(
      GuiGraphicsExtractor graphics, Minecraft mc, ModConfig config) {
    int width = mc.getWindow().getGuiScaledWidth();
    int y = TOP_WARNING_Y;
    if (Platform.getOptionalMod(TECTONIC_MOD_ID).isPresent()) {
      y = renderWarning(graphics, mc.font, TECTONIC_WARNING, width, y);
    }
    if (config != null && mc.hasSingleplayerServer() && config.experimental().enabled()) {
      renderWarning(graphics, mc.font, SEED_PREDICTION_WARNING, width, y);
    }
  }

  private static int renderWarning(
      GuiGraphicsExtractor graphics, Font font, Component warning, int width, int y) {
    int maxTextWidth = Math.max(1, width - 4 * TOP_WARNING_PADDING_X);
    int textWidth = font.width(warning);
    var lines = textWidth > maxTextWidth ? font.split(warning, maxTextWidth) : null;
    int lineCount = lines == null ? 1 : lines.size();
    int centerX = width / 2;
    int halfWidth = (Math.min(textWidth, maxTextWidth) + 1) / 2 + TOP_WARNING_PADDING_X;
    int bottom = y + lineCount * font.lineHeight + TOP_WARNING_PADDING_Y;
    graphics.fill(centerX - halfWidth, y - TOP_WARNING_PADDING_Y,
        centerX + halfWidth, bottom, TOP_WARNING_BG);
    if (lines == null) {
      graphics.centeredText(font, warning, centerX, y, TOP_WARNING_COLOR);
    } else {
      for (var line : lines) {
        graphics.centeredText(font, line, centerX, y, TOP_WARNING_COLOR);
        y += font.lineHeight;
      }
    }
    return bottom + 2 * TOP_WARNING_PADDING_Y;
  }
}

