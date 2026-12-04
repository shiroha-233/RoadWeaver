package net.shiroha233.roadweaver.mixin;

import net.neoforged.fml.loading.LoadingModList;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;
import org.spongepowered.asm.util.Annotations;

import java.util.List;
import java.util.Set;

/**
 * Mixin 配置插件，用于条件加载可选模组的 Mixin。
 * <p>
 * 当目标模组（如 DynamicTrees）未安装时，跳过对应的 Mixin，避免类加载失败。
 * </p>
 * <p>
 * 注意：MixinConfigPlugin 在 Mixin 子系统启动时非常早期就被加载，
 * 此时 ModList 还未初始化，只能使用 LoadingModList。
 * </p>
 */
public class MixinConfigPlugin implements IMixinConfigPlugin {

    @Override
    public void onLoad(String mixinPackage) {}

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.endsWith(".TectonicFluidPickerMixin")) {
            return isModLoaded("tectonic");
        }
        if (mixinClassName.contains("DynamicTree")) {
            return isModLoaded("dynamictrees");
        }

        if (mixinClassName.contains("TreeFromStructureNBTFeatureMixin")) {
            return isModLoaded("ohthetreesyoullgrow");
        }

        if (mixinClassName.contains("RTFTemplateFeatureMixin") ||
            mixinClassName.contains("RTFBushFeatureMixin")) {
            return isModLoaded("reterraforged");
        }

        return true;
    }

    /**
     * 检查模组是否已加载。
     * <p>
     * 在 Mixin 加载阶段，ModList 还未初始化，只能使用 LoadingModList。
     * </p>
     */
    private boolean isModLoaded(String modid) {
        LoadingModList loadingModList = LoadingModList.get();
        if (loadingModList != null) {
            return loadingModList.getModFileById(modid) != null;
        }
        return false;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return List.of();
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

  @Override
  public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName,
      IMixinInfo mixinInfo) {
    if (mixinClassName.endsWith(".TectonicFluidPickerMixin")) {
      captureTectonicFluidPicker(targetClass);
    }
  }

  private static void captureTectonicFluidPicker(ClassNode target) {
    for (var method : target.methods) {
      if (!method.name.endsWith("$tectonic$fixLavaLevel")) {
        continue;
      }
      var origin = Annotations.getVisible(method, MixinMerged.class);
      if (origin == null || !"dev.worldgen.tectonic.mixin.NoiseBasedChunkGeneratorMixin"
          .equals(Annotations.getValue(origin, "mixin"))) {
        continue;
      }
      for (var instruction : method.instructions.toArray()) {
        if (instruction instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
            && field.owner.equals(target.name) && field.name.equals("globalFluidPicker")
            && field.desc.equals("Ljava/util/function/Supplier;")) {
          var capture = new InsnList();
          capture.add(new VarInsnNode(Opcodes.ALOAD, 0));
          capture.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, target.name,
              "roadweaver$captureTectonicPicker", "()V", false));
          method.instructions.insert(field, capture);
        }
      }
    }
  }
}

