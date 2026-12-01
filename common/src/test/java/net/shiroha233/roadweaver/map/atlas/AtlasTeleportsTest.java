package net.shiroha233.roadweaver.map.atlas;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AtlasTeleportsTest {
  @BeforeAll
  static void bootstrap() {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
  }

  @Test
  void rejectsDangerousGroundAndBlocksThatLeaveRoomForThePlayer() {
    assertTrue(AtlasTeleports.isUnsafeLandingBlock(Blocks.MAGMA_BLOCK.defaultBlockState()));
    assertTrue(AtlasTeleports.isUnsafeLandingBlock(Blocks.CACTUS.defaultBlockState()));
    assertTrue(AtlasTeleports.isUnsafeLandingBlock(Blocks.POWDER_SNOW.defaultBlockState()));
    assertTrue(AtlasTeleports.isUnsafeLandingBlock(Blocks.LAVA.defaultBlockState()));
    assertFalse(AtlasTeleports.isUnsafeLandingBlock(Blocks.STONE.defaultBlockState()));
    assertFalse(AtlasTeleports.isUnsafeLandingBlock(Blocks.AIR.defaultBlockState()));
    assertFalse(AtlasTeleports.isUnsafeLandingBlock(Blocks.WATER.defaultBlockState()));
  }
}

