package net.shiroha233.roadweaver.map.atlas;

/** 地图瓦片的水平采样间距。 */
public enum AtlasLod {
  FULL(1, 0),
  FOUR(4, 768),
  EIGHT(8, 3_072),
  SIXTEEN(16, 6_144);

  private static final AtlasLod[] LEVELS = values();

  private final int step;
  private final int transitionSpan;

  AtlasLod(int step, int transitionSpan) {
    this.step = step;
    this.transitionSpan = transitionSpan;
  }

  /** 返回一个采样单元的世界边长。 */
  public int step() {
    return step;
  }

  /** 返回瓦片主体的世界边长。 */
  public int span() {
    return AtlasTile.SIZE * step;
  }

  /** 将协议中的采样间距转换为档位。 */
  public static AtlasLod ofStep(int step) {
    return switch (step) {
      case 1 -> FULL;
      case 4 -> FOUR;
      case 8 -> EIGHT;
      case 16 -> SIXTEEN;
      default -> throw new IllegalArgumentException("无效地图采样间距 " + step);
    };
  }

  /** 按可见世界跨度切换档位，在各分界保留百分之十的滞回。 */
  public static AtlasLod select(double span, AtlasLod previous) {
    int index = previous.ordinal();
    while (index + 1 < LEVELS.length && span >= LEVELS[index + 1].transitionSpan * 1.1) {
      index++;
    }
    while (index > 0 && span < LEVELS[index].transitionSpan * .9) {
      index--;
    }
    return LEVELS[index];
  }
}

