package net.shiroha233.roadweaver.client.atlas;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.DynamicGpuData;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/** 绘制地表、道路和跨档位接缝，再以原尺寸送入界面。 */
final class AtlasCanvas implements AutoCloseable {
  private static final Optional<Vector4fc> BACKGROUND =
      Optional.of(new Vector4f(.108f, .155f, .169f, 1));
  private static final Optional<Vector4fc> TRANSPARENT = Optional.of(new Vector4f());
  private final AtlasPlayer player = new AtlasPlayer();
  private TextureTarget terrain;
  private TextureTarget overlays;
  private GpuBuffer roadViewport;
  private CompiledRenderPipeline terrainPipeline;
  private CompiledRenderPipeline roadsPipeline;
  private CompiledRenderPipeline compositePipeline;
  private DynamicGpuData.Transform[] uniforms = new DynamicGpuData.Transform[0];

  record Draw(GpuBuffer terrain, GpuBuffer roads,
              int faces, int opaque, int instances) implements AutoCloseable {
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
    if (overlays != null && terrain.width == width && terrain.height == height) {
      return false;
    }
    freeTargets();
    terrain = new TextureTarget("RoadWeaver terrain", width, height, GpuFormat.RGBA8_UNORM,
        GpuFormat.D32_FLOAT);
    overlays = new TextureTarget("RoadWeaver overlays", width, height, GpuFormat.RGBA8_UNORM,
        GpuFormat.D32_FLOAT);
    return true;
  }

  boolean updatePipelines() {
    var nextTerrain = RenderSystem.getCompiledPipeline(AtlasPipeline.TERRAIN);
    var nextRoads = RenderSystem.getCompiledPipeline(AtlasPipeline.ROADS);
    var nextComposite = RenderSystem.getCompiledPipeline(AtlasPipeline.COMPOSITE);
    boolean changed = terrainPipeline != nextTerrain
        || roadsPipeline != nextRoads || compositePipeline != nextComposite;
    terrainPipeline = nextTerrain;
    roadsPipeline = nextRoads;
    compositePipeline = nextComposite;
    return changed;
  }

  void draw(List<AtlasScene.Slot> batch, AtlasCamera camera, int width, int height,
      boolean roads, Draw seams, DynamicGpuData.Transform seamTransform) {
    int count = batch.size() + (seams == null ? 0 : 1);
    if (uniforms.length != count) {
      uniforms = new DynamicGpuData.Transform[count];
    }
    for (int i = 0; i < batch.size(); i++) {
      uniforms[i] = batch.get(i).transform(camera, width, height);
    }
    if (seams != null) {
      uniforms[count - 1] = seamTransform;
    }
    var transforms = count == 0 ? null
        : RenderSystem.getDynamicUniforms().writeTransforms(uniforms);
    var encoder = RenderSystem.getDevice().createCommandEncoder();
    if (roads && !batch.isEmpty()) {
      writeViewport(encoder, camera, width, height);
    }
    for (int phase = 0; phase < 2; phase++) {
      boolean solid = phase == 0;
      var target = solid ? terrain : overlays;
      var color = solid ? BACKGROUND : TRANSPARENT;
      try (var pass = encoder.createRenderPass(() -> "RoadWeaver atlas layers",
          target.getColorTextureView(), color, target.getDepthTextureView(),
          OptionalDouble.of(1))) {
        pass.setPipeline(terrainPipeline);
        for (int i = 0; i < batch.size(); i++) {
          var slot = batch.get(i);
          if (!slot.key.overlay() && slot.draw != null) {
            pass.setUniform("DynamicTransforms", transforms[i]);
            drawSections(pass, slot, solid);
          }
        }
        if (solid && seams != null) {
          pass.setUniform("DynamicTransforms", transforms[count - 1]);
          drawFaces(pass, seams.terrain(), 0, seams.faces());
        }
        if (!solid && roads && !batch.isEmpty()) {
          pass.setPipeline(roadsPipeline);
          pass.setUniform("AtlasViewport", roadViewport);
          for (int i = 0; i < batch.size(); i++) {
            var draw = batch.get(i).draw;
            if (draw != null && draw.roads() != null) {
              pass.setUniform("DynamicTransforms", transforms[i]);
              pass.setVertexBuffer(0, draw.roads().slice());
              pass.draw(4, draw.instances(), 0, 0);
            }
          }
        }
      }
    }
    blendOverlays(encoder);
  }

  private static void drawSections(RenderPass pass, AtlasScene.Slot slot, boolean solid) {
    Draw draw = slot.draw;
    int parts = slot.sections.length / 2;
    int offset = solid ? 0 : parts;
    for (int start = slot.drawn.nextSetBit(0); start >= 0; ) {
      int end = slot.drawn.nextClearBit(start);
      int from = start == 0 && solid ? 0 : slot.sections[offset + start - 1];
      int to = slot.sections[offset + end - 1];
      drawFaces(pass, draw.terrain(), from, to);
      start = slot.drawn.nextSetBit(end);
    }
  }

  private static void drawFaces(RenderPass pass, GpuBuffer buffer, int from, int to) {
    if (to > from) {
      int stride = AtlasMesh.WORDS_PER_FACE * Integer.BYTES;
      pass.setVertexBuffer(0, buffer.slice((long) from * stride, (long) (to - from) * stride));
      pass.draw(4, to - from, 0, 0);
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

  private void blendOverlays(CommandEncoder encoder) {
    var sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
    try (RenderPass pass = encoder.createRenderPass(() -> "RoadWeaver atlas composite",
        terrain.getColorTextureView(), Optional.empty())) {
      pass.setPipeline(compositePipeline);
      pass.setUniform("TerrainDepth", terrain.getDepthTextureView(), sampler);
      pass.setUniform("OverlayColor", overlays.getColorTextureView(), sampler);
      pass.setUniform("OverlayDepth", overlays.getDepthTextureView(), sampler);
      pass.draw(3, 1, 0, 0);
    }
  }

  void blit(GuiGraphicsExtractor graphics, Minecraft minecraft, AtlasCamera camera,
      int width, int height, int bottom, float partial) {
    graphics.blit(terrain.getColorTextureView(), RenderSystem.getSamplerCache().getClampToEdge(
        FilterMode.NEAREST), 0, 0, width, height, 0, 1, 1, 0);
    player.blit(graphics, minecraft, camera, terrain, width, height, bottom, partial);
  }

  static Draw allocate(int terrainWords, int opaque, int roadWords) {
    GpuBuffer terrain = buffer("RoadWeaver terrain", terrainWords);
    try {
      return new Draw(terrain, buffer("RoadWeaver roads", roadWords),
          terrainWords / AtlasMesh.WORDS_PER_FACE, opaque,
          roadWords / AtlasRoadMesh.WORDS_PER_LINE);
    } catch (RuntimeException failed) {
      if (terrain != null) {
        terrain.close();
      }
      throw failed;
    }
  }

  private static GpuBuffer buffer(String label, int words) {
    return words == 0 ? null : RenderSystem.getDevice().createBuffer(() -> label,
        GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, (long) words * Integer.BYTES);
  }

  static void upload(GpuBuffer buffer, int[] words, int start, int length) {
    if (length == 0) {
      return;
    }
    int size = length * Integer.BYTES;
    var bytes = MemoryUtil.memAlloc(size);
    try {
      bytes.asIntBuffer().put(words, start, length);
      RenderSystem.getDevice().createCommandEncoder()
          .writeToBuffer(buffer.slice((long) start * Integer.BYTES, size), bytes);
    } finally {
      MemoryUtil.memFree(bytes);
    }
  }

  private void freeTargets() {
    if (terrain != null) {
      terrain.destroyBuffers();
      terrain = null;
    }
    if (overlays != null) {
      overlays.destroyBuffers();
      overlays = null;
    }
  }

  @Override
  public void close() {
    player.close();
    freeTargets();
    if (roadViewport != null) {
      roadViewport.close();
    }
  }
}

