package net.shiroha233.roadweaver.client.atlas;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.resources.Identifier;

/** 地图的纯色网格、道路标注与逐像素深度合成。 */
public final class AtlasPipeline {
  public static final RenderPipeline TERRAIN = RenderPipeline.builder()
      .withLocation(Identifier.fromNamespaceAndPath("roadweaver", "pipeline/atlas"))
      .withVertexShader(Identifier.fromNamespaceAndPath("roadweaver", "core/atlas"))
      .withFragmentShader(Identifier.fromNamespaceAndPath("roadweaver", "core/atlas"))
      .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
      .withColorTargetState(ColorTargetState.DEFAULT)
      .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, true))
      .withVertexBinding(0, VertexFormat.builder(1)
          .addAttribute("Minimum", GpuFormat.RGB32_FLOAT)
          .addAttribute("Maximum", GpuFormat.RGB32_FLOAT)
          .addAttribute("Color", GpuFormat.RGBA8_UNORM).build())
      .withPrimitiveTopology(PrimitiveTopology.TRIANGLE_STRIP)
      .withCull(false)
      .build();

  public static final RenderPipeline ROADS = RenderPipeline.builder()
      .withLocation(Identifier.fromNamespaceAndPath("roadweaver", "pipeline/atlas_roads"))
      .withVertexShader(Identifier.fromNamespaceAndPath("roadweaver", "core/atlas_roads"))
      .withFragmentShader(Identifier.fromNamespaceAndPath("roadweaver", "core/atlas_roads"))
      .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
      .withBindGroupLayout(BindGroupLayout.builder()
          .withUniform("AtlasViewport", UniformType.UNIFORM_BUFFER).build())
      .withColorTargetState(ColorTargetState.DEFAULT)
      .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, true))
      .withVertexBinding(0, VertexFormat.builder(1)
          .addAttribute("Start", GpuFormat.RGB32_FLOAT)
          .addAttribute("End", GpuFormat.RGB32_FLOAT)
          .addAttribute("Stroke", GpuFormat.RGB32_FLOAT)
          .addAttribute("Color", GpuFormat.RGBA8_UNORM).build())
      .withPrimitiveTopology(PrimitiveTopology.TRIANGLE_STRIP)
      .withCull(false)
      .build();

  public static final RenderPipeline COMPOSITE = RenderPipeline.builder()
      .withLocation(Identifier.fromNamespaceAndPath("roadweaver", "pipeline/atlas_composite"))
      .withVertexShader("core/screenquad")
      .withFragmentShader(Identifier.fromNamespaceAndPath("roadweaver", "core/atlas_composite"))
      .withBindGroupLayout(BindGroupLayout.builder()
          .withUniform("TerrainColor", UniformType.COMBINED_IMAGE_SAMPLER)
          .withUniform("TerrainDepth", UniformType.COMBINED_IMAGE_SAMPLER)
          .withUniform("OverlayColor", UniformType.COMBINED_IMAGE_SAMPLER)
          .withUniform("OverlayDepth", UniformType.COMBINED_IMAGE_SAMPLER).build())
      .withColorTargetState(ColorTargetState.DEFAULT)
      .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
      .withCull(false)
      .build();

  private AtlasPipeline() {}
}
