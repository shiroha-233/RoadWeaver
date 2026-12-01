package net.shiroha233.roadweaver.client.atlas;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.DynamicGpuData;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/** 将相机下的世界坐标网格绘制到各自的颜色和深度图层。 */
final class AtlasCanvas implements AutoCloseable {
  private static final Optional<Vector4fc> BACKGROUND =
      Optional.of(new Vector4f(.108f, .155f, .169f, 1));
  private static final Optional<Vector4fc> TRANSPARENT = Optional.of(new Vector4f());
  private TextureTarget terrain;
  private TextureTarget overlays;
  private TextureTarget composite;
  private GpuBuffer roadViewport;
  private DynamicGpuData.Transform[] uniforms = new DynamicGpuData.Transform[0];

  record Draw(GpuBuffer terrain, int faces, int opaque,
              GpuBuffer roads, int instances) implements AutoCloseable {
    @Override
    public void close() {
      if (terrain != null) {
        terrain.close();
      }
      if (roads != null) {
        roads.close();
      }
    }
  }

  boolean resize(int width, int height) {
    if (composite != null && composite.width == width && composite.height == height) {
      return false;
    }
    freeTargets();
    terrain = new TextureTarget("RoadWeaver terrain", width, height, GpuFormat.RGBA8_UNORM,
        GpuFormat.D32_FLOAT);
    overlays = new TextureTarget("RoadWeaver overlays", width, height, GpuFormat.RGBA8_UNORM,
        GpuFormat.D32_FLOAT);
    composite = new TextureTarget("RoadWeaver atlas", width, height, GpuFormat.RGBA8_UNORM, null);
    return true;
  }

  void draw(List<AtlasScene.Slot> batch, AtlasCamera camera, int width, int height,
            boolean roads, boolean clear) {
    if (!clear && batch.isEmpty()) {
      return;
    }
    if (uniforms.length != batch.size()) {
      uniforms = new DynamicGpuData.Transform[batch.size()];
    }
    for (int i = 0; i < batch.size(); i++) {
      uniforms[i] = batch.get(i).transform(camera, width, height);
    }
    var transforms = batch.isEmpty() ? null : RenderSystem.getDynamicUniforms()
        .writeTransforms(uniforms);
    var encoder = RenderSystem.getDevice().createCommandEncoder();
    if (roads && !batch.isEmpty()) {
      writeViewport(encoder, camera, width, height);
    }
    var depth = clear ? OptionalDouble.of(1) : OptionalDouble.empty();
    for (int phase = 0; phase < 2; phase++) {
      boolean solid = phase == 0;
      var target = solid ? terrain : overlays;
      var color = solid ? BACKGROUND : TRANSPARENT;
      try (var pass = encoder.createRenderPass(() -> "RoadWeaver atlas layers",
          target.getColorTextureView(), clear ? color : Optional.empty(),
          target.getDepthTextureView(), depth)) {
        pass.setPipeline(RenderSystem.getCompiledPipeline(AtlasPipeline.TERRAIN));
        for (int i = 0; i < batch.size(); i++) {
          pass.setUniform("DynamicTransforms", transforms[i]);
          for (var draw : batch.get(i).geometry) {
            int start = solid ? 0 : draw.opaque();
            int faces = solid ? draw.opaque() : draw.faces() - start;
            if (faces > 0) {
              long offset = (long) start * AtlasMesh.WORDS_PER_FACE * Integer.BYTES;
              pass.setVertexBuffer(0, draw.terrain().slice(offset, draw.terrain().size() - offset));
              pass.draw(4, faces, 0, 0);
            }
          }
        }
        if (!solid && roads && !batch.isEmpty()) {
          pass.setPipeline(RenderSystem.getCompiledPipeline(AtlasPipeline.ROADS));
          pass.setUniform("AtlasViewport", roadViewport);
          for (int i = 0; i < batch.size(); i++) {
            pass.setUniform("DynamicTransforms", transforms[i]);
            for (var draw : batch.get(i).geometry) {
              if (draw.roads() != null) {
                pass.setVertexBuffer(0, draw.roads().slice());
                pass.draw(4, draw.instances(), 0, 0);
              }
            }
          }
        }
      }
    }
  }

  private void writeViewport(CommandEncoder encoder, AtlasCamera camera, int width, int height) {
    if (roadViewport == null) {
      roadViewport = RenderSystem.getDevice().createBuffer(() -> "RoadWeaver road viewport",
          GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, 16);
    }
    try (var stack = MemoryStack.stackPush()) {
      var bytes = stack.malloc(16);
      bytes.putFloat(width * .5f).putFloat(height * .5f)
          .putFloat((float) camera.scale)
          .putFloat(camera.overhead ? 1 : 0).flip();
      encoder.writeToBuffer(roadViewport.slice(), bytes);
    }
  }

  void composite() {
    var encoder = RenderSystem.getDevice().createCommandEncoder();
    var sampler = RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST);
    try (RenderPass pass = encoder.createRenderPass(() -> "RoadWeaver atlas composite",
        composite.getColorTextureView(), Optional.empty())) {
      pass.setPipeline(RenderSystem.getCompiledPipeline(AtlasPipeline.COMPOSITE));
      pass.setUniform("TerrainColor", terrain.getColorTextureView(), sampler);
      pass.setUniform("TerrainDepth", terrain.getDepthTextureView(), sampler);
      pass.setUniform("OverlayColor", overlays.getColorTextureView(), sampler);
      pass.setUniform("OverlayDepth", overlays.getDepthTextureView(), sampler);
      pass.draw(3, 1, 0, 0);
    }
  }

  void blit(GuiGraphicsExtractor graphics, int width, int height) {
    graphics.blit(composite.getColorTextureView(), RenderSystem.getSamplerCache().getRepeat(
        FilterMode.NEAREST), 0, 0, width, height, 0, 1, 1, 0);
  }

  static GpuBuffer upload(String label, int[] words, int start, int length) {
    if (length == 0) {
      return null;
    }
    var bytes = MemoryUtil.memAlloc(length * Integer.BYTES);
    try {
      bytes.asIntBuffer().put(words, start, length);
      return RenderSystem.getDevice().createBuffer(() -> label, GpuBuffer.USAGE_VERTEX, bytes);
    } finally {
      MemoryUtil.memFree(bytes);
    }
  }

  private void freeTargets() {
    if (composite != null) {
      terrain.destroyBuffers();
      overlays.destroyBuffers();
      composite.destroyBuffers();
      composite = null;
    }

  }

  @Override
  public void close() {
    freeTargets();
    if (roadViewport != null) {
      roadViewport.close();
    }
  }
}

