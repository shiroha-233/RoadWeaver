package net.shiroha233.roadweaver.client.atlas;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.FilterMode;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;

/** 在地图的局部颜色和深度缓冲中绘制本地玩家。 */
final class AtlasPlayer implements AutoCloseable {
  private static final int REGION_STEP = 32;
  private final Matrix4f mapProjection = new Matrix4f();
  private final Matrix4f projection = new Matrix4f();
  private final SubmitNodeStorage submits = new SubmitNodeStorage();
  private final CameraRenderState entityCamera = new CameraRenderState();
  private final PoseStack pose = new PoseStack();
  private TextureTarget target;
  private GpuBuffer region;
  private ProjectionMatrixBuffer projectionBuffer;
  private FogRenderer fog;

  void blit(GuiGraphicsExtractor graphics, Minecraft minecraft, AtlasCamera camera,
      TextureTarget map, int width, int height, int bottom, float partial) {
    var player = minecraft.player;
    if (camera.overhead || player == null || bottom <= 0) {
      return;
    }
    double x = Mth.lerp(partial, player.xOld, player.getX());
    double y = Mth.lerp(partial, player.yOld, player.getY());
    double z = Mth.lerp(partial, player.zOld, player.getZ());
    double sx = camera.screenX(x, z, width);
    double sy = camera.screenY(x, y, z, height);
    double radius = Math.max(3.5, 2 * Math.max(player.getBbHeight(), player.getBbWidth()))
        * camera.scale + 2;
    if (sx + radius < 0 || sx - radius >= width || sy + radius < 0 || sy - radius >= bottom) {
      return;
    }

    var dispatcher = minecraft.getEntityRenderDispatcher();
    if (!(dispatcher.extractEntity(player, partial) instanceof AvatarRenderState state)) {
      return;
    }
    state.shadowPieces.clear();
    state.nameTag = null;
    state.scoreText = null;
    state.outlineColor = EntityRenderState.NO_OUTLINE;
    state.displayFireAnimation = false;
    state.lightCoords = LightCoordsUtil.FULL_BRIGHT;

    float pixelX = (float) map.width / width;
    float pixelY = (float) map.height / height;
    int pw = regionSize(radius * pixelX, map.width);
    int ph = regionSize(radius * pixelY, map.height);
    int left = Math.clamp(Mth.floor(sx * pixelX) - pw / 2, 0, map.width - pw);
    int top = Math.clamp(Mth.floor(sy * pixelY) - ph / 2, 0, map.height - ph);
    int lower = map.height - top - ph;
    prepareTarget(pw, ph);
    var encoder = RenderSystem.getDevice().createCommandEncoder();
    seedRegion(encoder, map, left, lower);

    int originX = Mth.floor(state.x);
    int originZ = Mth.floor(state.z);
    camera.transform(mapProjection, originX, originZ, width, height);
    boolean zeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
    projection.identity()
        .m00((float) map.width / pw)
        .m11((float) map.height / ph)
        .m22(-1)
        .m30((map.width - 2f * left - pw) / pw)
        .m31((map.height - 2f * lower - ph) / ph)
        .m32(zeroToOne ? 1 : 0)
        .mul(mapProjection);
    pose.setIdentity();
    dispatcher.submit(state, entityCamera, state.x - originX, state.y, state.z - originZ,
        pose, submits);
    renderEntity(minecraft, encoder);

    graphics.nextStratum();
    graphics.enableScissor(0, 0, width, bottom);
    var guiPose = graphics.pose();
    guiPose.pushMatrix();
    guiPose.translate(left / pixelX, top / pixelY);
    guiPose.scale(1 / pixelX, 1 / pixelY);
    graphics.blit(target.getColorTextureView(), RenderSystem.getSamplerCache().getClampToEdge(
        FilterMode.NEAREST), 0, 0, pw, ph, 0, 1, 1, 0);
    guiPose.popMatrix();
    graphics.disableScissor();
  }

  private static int regionSize(double radius, int limit) {
    return Math.min(limit, (int) Math.ceil(2 * radius / REGION_STEP) * REGION_STEP);
  }

  private void prepareTarget(int width, int height) {
    if (target == null) {
      target = new TextureTarget("RoadWeaver atlas player", width, height, GpuFormat.RGBA8_UNORM,
          GpuFormat.D32_FLOAT);
      region = RenderSystem.getDevice().createBuffer(() -> "RoadWeaver player region",
          GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, 16);
      projectionBuffer = new ProjectionMatrixBuffer("RoadWeaver atlas player");
      fog = new FogRenderer();
    } else if (target.width != width || target.height != height) {
      target.resize(width, height);
    }
  }

  private void seedRegion(CommandEncoder encoder, TextureTarget map, int left, int lower) {
    try (var stack = MemoryStack.stackPush()) {
      var bytes = stack.malloc(16);
      bytes.putFloat((float) left / map.width).putFloat((float) lower / map.height)
          .putFloat((float) target.width / map.width).putFloat((float) target.height / map.height);
      encoder.writeToBuffer(region.slice(), bytes.flip());
    }
    var sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
    try (var pass = encoder.createRenderPass(() -> "RoadWeaver atlas player region",
        target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(),
        OptionalDouble.empty())) {
      pass.setPipeline(RenderSystem.getCompiledPipeline(AtlasPipeline.PLAYER_REGION));
      pass.setUniform("AtlasPlayerRegion", region);
      pass.setUniform("MapColor", map.getColorTextureView(), sampler);
      pass.setUniform("TerrainDepth", map.getDepthTextureView(), sampler);
      pass.draw(3, 1, 0, 0);
    }
  }

  private void renderEntity(Minecraft minecraft, CommandEncoder encoder) {
    var lighting = RenderSystem.getShaderLights();
    var previousFog = RenderSystem.getShaderFog();
    var previousProjection = RenderSystem.getProjectionMatrixBuffer();
    ProjectionType previousType = RenderSystem.getProjectionType();
    var modelView = RenderSystem.getModelViewStack();
    modelView.pushMatrix().identity();
    try {
      RenderSystem.setProjectionMatrix(projectionBuffer.getBuffer(projection),
          ProjectionType.ORTHOGRAPHIC);
      RenderSystem.setShaderFog(fog.getBuffer(FogRenderer.FogMode.NONE));
      minecraft.gameRenderer.lighting().setupFor(Lighting.Entry.ENTITY_IN_UI);
      try (var frame = minecraft.gameRenderer.featureRenderDispatcher().prepareFrame(submits);
          var pass = encoder.createRenderPass(() -> "RoadWeaver atlas player model",
              target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(),
              OptionalDouble.empty())) {
        RenderSystem.bindDefaultUniforms(pass);
        frame.executeSolid(pass);
        frame.executeTranslucent(pass);
        frame.executeTranslucentAfterTerrain(pass);
      }
    } finally {
      RenderSystem.setProjectionMatrix(previousProjection, previousType);
      RenderSystem.setShaderFog(previousFog);
      RenderSystem.setShaderLights(lighting);
      modelView.popMatrix();
    }
  }

  @Override
  public void close() {
    if (target != null) {
      target.destroyBuffers();
      region.close();
      projectionBuffer.close();
      fog.close();
      target = null;
    }
  }
}

