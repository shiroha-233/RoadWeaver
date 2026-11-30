package net.shiroha233.roadweaver.terrain.opencl;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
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
  private final RandomState state;
  private final IdentityHashMap<Object, String> names = new IdentityHashMap<>();
  private final StringBuilder source = new StringBuilder();
  private int next;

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
    return "#pragma OPENCL EXTENSION cl_khr_fp64 : enable\n#pragma OPENCL FP_CONTRACT OFF\n"
        + HELPERS
        + source
        + kernels;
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
    return define(key, body, "int x,int y,int z");
  }

  private String call(DensityFunction f) {
    return function(f) + "(x,y,z)";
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
            case DIV -> "a/b";
            case MIN -> "fmin(a,b)";
            case MAX -> "fmax(a,b)";
          };
      body = "float a=" + a + ",b=" + b + ";return " + expr + ";";
    } else if (node instanceof UnaryFunction n) {
      String expr =
          switch (n.type()) {
            case ABS -> "fabs(a)";
            case SQUARE -> "a*a";
            case CUBE -> "a*a*a";
            case SQRT -> "sqrt(a)";
            case HALF_NEGATIVE -> "a>0.0f?a:a*0.5f";
            case QUARTER_NEGATIVE -> "a>0.0f?a:a*0.25f";
            case RECIPROCAL -> "1.0f/a";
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
      body = "return clamp(" + call(n.input()) + "," + f(n.min()) + "," + f(n.max()) + ");";
    } else if (node instanceof LerpFunction n) {
      body =
          "float a="
              + call(n.alpha())
              + ",b="
              + call(n.first())
              + ",c="
              + call(n.second())
              + ";return rw_lerp(a,b,c);";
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
      String[] xyz = {"x", "y", "z"};
      xyz[n.axis().ordinal()] = Integer.toString(n.coordinate());
      body = "return " + function(n.input()) + "(" + String.join(",", xyz) + ");";
    } else if (node instanceof FindTopSurfaceFunction n) {
      String density = function(n.density()), upper = function(n.upperBound());
      body =
          "int top=(int)floor("
              + upper
              + "(x,0,z)/"
              + f(n.cellHeight())
              + ")*"
              + n.cellHeight()
              + ";for(int yy=top;yy>="
              + n.lowerBound()
              + ";yy-="
              + n.cellHeight()
              + ")if("
              + density
              + "(x,yy,z)>0.0f)return (float)yy;return "
              + f(n.lowerBound())
              + ";";
    } else if (node instanceof InterpolatedFunction n) {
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
              + ");";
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
      body = "return " + noise(noise) + "(" + xyz + ")*4.0f;";
    } else if (node instanceof SplineFunction n) {
      return spline(n.spline());
    } else if (node instanceof BlendedNoise) {
      return sampler(state.getSampler(node));
    } else if (node instanceof PowFunction n) {
      body =
          "return (float)pow((double)" + call(n.base()) + ",(double)" + call(n.exponent()) + ");";
    } else if (node instanceof RoundFunction n) {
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
    } else {
      throw new UnsupportedOperationException(
          "Unsupported 26.3 density node: " + node.getClass().getName());
    }
    return define(node, body);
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
              + ");");
    }
    if (s instanceof BinaryFunction.ConstAddSampler n) {
      return define(s, "return " + sampler(n.left()) + "(x,y,z)+" + f(n.right()) + ";");
    }
    if (s instanceof ClampFunction.Sampler n) {
      return define(
          s,
          "return clamp(" + sampler(n.input()) + "(x,y,z)," + f(n.min()) + "," + f(n.max()) + ");");
    }
    if (s instanceof LerpFunction.Sampler n) {
      return define(
          s,
          "return rw_lerp("
              + sampler(n.alpha())
              + "(x,y,z),"
              + sampler(n.first())
              + "(x,y,z),"
              + sampler(n.second())
              + "(x,y,z));");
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
      vals.add(spline(v) + "(x,y,z)");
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
          .append(",a=(t-")
          .append(f(loc[i]))
          .append(")/h,v0=")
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
            .append(");");
      }
      return define(noise, b + "return v;", "double x,double y,double z");
    }
    if (!(noise instanceof PerlinNoise)) {
      throw new UnsupportedOperationException("Unsupported noise " + noise.getClass());
    }
    String perm = "perm" + next++;
    byte[] p = (byte[]) read(noise, "perms");
    source.append("__constant uchar ").append(perm).append("[256]={");
    for (byte v : p) {
      source.append(v & 255).append(',');
    }
    source.append("};\n");
    String body =
        "double xx=rw_wrap(x)+"
            + d(((Number) read(noise, "offsetX")).doubleValue())
            + ",yy=rw_wrap(y)+"
            + d(((Number) read(noise, "offsetY")).doubleValue())
            + ",zz=rw_wrap(z)+"
            + d(((Number) read(noise, "offsetZ")).doubleValue())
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
    body += "return rw_perlin(" + perm + ",ix,iy,iz,rx,ry,rz,oy);";
    return define(noise, body, "double x,double y,double z");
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
}
