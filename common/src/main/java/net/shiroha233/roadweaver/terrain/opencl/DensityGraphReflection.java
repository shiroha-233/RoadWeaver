package net.shiroha233.roadweaver.terrain.opencl;

import java.lang.reflect.Field;

final class DensityGraphReflection {
  private DensityGraphReflection() {}

  static Object read(Object owner, String name) {
    for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
      try {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
      } catch (NoSuchFieldException ignored) {
      } catch (ReflectiveOperationException failure) {
        throw new IllegalStateException("Cannot read " + name, failure);
      }
    }
    return null;
  }
}
