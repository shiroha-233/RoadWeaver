package net.shiroha233.roadweaver.terrain.opencl;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.util.CubicSpline;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.DistanceToPointFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.EndIslandFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.ShiftNoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.SimpleDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BlendDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.FindTopSurfaceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.IntervalSelectFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.PowFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RoundFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;

final class DensityGraphCompiler {
  private static final int PERMUTATION_SIZE = 256;
  private static final int WORDS_PER_PERMUTATION = PERMUTATION_SIZE / Integer.BYTES;
  private static final int OFFSETS_PER_NOISE = 3;
  private static final String SEED_PARAMETERS = ", __global const uint *rwP,"
      + " __global const double *rwO";
  private static final String COLUMN_PARAMETERS = ", __global const float *rwCols,"
      + " int rwColumn, int rwStride, __global const float4 *rwAxes,"
      + " __global const int *rwGeometry";

  private final RandomState state;
  private final IdentityHashMap<Object, String> names = new IdentityHashMap<>();
  private final StringBuilder source = new StringBuilder();
  private final IdentityHashMap<DensityFunction, String> bounds = new IdentityHashMap<>();
  private final List<DensityFunction> columns = new ArrayList<>();
  private final Map<Integer, DensityFunction> cpuColumns = new LinkedHashMap<>();
  private final List<SeedAxisLayer> axisLayers = new ArrayList<>();
  private final IdentityHashMap<Noise, Integer> noiseIndices = new IdentityHashMap<>();
  private int[] permutations = new int[0];
  private double[] offsets = new double[0];
  private int next;
  private boolean seedGrid;
  private boolean partition;
  private DensityFunction surfaceScan;
  private SeedFloorKernels floorKernels;

  DensityGraphCompiler(RandomState state) {
    this.state = state;
  }

  String compile(DensityFunction root) {
    return compile(List.of(root));
  }

  String compile(List<DensityFunction> roots) {
    StringBuilder kernels = new StringBuilder();
    for (int i = 0; i < roots.size(); i++) {
      String entry = function(roots.get(i));
      kernels
          .append("\n__kernel void ")
          .append(kernelName(i))
          .append("(__global const int *p, __global int *out) {")
          .append("int i=get_global_id(0); out[i]=as_int(")
          .append(entry)
          .append("(p[i*3],p[i*3+1],p[i*3+2]));}\n");
    }
    return withKernels(kernels.toString());
  }

  SeedGrid compileSeedGrid(DensityFunction root, boolean partitioned) {
    return compileSeedGrid(root, partitioned, 0);
  }

  SeedGrid compileSeedGrid(DensityFunction root, boolean partitioned, float maximum) {
    seedGrid = true;
    if (partitioned) {
      return compilePartitioned(root, maximum);
    }
    String entry = function(root);
    return seedSource("""
        __kernel void sample(__global const int *grid, __global float *out%s) {
          int i = get_global_id(0);
          int stride = grid[3] * grid[4];
          int x = grid[0] + (i / grid[4] %% grid[3]) * grid[5];
          int y = grid[1] + (i %% grid[4]) * grid[6];
          int z = grid[2] + (i / stride) * grid[7];
          out[i] = %s(x, y, z, rwP, rwO);
        }
        """.formatted(SEED_PARAMETERS, entry), false, Float.NaN);
  }

  SeedGrid compileSeedFloors(DensityFunction root, DensityFunction density,
      InterpolatedFunction shared) {
    floorKernels = new SeedFloorKernels(density, shared);
    return compileSeedGrid(root, true);
  }

  SeedGrid compileSeedSurface(DensityFunction root) {
    if (root instanceof DensityFunctions.HolderHolder holder) {
      return compileSeedSurface(holder.function().value());
    }
    if (root instanceof CacheFunction cache) {
      return compileSeedSurface(cache.input());
    }
    if (!(root instanceof FindTopSurfaceFunction)) {
      throw new UnsupportedOperationException("Seed surface does not scan vertical density");
    }
    seedGrid = true;
    surfaceScan = root;
    return compilePartitioned(root, Float.NaN);
  }

  private SeedGrid compilePartitioned(DensityFunction root, float maximum) {
    float magnitude = Math.max(Math.abs(root.range().min()), Math.abs(root.range().max()));
    float tolerance = maximum - 32 * Math.ulp(magnitude);
    boolean prune = Float.isFinite(tolerance);
    if (!prune) {
      floorKernels = null;
    }
    partition = true;
    String detail = function(root);
    String args = "(x,y,z,rwP,rwO,values,col,stride,axes,g)";
    String sample = "output[i] = " + detail + args + ";";
    if (prune) {
      String proof = densityBounds(root);
      sample = "float upper = " + proof + args + ".y;\n  output[i] = upper < "
          + f(tolerance) + " ? -INFINITY : " + detail + args + ";";
    }
    partition = false;
    names.clear();
    var choices = new StringBuilder();
    for (int i = 0; i < columns.size(); i++) {
      var column = columns.get(i);
      try {
        String name = function(column);
        choices.append("case ").append(i).append(": value = ")
            .append(name).append("(x, 0, z, rwP, rwO); break;\n");
      } catch (UnsupportedOperationException unsupported) {
        cpuColumns.put(i, column);
      }
    }
    if (!cpuColumns.isEmpty()) {
      choices.append("default: return;\n");
    }
    String axisKernel = axisLayers.isEmpty() ? "" : compileAxes();
    String kernels = """
        __kernel void columns(__global const int *g, __global float *output%s) {
          int i = get_global_id(0);
          int stride = g[3] * g[8];
          int col = i %% stride;
          int x = g[0] + (col %% g[3]) * g[5];
          int z = g[2] + (col / g[3]) * g[7];
          float value = 0.0f;
          switch (i / stride) {
          %s
          }
          output[i] = value;
        }
        __kernel void sample(__global const int *g, __global float *output,
                             __global const float *values%s,
                             __global const float4 *axes) {
          int i = get_global_id(0);
          int stride = g[3] * g[8];
          int col = i %% stride;
          int x = g[0] + (col %% g[3]) * g[5];
          int y = g[1] + (i / stride) * g[6];
          int z = g[2] + (col / g[3]) * g[7];
          %s
        }
        """.formatted(SEED_PARAMETERS, choices, SEED_PARAMETERS, sample);
    String floors = floorKernels == null ? "" : floorKernels.source(this::function,
        SEED_PARAMETERS, tolerance);
    return seedSource(axisKernel + kernels + floors, true, prune ? tolerance : Float.NaN);
  }

  private SeedGrid seedSource(String kernels, boolean partitioned, float tolerance) {
    int noises = noiseIndices.size();
    return new SeedGrid(withKernels(kernels), columns.size(), axisLayers.size(),
        partitioned, tolerance,
        floorKernels != null, Map.copyOf(cpuColumns),
        Arrays.copyOf(permutations, noises * WORDS_PER_PERMUTATION),
        Arrays.copyOf(offsets, noises * OFFSETS_PER_NOISE));
  }

  record SeedGrid(String source, int columns, int axisLayers, boolean partitioned,
      float negativeTolerance, boolean hasFloors, Map<Integer, DensityFunction> cpuColumns,
      int[] permutations, double[] offsets) {}

  private String densityBounds(DensityFunction node) {
    String cached = bounds.get(node);
    if (cached != null) {
      return cached;
    }
    int axes = node.domainAxes();
    if (node instanceof DensityFunctions.HolderHolder holder
        && (axes & DensityFunction.AXIS_Y) != 0) {
      return densityBounds(holder.function().value());
    }
    if (node instanceof CacheFunction cache && (axes & DensityFunction.AXIS_Y) != 0) {
      return densityBounds(cache.input());
    }
    if (node instanceof BlendDensityFunction blend) {
      return densityBounds(blend.input());
    }
    String body;
    if ((axes & DensityFunction.AXIS_Y) == 0 || axes == DensityFunction.AXIS_Y) {
      body = "float v=" + call(node) + ";return interval_valid((float2)(v,v));";
    } else if (node instanceof BinaryFunction binary) {
      String a = densityBounds(binary.left()) + arguments("x,y,z");
      String b = densityBounds(binary.right()) + arguments("x,y,z");
      body = "return interval_" + binary.type().name().toLowerCase(Locale.ROOT) + "(" + a
          + "," + b + ");";
    } else if (node instanceof ClampFunction clamp) {
      String a = densityBounds(clamp.input()) + arguments("x,y,z");
      body = "return interval_clamp(" + a + "," + f(clamp.min()) + "," + f(clamp.max()) + ");";
    } else if (node instanceof LerpFunction lerp) {
      String alpha = densityBounds(lerp.alpha()) + arguments("x,y,z");
      String first = densityBounds(lerp.first()) + arguments("x,y,z");
      String second = densityBounds(lerp.second()) + arguments("x,y,z");
      body = "float2 t=" + alpha + "; if(t.x==0&&t.y==0)return " + first
          + ";if(t.x==1&&t.y==1)return " + second + ";float2 a=" + first + ",b=" + second
          + ";return interval_add(a,interval_mul(t,interval_sub(b,a)));";
    } else if (node instanceof RangeChoiceFunction choice) {
      String test = densityBounds(choice.input()) + arguments("x,y,z");
      String inside = densityBounds(choice.whenInRange()) + arguments("x,y,z");
      String outside = densityBounds(choice.whenOutOfRange()) + arguments("x,y,z");
      body = "float2 t=" + test + ";"
          + "if(t.x>=" + f(choice.minInclusive()) + "&&t.y<" + f(choice.maxExclusive())
          + ")return " + inside + ";if(t.y<" + f(choice.minInclusive()) + "||t.x>="
          + f(choice.maxExclusive()) + ")return " + outside + ";float2 a=" + inside
          + ",b=" + outside + ";return interval_union(a,b);";
    } else if (node instanceof UnaryFunction unary
        && (unary.type() == UnaryFunction.Type.HALF_NEGATIVE
            || unary.type() == UnaryFunction.Type.QUARTER_NEGATIVE)) {
      String a = densityBounds(unary.input()) + arguments("x,y,z");
      String k = unary.type() == UnaryFunction.Type.HALF_NEGATIVE ? "0.5f" : "0.25f";
      body = "float2 a=" + a + ";return (float2)(a.x>0?a.x:a.x*" + k + ",a.y>0?a.y:a.y*"
          + k + ");";
    } else {
      var range = node.range();
      body = "return (float2)("
          + (Float.isFinite(range.min()) ? f(range.min()) : "(-INFINITY)") + ","
          + (Float.isFinite(range.max()) ? f(range.max()) : "INFINITY") + ");";
    }
    String name = "iv" + next++;
    bounds.put(node, name);
    source.append("float2 ").append(name).append("(int x,int y,int z")
        .append(SEED_PARAMETERS).append(COLUMN_PARAMETERS).append("){")
        .append(body).append("}\n");
    return name;
  }

  private String arguments(String xyz) {
    String grid = partition ? ", rwCols, rwColumn, rwStride, rwAxes, rwGeometry" : "";
    return "(" + xyz + seedArguments() + grid + ")";
  }

  private String seedArguments() {
    return seedGrid ? ", rwP, rwO" : "";
  }

  private String withKernels(String kernels) {
    return "#pragma OPENCL EXTENSION cl_khr_fp64 : enable\n#pragma OPENCL FP_CONTRACT OFF\n"
        + HELPERS + (seedGrid ? SEED_HELPERS : "")
        + (axisLayers.isEmpty() ? "" : SEED_AXIS_HELPERS) + source + kernels;
  }

  static String kernelName(int index) {
    return index == 0 ? "sample" : "sample" + index;
  }

  private String define(Object key, String body, String parameters) {
    String name = "rw" + next++;
    names.put(key, name);
    source
        .append("float ")
        .append(name)
        .append('(')
        .append(parameters)
        .append("){ ")
        .append(body)
        .append(" }\n");
    return name;
  }

  private String define(Object key, String body) {
    return define(key, body, "int x,int y,int z"
        + (seedGrid ? SEED_PARAMETERS : "") + (partition ? COLUMN_PARAMETERS : ""));
  }

  private String call(DensityFunction f) {
    return function(f) + arguments("x,y,z");
  }

  private static String f(double v) {
    return "(" + Float.toHexString((float) v) + "f)";
  }

  private static String d(double v) {
    return "(" + Double.toHexString(v) + ")";
  }

  private static Object read(Object o, String field) {
    Object v = DensityGraphReflection.read(o, field);
    if (v == null) {
      throw new UnsupportedOperationException(
          "Missing 26.3 field " + o.getClass().getName() + "." + field);
    }
    return v;
  }

  private String function(DensityFunction node) {
    String cached = names.get(node);
    if (cached != null) {
      return cached;
    }
    if (partition && node != surfaceScan
        && node.domainAxes() != 0 && (node.domainAxes() & DensityFunction.AXIS_Y) == 0) {
      int index = columns.size();
      columns.add(node);
      return define(node, "return rwCols[" + index + "*rwStride + rwColumn];");
    }
    String body;
    if (node instanceof ConstantFunction n) {
      body = "return " + f(n.value()) + ";";
    } else if (node instanceof DensityFunctions.HolderHolder n) {
      return function(n.function().value());
    } else if (node instanceof CacheFunction n) {
      return function(n.input());
    } else if (node instanceof BlendDensityFunction n) {
      return function(n.input());
    } else if (node instanceof SimpleDensityFunction n) {
      body = "return " + (n == SimpleDensityFunction.BLEND_ALPHA ? "1.0f" : "0.0f") + ";";
    } else if (node instanceof BinaryFunction n) {
      String a = call(n.left()), b = call(n.right());
      String expr =
          switch (n.type()) {
            case ADD -> "a+b";
            case SUB -> "a-b";
            case MUL -> "a*b";
            case DIV -> seedGrid ? "rw_div(a,b)" : "a/b";
            case MIN -> seedGrid ? "rw_min(a,b)" : "fmin(a,b)";
            case MAX -> seedGrid ? "rw_max(a,b)" : "fmax(a,b)";
          };
      body = "float a=" + a + ",b=" + b + ";return " + expr + ";";
    } else if (node instanceof UnaryFunction n) {
      if (seedGrid && (n.type() == UnaryFunction.Type.LOG || n.type() == UnaryFunction.Type.SQRT)) {
        throw new UnsupportedOperationException("Exact seed sampling requires portable math");
      }
      String expr =
          switch (n.type()) {
            case ABS -> "fabs(a)";
            case SQUARE -> "a*a";
            case CUBE -> "a*a*a";
            case SQRT -> "sqrt(a)";
            case HALF_NEGATIVE -> "a>0.0f?a:a*0.5f";
            case QUARTER_NEGATIVE -> "a>0.0f?a:a*0.25f";
            case RECIPROCAL -> seedGrid ? "rw_div(1.0f,a)" : "1.0f/a";
            case NEGATE -> "-a";
            case SQUEEZE -> "a/2.0f-a*a*a/24.0f";
            case LOG -> "log(a)";
            case SIGN -> "(a>0.0f?1.0f:(a<0.0f?-1.0f:a))";
          };
      body =
          "float a="
              + call(n.input())
              + ";"
              + (n.type() == UnaryFunction.Type.SQUEEZE ? "a=clamp(a,-1.0f,1.0f);" : "")
              + "return "
              + expr
              + ";";
    } else if (node instanceof ClampFunction n) {
      body = "return " + (seedGrid ? "rw_clamp(" : "clamp(")
          + call(n.input()) + "," + f(n.min()) + "," + f(n.max()) + ");";
    } else if (node instanceof LerpFunction n) {
      String first = call(n.first());
      String second = call(n.second());
      String expression = "rw_lerp(a," + first + "," + second + ")";
      body = "float a=" + call(n.alpha()) + ";return "
          + (seedGrid ? "a==0.0f?" + first + ":a==1.0f?" + second + ":" : "")
          + expression + ";";
    } else if (node instanceof RangeChoiceFunction n) {
      body =
          "float a="
              + call(n.input())
              + ";return a>="
              + f(n.minInclusive())
              + "&&a<"
              + f(n.maxExclusive())
              + "?"
              + call(n.whenInRange())
              + ":"
              + call(n.whenOutOfRange())
              + ";";
    } else if (node instanceof IntervalSelectFunction n) {
      StringBuilder b = new StringBuilder("float a=" + call(n.input()) + ";");
      for (int i = 0; i < n.thresholds().size(); i++) {
        b.append("if(a<")
            .append(f(n.thresholds().getFloat(i)))
            .append(")return ")
            .append(call(n.functions().get(i)))
            .append(';');
      }
      body = b + "return " + call(n.functions().getLast()) + ";";
    } else if (node instanceof DistanceToPointFunction n) {
      requireScalarMode(node);
      String expr =
          switch (n.metric()) {
            case EUCLIDEAN -> "sqrt(a*a+b*b+c*c)";
            case EUCLIDEAN_SQUARED -> "a*a+b*b+c*c";
            case MANHATTAN -> "fabs(a)+fabs(b)+fabs(c)";
            case CHEBYSHEV -> "fmax(fmax(fabs(a),fabs(b)),fabs(c))";
          };
      body =
          "float a=(float)("
              + n.point().getX()
              + "-x),b=(float)("
              + n.point().getY()
              + "-y),c=(float)("
              + n.point().getZ()
              + "-z);return "
              + expr
              + ";";
    } else if (node instanceof GradientFunction n) {
      String axis = n.axis().name().toLowerCase(Locale.ROOT);
      int span = n.toCoordinate() - n.fromCoordinate();
      float factor = (n.toValue() - n.fromValue()) / span;
      String coord =
          switch (n.tiling()) {
            case CLAMP_TO_EDGE ->
                "clamp("
                    + axis
                    + ","
                    + Math.min(n.fromCoordinate(), n.toCoordinate())
                    + ","
                    + Math.max(n.fromCoordinate(), n.toCoordinate())
                    + ")-("
                    + n.fromCoordinate()
                    + ")";
            case REPEAT -> "rw_mod(" + axis + "-(" + n.fromCoordinate() + ")," + span + ")";
            case MIRRORED_REPEAT ->
                "rw_mirror(" + axis + "-(" + n.fromCoordinate() + ")," + span + ")";
          };
      body = "return " + f(n.fromValue()) + "+(float)(" + coord + ")*" + f(factor) + ";";
    } else if (node instanceof SliceFunction n) {
      if (partition && n.axis().ordinal() != 1) {
        throw new UnsupportedOperationException("Partitioned grid requires Y slices");
      }
      String[] xyz = {"x", "y", "z"};
      xyz[n.axis().ordinal()] = Integer.toString(n.coordinate());
      body = "return " + function(n.input()) + arguments(String.join(",", xyz)) + ";";
    } else if (node instanceof FindTopSurfaceFunction n) {
      String density = function(n.density()), upper = function(n.upperBound());
      String bound = upper + arguments("x,y,z");
      String cell = f(n.cellHeight());
      body =
          "int top=(int)floor("
              + (seedGrid ? "rw_div(" + bound + "," + cell + ")" : bound + "/" + cell)
              + ")*"
              + n.cellHeight()
              + ";for(int yy=top;yy>="
              + n.lowerBound()
              + ";yy-="
              + n.cellHeight()
              + ")if("
              + density
              + arguments("x,yy,z") + ">0.0f)return (float)yy;return "
              + f(n.lowerBound())
              + ";";
    } else if (node instanceof InterpolatedFunction n) {
      requireScalarMode(node);
      String child = function(n.input());
      int w = n.cellSizeXz(), h = n.cellSizeY();
      body =
          "int dx=rw_mod(x,"
              + w
              + "),dy=rw_mod(y,"
              + h
              + "),dz=rw_mod(z,"
              + w
              + ");int xx=x-dx,yy=y-dy,zz=z-dz;"
              + "float a=(float)dx/"
              + f(w)
              + ",b=(float)dy/"
              + f(h)
              + ",c=(float)dz/"
              + f(w)
              + ";return rw_lerp(c,rw_lerp(b,rw_lerp(a,"
              + child
              + "(xx,yy,zz),"
              + child
              + "(xx+"
              + w
              + ",yy,zz)),rw_lerp(a,"
              + child
              + "(xx,yy+"
              + h
              + ",zz),"
              + child
              + "(xx+"
              + w
              + ",yy+"
              + h
              + ",zz))),rw_lerp(b,rw_lerp(a,"
              + child
              + "(xx,yy,zz+"
              + w
              + "),"
              + child
              + "(xx+"
              + w
              + ",yy,zz+"
              + w
              + ")),rw_lerp(a,"
              + child
              + "(xx,yy+"
              + h
              + ",zz+"
              + w
              + "),"
              + child
              + "(xx+"
              + w
              + ",yy+"
              + h
              + ",zz+"
              + w
              + "))));";
    } else if (node instanceof EndIslandFunction) {
      requireScalarMode(node);
      Object seeded = state.getSampler(node);
      while (DensityGraphReflection.read(seeded, "islandNoise") == null) {
        seeded = read(seeded, "input");
      }
      SimplexNoise island = (SimplexNoise) read(seeded, "islandNoise");
      String perm = "perm" + next++;
      byte[] table = (byte[]) read(island, "perms");
      source.append("__constant uchar ").append(perm).append("[256]={");
      for (byte v : table) {
        source.append(v & 255).append(',');
      }
      source.append("};\n");
      body =
          "int sx=x/8,sz=z/8,cx=sx/2,cz=sz/2,subx=sx%2,subz=sz%2;float"
              + " best=-100.0f;for(int dx=-12;dx<=12;dx++)for(int"
              + " dz=-12;dz<=12;dz++){long"
              + " xx=(long)cx+dx,zz=(long)cz+dz;if(xx*xx+zz*zz<=4096L||rw_simplex("
              + perm
              + ",(double)xx,(double)zz)>=-0.9f)continue;float"
              + " size=fmod(fabs((float)xx)*3439.0f+fabs((float)zz)*147.0f,13.0f)+9.0f;float"
              + " a=(float)(subx-dx*2),b=(float)(subz-dz*2);best=fmax(best,clamp(100.0f-sqrt(a*a+b*b)*size,-100.0f,80.0f));}return"
              + " (best-8.0f)/128.0f;";
    } else if (node instanceof NoiseFunction n) {
      NoiseFunction plain =
          new NoiseFunction(
              n.noise(),
              1.0,
              1.0,
              DensityFunctions.zero(),
              DensityFunctions.zero(),
              DensityFunctions.zero());
      Noise noise = (Noise) read(state.getSampler(plain), "noise");
      body =
          "return "
              + noise(noise)
              + "((double)x*"
              + d(n.xzScale())
              + "+(double)"
              + call(n.shiftX())
              + ",(double)y*"
              + d(n.yScale())
              + "+(double)"
              + call(n.shiftY())
              + ",(double)z*"
              + d(n.xzScale())
              + "+(double)"
              + call(n.shiftZ())
              + seedArguments() + ");";
    } else if (node instanceof ShiftNoiseFunction n) {
      NoiseFunction plain =
          new NoiseFunction(
              n.offsetNoise(),
              1.0,
              1.0,
              DensityFunctions.zero(),
              DensityFunctions.zero(),
              DensityFunctions.zero());
      Noise noise = (Noise) read(state.getSampler(plain), "noise");
      String xyz =
          node instanceof ShiftNoiseFunction.ShiftA
              ? "(double)x*0.25,0.0,(double)z*0.25"
              : node instanceof ShiftNoiseFunction.ShiftB
                  ? "(double)z*0.25,(double)x*0.25,0.0"
                  : "(double)x*0.25,(double)y*0.25,(double)z*0.25";
      body = "return " + noise(noise) + "(" + xyz + seedArguments() + ")*4.0f;";
    } else if (node instanceof SplineFunction n) {
      return spline(n.spline());
    } else if (node instanceof BlendedNoise blend) {
      var nativeSampler = state.getSampler(blend);
      if (partition && nativeSampler instanceof LerpFunction.Sampler mix
          && mix.first() instanceof NoiseFunction.Sampler first
          && mix.second() instanceof NoiseFunction.Sampler second
          && first.noise() instanceof NoiseStack && second.noise() instanceof NoiseStack) {
        body = sampleBlendedAxes(mix, first, second);
      } else {
        return sampler(nativeSampler);
      }
    } else if (node instanceof PowFunction n) {
      requireScalarMode(node);
      body =
          "return (float)pow((double)" + call(n.base()) + ",(double)" + call(n.exponent()) + ");";
    } else if (node instanceof RoundFunction n) {
      requireScalarMode(node);
      String op =
          switch (n.type()) {
            case FLOOR -> "floor(a/b)";
            case CEIL -> "ceil(a/b)";
            case ROUND -> "floor(a/b+0.5f)";
            case TRUNCATE -> "trunc(a/b)";
          };
      body =
          "float a="
              + call(n.input())
              + ",b="
              + call(n.multiple())
              + ";return b==0.0f?a:"
              + op
              + "*b;";
    } else if (seedGrid && node.domainAxes() == 0
        && state.getSampler(node) instanceof ConstantFunction.Sampler constant
        && Float.isFinite(constant.value())) {
      body = "return " + f(constant.value()) + ";";
    } else {
      throw new UnsupportedOperationException(
          "Unsupported 26.3 density node: " + node.getClass().getName());
    }
    return define(node, body);
  }

  private void requireScalarMode(DensityFunction node) {
    if (seedGrid) {
      throw new UnsupportedOperationException(
          "Exact seed sampling cannot compile " + node.getClass().getSimpleName());
    }
  }

  private String sampler(DensitySampler s) {
    if (s instanceof NoiseFunction.Sampler n) {
      return define(
          s,
          "return "
              + noise(n.noise())
              + "((double)x*"
              + d(n.xzScale())
              + ",(double)y*"
              + d(n.yScale())
              + ",(double)z*"
              + d(n.xzScale())
              + seedArguments() + ");");
    }
    if (s instanceof BinaryFunction.ConstAddSampler n) {
      return define(s,
          "return " + sampler(n.left()) + arguments("x,y,z") + "+" + f(n.right()) + ";");
    }
    if (s instanceof ClampFunction.Sampler n) {
      return define(
          s,
          "return clamp(" + sampler(n.input()) + arguments("x,y,z") + "," + f(n.min()) + ","
              + f(n.max()) + ");");
    }
    if (s instanceof LerpFunction.Sampler n) {
      String first = sampler(n.first()) + arguments("x,y,z");
      String second = sampler(n.second()) + arguments("x,y,z");
      return define(
          s,
          "float a=" + sampler(n.alpha()) + arguments("x,y,z") + "; return a==0.0f ? " + first
              + " : a==1.0f ? " + second + " : rw_lerp(a," + first + "," + second + ");");
    }
    throw new UnsupportedOperationException("Unsupported blended sampler " + s.getClass());
  }

  private String spline(CubicSpline<?> spline) {
    if (spline instanceof CubicSpline.Constant<?> n) {
      return define(spline, "return " + f(n.value()) + ";");
    }
    if (!(spline instanceof CubicSpline.Multipoint<?> n)
        || !(n.coordinate() instanceof SplineFunction.Coordinate c)) {
      throw new UnsupportedOperationException("spline coordinate");
    }
    String input = call(c.function());
    float[] loc = n.locations(), der = n.derivatives();
    List<String> vals = new ArrayList<>();
    for (CubicSpline<?> v : n.values()) {
      vals.add(spline(v) + arguments("x,y,z"));
    }
    StringBuilder b = new StringBuilder("float t=" + input + ";");
    b.append("if(t<")
        .append(f(loc[0]))
        .append(")return ")
        .append(vals.getFirst())
        .append("+(t-")
        .append(f(loc[0]))
        .append(")*")
        .append(f(der[0]))
        .append(';');
    for (int i = 0; i < loc.length - 1; i++) {
      b.append("if(t<")
          .append(f(loc[i + 1]))
          .append("){float h=")
          .append(f(loc[i + 1] - loc[i]))
          .append(seedGrid ? ",a=rw_div(t-" : ",a=(t-")
          .append(f(loc[i]))
          .append(seedGrid ? ",h),v0=" : ")/h,v0=")
          .append(vals.get(i))
          .append(",v1=")
          .append(vals.get(i + 1))
          .append(",delta=v1-v0;return rw_lerp(a,v0,v1)+a*(1.0f-a)*rw_lerp(a,")
          .append(f(der[i]))
          .append("*h-delta,-")
          .append(f(der[i + 1]))
          .append("*h+delta);}");
    }
    int last = loc.length - 1;
    b.append("return ")
        .append(vals.getLast())
        .append("+(t-")
        .append(f(loc[last]))
        .append(")*")
        .append(f(der[last]))
        .append(';');
    return define(spline, b.toString());
  }

  private String noise(Noise noise) {
    String cached = names.get(noise);
    if (cached != null) {
      return cached;
    }
    if (noise instanceof NoiseStack) {
      Object[] layers = (Object[]) read(noise, "layers");
      StringBuilder b = new StringBuilder("float v=0.0f;");
      for (Object layer : layers) {
        b.append("v+=")
            .append(f(((Number) read(layer, "amplitude")).floatValue()))
            .append('*')
            .append(noise((Noise) read(layer, "noise")))
            .append("(x*")
            .append(d(((Number) read(layer, "frequency")).doubleValue()))
            .append(",y*")
            .append(d(((Number) read(layer, "frequency")).doubleValue()))
            .append(",z*")
            .append(d(((Number) read(layer, "frequency")).doubleValue()))
            .append(seedArguments()).append(");");
      }
      return defineNoise(noise, b + "return v;");
    }
    if (!(noise instanceof PerlinNoise)) {
      throw new UnsupportedOperationException("Unsupported noise " + noise.getClass());
    }
    String perm;
    String ox;
    String oy;
    String oz;
    if (seedGrid) {
      int index = noiseIndices.computeIfAbsent(noise, this::appendSeed);
      int offset = index * OFFSETS_PER_NOISE;
      perm = "rwP+" + index * WORDS_PER_PERMUTATION;
      ox = "rwO[" + offset + "]";
      oy = "rwO[" + (offset + 1) + "]";
      oz = "rwO[" + (offset + 2) + "]";
    } else {
      perm = "perm" + next++;
      byte[] p = (byte[]) read(noise, "perms");
      source.append("__constant uchar ").append(perm).append("[256]={");
      for (byte value : p) {
        source.append(value & 255).append(',');
      }
      source.append("};\n");
      ox = d(((Number) read(noise, "offsetX")).doubleValue());
      oy = d(((Number) read(noise, "offsetY")).doubleValue());
      oz = d(((Number) read(noise, "offsetZ")).doubleValue());
    }
    String body = "double xx=rw_wrap(x)+" + ox + ",yy=rw_wrap(y)+" + oy
        + ",zz=rw_wrap(z)+" + oz
        + ";int ix=(int)floor(xx),iy=(int)floor(yy),iz=(int)floor(zz);float"
        + " rx=(float)(xx-ix),ry=(float)(yy-iy),rz=(float)(zz-iz),oy=ry;";
    if (noise instanceof SmearedPerlinNoise) {
      double scale = ((Number) read(noise, "fudgeYScale")).doubleValue();
      body +=
          "double rel=yy-iy,lim=y>=0.0&&y<rel?y:rel;ry=(float)(rel-floor(lim/"
              + d(scale)
              + "+"
              + d((double) 1.0e-7f)
              + ")*"
              + d(scale)
              + ");";
    }
    body += "return " + (seedGrid ? "rw_seed_perlin(" : "rw_perlin(")
        + perm + ",ix,iy,iz,rx,ry,rz,oy);";
    return defineNoise(noise, body);
  }

  private String compileAxes() {
    var cases = new StringBuilder();
    for (int i = 0; i < axisLayers.size(); i++) {
      var layer = axisLayers.get(i);
      cases.append("case ").append(i).append(": out[i]=rw_axis_parameter(block,axis,")
          .append(d(layer.horizontal())).append(',').append(d(layer.vertical())).append(',')
          .append(d(layer.frequency())).append(',').append(d(layer.smear()))
          .append(",rwO+").append(layer.seedIndex() * OFFSETS_PER_NOISE).append("); break;\n");
    }
    return """
        __kernel void axes(__global const int *g, __global float4 *out%s) {
          int i = get_global_id(0);
          int pitch = max(g[3],max(g[4],g[8]));
          int axis = (i / pitch) %% 3, pos = i %% pitch;
          int size = axis == 0 ? g[3] : axis == 1 ? g[4] : g[8];
          if (pos >= size) return;
          int block = g[axis] + pos*g[axis+5];
          switch (i / (pitch*3)) {
          %s
          }
        }
        """.formatted(SEED_PARAMETERS, cases);
  }

  private String sampleBlendedAxes(LerpFunction.Sampler mix, NoiseFunction.Sampler first,
      NoiseFunction.Sampler second) {
    String alpha = sampler(mix.alpha()) + arguments("x,y,z");
    String fallback = sampler(mix) + arguments("x,y,z");
    String low = sampleAxisStack(first, "a");
    String high = sampleAxisStack(second, "b");
    return """
        __global const int *g = rwGeometry;
        int gx = rwColumn %% g[3], gz = rwColumn / g[3], gy = (y - g[1]) / g[6];
        if (x != g[0]+gx*g[5] || y != g[1]+gy*g[6] || gy < 0 || gy >= g[4]
            || z != g[2]+gz*g[7]) return %s;
        int pitch = max(g[3],max(g[4],g[8]));
        float t = %s, a = 0.0f, b = 0.0f;
        if (t != 1.0f) { %s }
        if (t != 0.0f) { %s }
        return t == 0.0f ? a : t == 1.0f ? b : rw_lerp(t,a,b);
        """.formatted(fallback, alpha, low, high);
  }

  private String sampleAxisStack(NoiseFunction.Sampler stack, String accumulator) {
    Object[] layers = (Object[]) read(stack.noise(), "layers");
    var body = new StringBuilder();
    for (Object layer : layers) {
      Noise noise = (Noise) read(layer, "noise");
      if (!(noise instanceof SmearedPerlinNoise)) {
        throw new UnsupportedOperationException("Seed axis reuse requires smeared Perlin noise");
      }
      int key = noiseIndices.computeIfAbsent(noise, this::appendSeed);
      int offset = 3 * axisLayers.size();
      axisLayers.add(new SeedAxisLayer(key, stack.xzScale(), stack.yScale(),
          ((Number) read(layer, "frequency")).doubleValue(),
          ((Number) read(noise, "fudgeYScale")).doubleValue()));
      body.append(accumulator).append("+=")
          .append(f(((Number) read(layer, "amplitude")).floatValue())).append('*')
          .append("rw_axis_perlin(rwP+").append(key * WORDS_PER_PERMUTATION)
          .append(",rwAxes+pitch*").append(offset).append(",pitch,gx,gy,gz);");
    }
    return body.toString();
  }

  private record SeedAxisLayer(int seedIndex, double horizontal, double vertical,
      double frequency, double smear) {}

  private String defineNoise(Noise noise, String body) {
    return define(noise, body, "double x,double y,double z" + (seedGrid ? SEED_PARAMETERS : ""));
  }

  private int appendSeed(Noise noise) {
    int index = noiseIndices.size();
    int firstWord = index * WORDS_PER_PERMUTATION;
    if (firstWord == permutations.length) {
      permutations = Arrays.copyOf(permutations,
          Math.max(WORDS_PER_PERMUTATION, permutations.length * 2));
      offsets = Arrays.copyOf(offsets, Math.max(OFFSETS_PER_NOISE, offsets.length * 2));
    }
    byte[] bytes = (byte[]) read(noise, "perms");
    for (int i = 0; i < PERMUTATION_SIZE; i++) {
      permutations[firstWord + i / Integer.BYTES] |= (bytes[i] & 255) << (8 * (i % Integer.BYTES));
    }
    int offset = index * OFFSETS_PER_NOISE;
    offsets[offset] = ((Number) read(noise, "offsetX")).doubleValue();
    offsets[offset + 1] = ((Number) read(noise, "offsetY")).doubleValue();
    offsets[offset + 2] = ((Number) read(noise, "offsetZ")).doubleValue();
    return index;
  }

  private static final String HELPERS =
      """
      int rw_mod(int a,int b){int r=a%b;return r!=0&&((r<0)!=(b<0))?r+b:r;}
      int rw_mirror(int a,int b){int r=rw_mod(a,b);int tile=(a-r)/b;return (tile&1)==0?r:b-r;}
      float rw_lerp(float t,float a,float b){return a+t*(b-a);}
      double rw_wrap(double x){return x>=-0x1.fffffffffffffp23&&x<0x1.fffffffffffffp23?x:x-floor(x/33554432.0+0.5)*33554432.0;}
      float rw_smooth(float t){return t*t*t*(t*(t*6.0f-15.0f)+10.0f);}
      __constant int rw_grad[48]={1,1,0,-1,1,0,1,-1,0,-1,-1,0,1,0,1,-1,0,1,1,0,-1,-1,0,-1,0,1,1,0,-1,1,0,1,-1,0,-1,-1,1,1,0,0,-1,1,-1,1,0,0,-1,-1};
      float rw_dot(int h,float x,float y,float z){int i=(h&15)*3;return (float)rw_grad[i]*x+(float)rw_grad[i+1]*y+(float)rw_grad[i+2]*z;}
      int rw_p(__constant uchar *p,int i){return p[i&255];}
      double rw_corner(int h,double x,double y){double t=0.5-x*x-y*y;if(t<0.0)return 0.0;t*=t;int i=h*3;return t*t*((double)rw_grad[i]*x+(double)rw_grad[i+1]*y+0.0);}
      float rw_simplex(__constant uchar *p,double x,double y){
          double f=(sqrt(3.0)-1.0)*0.5,g=(3.0-sqrt(3.0))/6.0,s=(x+y)*f;int i=(int)floor(x+s),j=(int)floor(y+s);double t=(double)(i+j)*g;
          double a=x-((double)i-t),b=y-((double)j-t);int dx=a>b?1:0,dy=a>b?0:1;
          int h0=rw_p(p,i+rw_p(p,j))%12,h1=rw_p(p,i+dx+rw_p(p,j+dy))%12,h2=rw_p(p,i+1+rw_p(p,j+1))%12;
          return (float)(70.0*(rw_corner(h0,a,b)+rw_corner(h1,a-(double)dx+g,b-(double)dy+g)+rw_corner(h2,a-1.0+2.0*g,b-1.0+2.0*g)));
      }
      // Keep the shared Perlin body out of hundreds of seeded call sites on Clang drivers.
      #if defined(__clang__)
      __attribute__((noinline))
      #endif
      float rw_perlin(__constant uchar *p,int x,int y,int z,float rx,float ry,float rz,float oy){
        int x0=rw_p(p,x),x1=rw_p(p,x+1),a=rw_p(p,x0+y),b=rw_p(p,x0+y+1),c=rw_p(p,x1+y),d=rw_p(p,x1+y+1);
        float ax=rw_smooth(rx),ay=rw_smooth(oy),az=rw_smooth(rz);
        return rw_lerp(az,rw_lerp(ay,rw_lerp(ax,rw_dot(rw_p(p,a+z),rx,ry,rz),rw_dot(rw_p(p,c+z),rx-1.0f,ry,rz)),rw_lerp(ax,rw_dot(rw_p(p,b+z),rx,ry-1.0f,rz),rw_dot(rw_p(p,d+z),rx-1.0f,ry-1.0f,rz))),rw_lerp(ay,rw_lerp(ax,rw_dot(rw_p(p,a+z+1),rx,ry,rz-1.0f),rw_dot(rw_p(p,c+z+1),rx-1.0f,ry,rz-1.0f)),rw_lerp(ax,rw_dot(rw_p(p,b+z+1),rx,ry-1.0f,rz-1.0f),rw_dot(rw_p(p,d+z+1),rx-1.0f,ry-1.0f,rz-1.0f))));
      }
      """;

  private static final String SEED_HELPERS = """
      float rw_div(float x,float y) { return (float)((double)x/(double)y); }
      float rw_min(float a,float b) {
        if (isnan(a)) return a;
        if (isnan(b)) return b;
        if (a == b && a == 0.0f) return as_float(as_uint(a) | as_uint(b));
        return a < b ? a : b;
      }
      float rw_max(float a,float b) {
        if (isnan(a)) return a;
        if (isnan(b)) return b;
        if (a == b && a == 0.0f) return as_float(as_uint(a) & as_uint(b));
        return a > b ? a : b;
      }
      float rw_clamp(float a,float lo,float hi) { return rw_min(rw_max(a,lo),hi); }
      float2 interval_valid(float2 v) {
        return any(isnan(v)) || v.x > v.y ? (float2)(-INFINITY,INFINITY) : v;
      }
      float2 interval_add(float2 a,float2 b) { return interval_valid(a+b); }
      float2 interval_sub(float2 a,float2 b) { return interval_valid(a-b.yx); }
      float2 interval_min(float2 a,float2 b) {
        return interval_valid((float2)(rw_min(a.x,b.x),rw_min(a.y,b.y)));
      }
      float2 interval_max(float2 a,float2 b) {
        return interval_valid((float2)(rw_max(a.x,b.x),rw_max(a.y,b.y)));
      }
      float2 interval_clamp(float2 a,float lo,float hi) {
        return interval_valid((float2)(rw_clamp(a.x,lo,hi),rw_clamp(a.y,lo,hi)));
      }
      float2 interval_union(float2 a,float2 b) {
        return interval_valid((float2)(rw_min(a.x,b.x),rw_max(a.y,b.y)));
      }
      float2 interval_mul(float2 a,float2 b) {
        if (!all(isfinite(a)) || !all(isfinite(b))) return (float2)(-INFINITY,INFINITY);
        float2 lo=a.x*b, hi=a.y*b;
        return (float2)(fmin(fmin(lo.x,lo.y),fmin(hi.x,hi.y)),
                        fmax(fmax(lo.x,lo.y),fmax(hi.x,hi.y)));
      }
      float2 interval_div(float2 a,float2 b) {
        if (!(b.x>0 || b.y<0) || !all(isfinite(a)) || !all(isfinite(b)))
          return (float2)(-INFINITY,INFINITY);
        float2 lo=(float2)(rw_div(a.x,b.x),rw_div(a.x,b.y));
        float2 hi=(float2)(rw_div(a.y,b.x),rw_div(a.y,b.y));
        return (float2)(fmin(fmin(lo.x,lo.y),fmin(hi.x,hi.y)),
                        fmax(fmax(lo.x,lo.y),fmax(hi.x,hi.y)));
      }
      int rw_seed_perm(__global const uint *p,int i) {
        return (p[(i & 255) >> 2] >> ((i & 3) * 8)) & 255;
      }
      #if defined(__clang__)
      __attribute__((noinline))
      #endif
      float rw_seed_perlin(__global const uint *p, int x, int y, int z,
                           float rx, float ry, float rz, float oy) {
        int x0 = rw_seed_perm(p,x), x1 = rw_seed_perm(p,x+1);
        int a = rw_seed_perm(p,x0+y), b = rw_seed_perm(p,x0+y+1);
        int c = rw_seed_perm(p,x1+y), d = rw_seed_perm(p,x1+y+1);
        float ax = rw_smooth(rx), ay = rw_smooth(oy), az = rw_smooth(rz);
        float rx1 = rx-1.0f, ry1 = ry-1.0f, rz1 = rz-1.0f;
        float a0 = rw_lerp(ax, rw_dot(rw_seed_perm(p,a+z),rx,ry,rz),
                               rw_dot(rw_seed_perm(p,c+z),rx1,ry,rz));
        float b0 = rw_lerp(ax, rw_dot(rw_seed_perm(p,b+z),rx,ry1,rz),
                               rw_dot(rw_seed_perm(p,d+z),rx1,ry1,rz));
        float a1 = rw_lerp(ax, rw_dot(rw_seed_perm(p,a+z+1),rx,ry,rz1),
                               rw_dot(rw_seed_perm(p,c+z+1),rx1,ry,rz1));
        float b1 = rw_lerp(ax, rw_dot(rw_seed_perm(p,b+z+1),rx,ry1,rz1),
                               rw_dot(rw_seed_perm(p,d+z+1),rx1,ry1,rz1));
        return rw_lerp(az, rw_lerp(ay,a0,b0), rw_lerp(ay,a1,b1));
      }
      """;

  private static final String SEED_AXIS_HELPERS = """
      float4 rw_axis_parameter(int block, int axis, double horizontal, double vertical,
                               double frequency, double smear, __global const double *offsets) {
        double coord = (double)block * (axis == 1 ? vertical : horizontal) * frequency;
        double position = rw_wrap(coord) + offsets[axis];
        int lattice = (int)floor(position);
        double relative = position-lattice;
        float fraction = (float)relative;
        float displacement = fraction;
        if (axis == 1) {
          double limit = coord >= 0.0 && coord < relative ? coord : relative;
          displacement = (float)(relative - floor(limit/smear + 0x1.ad7f2ap-24) * smear);
        }
        return (float4)(as_float(lattice),displacement,fraction,0.0f);
      }
      #if defined(__clang__)
      __attribute__((noinline))
      #endif
      float rw_axis_perlin(__global const uint *p, __global const float4 *grid,
                           int pitch, int x, int y, int z) {
        float4 a = grid[x], b = grid[pitch+y], c = grid[2*pitch+z];
        return rw_seed_perlin(p,as_int(a.x),as_int(b.x),as_int(c.x),a.y,b.y,c.y,b.z);
      }
      """;
}

