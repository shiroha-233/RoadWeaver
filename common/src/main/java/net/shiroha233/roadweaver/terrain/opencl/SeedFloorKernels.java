package net.shiroha233.roadweaver.terrain.opencl;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;

/** 在主密度格的上边界附近复用洞穴角点，求每列最高的正密度方块。 */
final class SeedFloorKernels {
  static final int RETAINED_LEVELS = 3;
  private static final int MAX_SECONDARY = 4;

  private final List<InterpolatedFunction> secondary = new ArrayList<>();
  private final InterpolatedFunction primary;
  private final String expression;

  SeedFloorKernels(DensityFunction root, InterpolatedFunction primary) {
    this.primary = primary;
    if (primary.cellSizeXz() != 4 || primary.cellSizeY() != 4) {
      throw new UnsupportedOperationException("Seed floors require a 4×4 primary lattice");
    }
    expression = point(root);
    if (secondary.isEmpty()) {
      throw new UnsupportedOperationException("Seed floors require another interpolation lattice");
    }
  }

  String source(Function<DensityFunction, String> compile, String seedParameters, float tolerance) {
    var corners = new ArrayList<>(List.of("0.0f", "0.0f", "0.0f", "0.0f"));
    for (int i = 0; i < secondary.size(); i++) {
      corners.set(i, compile.apply(secondary.get(i).input()) + "(x,y,z,rwP,rwO)");
    }
    return """
        #define RW_MISSING_FLOOR (-2147483648.0f)
        #define RW_NEGATIVE_CORNER %1$s
        #define RW_CAVE_LEVELS %2$d
        __kernel void heads(__global const int *g, __global const float *v, __global int *out) {
          int p = get_global_id(0), stride = g[3]*g[8];
          int y = g[4]-1;
          while (y >= 0 && v[y*stride+p] < RW_NEGATIVE_CORNER) y--;
          out[p] = y;
        }
        __kernel void cave(__global const int *g, __global int *heads,
                           __global float4 *out%3$s) {
          int i = get_global_id(0), w = g[3], d = g[8], stride = w*d;
          int p = i%%stride, slot = i/stride, column = p%%w, row = p/w;
          int top = -1;
          for (int z = max(0,row-1); z <= min(d-1,row+1); z++)
            for (int x = max(0,column-1); x <= min(w-1,column+1); x++)
              top = max(top,heads[z*w+x]);
          int high = ((g[1]+top*4+3) >> 3) + 1;
          if (slot == 0) heads[stride+p] = high;
          int x = g[0]+4*column, y = 8*(high-slot), z = g[2]+4*row;
          out[i] = top < 0 ? (float4)(NAN) : (float4)(%4$s);
        }
        float4 rw_cave_corner(__global const float4 *v, __global const int *heads,
                              int p, int y, int stride) {
          int slot = heads[stride+p]-y;
          return slot < 0 || slot >= RW_CAVE_LEVELS ? (float4)(NAN) : v[slot*stride+p];
        }
        float4 rw_cave_plane(__global const float4 *v, __global const int *heads,
                             int p, int y, int w, int stride, float tx, float tz) {
          float4 a = rw_cave_corner(v,heads,p,y,stride);
          float4 b = rw_cave_corner(v,heads,p+w,y,stride);
          float4 c = rw_cave_corner(v,heads,p+1,y,stride);
          float4 d = rw_cave_corner(v,heads,p+w+1,y,stride);
          float4 left = a+tz*(b-a), right = c+tz*(d-c);
          return left+tx*(right-left);
        }
        float rw_main_plane(__global const float *v, int p, int w, float tx, float tz) {
          float4 a = (float4)(v[p],v[p+w],v[p+1],v[p+w+1]);
          if (!all(isfinite(a)) || any(fabs(a) <= -RW_NEGATIVE_CORNER)) return NAN;
          return rw_lerp(tx,rw_lerp(tz,a.x,a.y),rw_lerp(tz,a.z,a.w));
        }
        float rw_range(float v, float lo, float hi, float selected, float other) {
          if (!isfinite(v) || min(fabs(v-lo),fabs(v-hi)) <= 0x1p-21f) return NAN;
          return v >= lo && v < hi ? selected : other;
        }
        float rw_squeeze(float v) {
          float a = rw_clamp(v,-1.0f,1.0f);
          return a/2.0f-rw_div(a*a*a,24.0f);
        }
        __kernel void floors(__global const int *g, __global const int *heads,
                             __global const float4 *cave, __global float *v) {
          int i = get_global_id(0), w = g[3], stride = w*g[8];
          int x = g[9]+i%%g[11], z = g[10]+i/g[11];
          int p = ((z-g[2])>>2)*w+((x-g[0])>>2);
          float tx = (float)(x&3)*0.25f, tz = (float)(z&3)*0.25f;
          int top = max(max(heads[p],heads[p+1]),max(heads[p+w],heads[p+w+1]));
          float floor = RW_MISSING_FLOOR;
          for (int layer = min(top,g[4]-2); layer >= 0; layer--) {
            int lo = layer*stride+p, hi = lo+stride, y = g[1]+layer*4;
            if (y >= g[13]) continue;
            float4 low = (float4)(v[lo],v[lo+1],v[lo+w],v[lo+w+1]);
            float4 high = (float4)(v[hi],v[hi+1],v[hi+w],v[hi+w+1]);
            if (all(low < RW_NEGATIVE_CORNER) && all(high < RW_NEGATIVE_CORNER)) continue;
            float a = rw_main_plane(v,lo,w,tx,tz), b = rw_main_plane(v,hi,w,tx,tz);
            if (!isfinite(a) || !isfinite(b)) break;
            if (a < RW_NEGATIVE_CORNER && b < RW_NEGATIVE_CORNER) continue;
            int cy = y >> 3;
            float4 c = rw_cave_plane(cave,heads,p,cy,w,stride,tx,tz);
            float4 d = rw_cave_plane(cave,heads,p,cy+1,w,stride,tx,tz);
            if (!all(isfinite(c)) || !all(isfinite(d))) break;
            float step = (b-a)*0.25f;
            float4 cstep = (d-c)*0.125f;
            int start = max(0,g[12]-y), end = min(4,g[13]-y);
            float pv = a+step*(float)start;
            int caveOffset = y&7, caveStart = max(0,g[12]-(y-caveOffset));
            float4 cv = c+cstep*(float)caveStart;
            for (int j = caveStart; j < caveOffset+start; j++) cv += cstep;
            int unclear = 0;
            for (int j = start; j < end; j++, pv += step, cv += cstep) {
              float density = pv < RW_NEGATIVE_CORNER ? pv : %5$s;
              if (!isfinite(density) || fabs(density) <= 0x1p-21f) {
                unclear = 1;
                floor = RW_MISSING_FLOOR;
              } else if (density > 0.0f) {
                unclear = 0;
                floor = (float)(y+j+1);
              }
            }
            if (unclear || floor != RW_MISSING_FLOOR) break;
          }
          v[stride*g[4]+i] = floor;
        }
        """.formatted(literal(tolerance), RETAINED_LEVELS, seedParameters,
            String.join(",", corners), expression);
  }

  private String point(DensityFunction node) {
    if (node == primary) {
      return "pv";
    }
    if (!Float.isFinite(node.range().min()) || !Float.isFinite(node.range().max())) {
      throw unsupported(node);
    }
    return switch (node) {
      case DensityFunctions.HolderHolder holder -> point(holder.function().value());
      case CacheFunction cache -> point(cache.input());
      case ConstantFunction constant -> literal(constant.value());
      case InterpolatedFunction grid -> secondaryCorner(grid);
      case RangeChoiceFunction choice -> "rw_range(" + point(choice.input()) + ","
          + literal(choice.minInclusive()) + "," + literal(choice.maxExclusive()) + ","
          + point(choice.whenInRange()) + "," + point(choice.whenOutOfRange()) + ")";
      case UnaryFunction unary when unary.type() == UnaryFunction.Type.ABS ->
          "fabs(" + point(unary.input()) + ")";
      case UnaryFunction unary when unary.type() == UnaryFunction.Type.SQUEEZE ->
          "rw_squeeze(" + point(unary.input()) + ")";
      case ClampFunction clamp -> "rw_clamp(" + point(clamp.input()) + ","
          + literal(clamp.min()) + "," + literal(clamp.max()) + ")";
      case BinaryFunction binary -> binary(binary);
      default -> throw unsupported(node);
    };
  }

  private String secondaryCorner(InterpolatedFunction grid) {
    if (grid.cellSizeXz() != 4 || grid.cellSizeY() != 8) {
      throw unsupported(grid);
    }
    int index = secondary.indexOf(grid);
    if (index < 0) {
      index = secondary.size();
      if (index == MAX_SECONDARY) {
        throw unsupported(grid);
      }
      secondary.add(grid);
    }
    return "cv.s" + index;
  }

  private String binary(BinaryFunction binary) {
    String a = point(binary.left());
    String b = point(binary.right());
    return switch (binary.type()) {
      case ADD -> "(" + a + " + " + b + ")";
      case SUB -> "(" + a + " - " + b + ")";
      case MUL -> "(" + a + "*" + b + ")";
      case MIN -> "rw_min(" + a + "," + b + ")";
      case MAX -> "rw_max(" + a + "," + b + ")";
      case DIV -> throw unsupported(binary);
    };
  }

  private static String literal(float value) {
    if (!Float.isFinite(value)) {
      throw new UnsupportedOperationException("Nonfinite seed floor constant");
    }
    return Float.toHexString(value) + "f";
  }

  private static UnsupportedOperationException unsupported(DensityFunction node) {
    return new UnsupportedOperationException("Unsupported seed floor node: " + node.getClass());
  }
}

