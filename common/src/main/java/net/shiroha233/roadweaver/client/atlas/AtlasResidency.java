package net.shiroha233.roadweaver.client.atlas;

/** 记录上传途中与已经可绘制的资源字节。 */
final class AtlasResidency {
  private final long limit;
  private long bytes;

  AtlasResidency(long limit) {
    this.limit = limit;
  }

  boolean fits(long incoming) {
    return incoming <= limit - bytes;
  }

  boolean reserve(long incoming) {
    if (!fits(incoming)) {
      return false;
    }
    bytes += incoming;
    return true;
  }

  void release(long size) {
    bytes -= size;
  }
}

