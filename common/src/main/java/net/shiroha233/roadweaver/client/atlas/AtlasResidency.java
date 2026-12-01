package net.shiroha233.roadweaver.client.atlas;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.shiroha233.roadweaver.map.atlas.AtlasTile;

/** 保留视口内的几何，按预算淘汰离开视口最久的网格。 */
final class AtlasResidency<T> {
  private record Entry<T>(T value, long bytes) {}

  private final Map<AtlasTile.Key, Entry<T>> entries = new LinkedHashMap<>();
  private final long historyBytes;
  private final int historyCount;
  private final Consumer<T> release;

  AtlasResidency(long historyBytes, int historyCount, Consumer<T> release) {
    this.historyBytes = historyBytes;
    this.historyCount = historyCount;
    this.release = release;
  }

  boolean contains(AtlasTile.Key key) {
    return entries.containsKey(key);
  }

  void forEach(Consumer<T> sink) {
    for (var entry : entries.values()) {
      sink.accept(entry.value());
    }
  }

  void add(AtlasTile.Key key, T value, long size) {
    entries.put(key, new Entry<>(value, size));
  }

  void trim(Predicate<AtlasTile.Key> visible) {
    long bytes = 0;
    int count = 0;
    for (var entry : entries.entrySet()) {
      if (!visible.test(entry.getKey())) {
        bytes += entry.getValue().bytes();
        count++;
      }
    }
    var history = entries.entrySet().iterator();
    while ((bytes > historyBytes || count > historyCount) && history.hasNext()) {
      var entry = history.next();
      if (!visible.test(entry.getKey())) {
        bytes -= entry.getValue().bytes();
        count--;
        history.remove();
        release.accept(entry.getValue().value());
      }
    }
  }

  void remove(AtlasTile.Key key) {
    var removed = entries.remove(key);
    if (removed != null) {
      release.accept(removed.value());
    }
  }

  void clear() {
    forEach(release);
    entries.clear();
  }
}

