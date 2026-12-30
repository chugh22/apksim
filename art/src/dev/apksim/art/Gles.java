package dev.apksim.art;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * OpenGL ES on the GPU, for the contexts of {@link SoftwareEgl}, which keeps EGL itself: handles, windows, pacing and what a
 * swap presents. The implementation is ANGLE on Metal (art/ffm/Angle.java, which needs the foreign function API).
 * Without the library, or with {@code --renderer software}, a context is {@link SoftwareTriangles}.
 */
abstract class Gles {
  /** What a SurfaceTexture or an EGLImage needs of a context, on the GPU or not. */
  interface Target {
    /** Binds an external texture, with these pixels when there are any. */
    boolean external(int id, Textures.Frame frame);
    void deleteTexture(int id);
    /** Gives the texture that is bound to a target an EGLImage's pixels. */
    boolean image(int target, Textures.Frame frame);
  }

  abstract static class Context implements Target {
    /** Makes it the calling thread's context. False if the library refuses. */
    abstract boolean bind(SoftwareEgl.Surface draw, SoftwareEgl.Surface read);
    abstract void unbind();
    /** A call with Java's arguments. {@link Platform#MISSING} for a name it does not have. */
    abstract Object gl(String name, Object[] a);
    /** A call with the arguments in an ARM64 processor's registers and on its stack. */
    abstract long gl(String name, ArmCpu cpu, ArmMemory mem, ArmLibc libc);
    /** An error for glGetError that was found outside the library. */
    abstract void error(int code);
    /** Copies the surface into its pixels, top row first. False when the device is lost. */
    abstract boolean read(SoftwareEgl.Surface s);
    abstract void release();
  }

  abstract Context context(Context share);
  /** Frees a surface's buffers on the GPU. A context that has them current keeps them until it is unbound. */
  abstract void release(SoftwareEgl.Surface s);
  abstract String name();

  private static Gles found;
  private static boolean looked;
  // The control thread must never wait on the EGL initialization lock to report progress.
  private static volatile String report;

  /** The GPU's OpenGL ES, or null. The first context looks for it. */
  static Gles get() {
    if (Gpu.chosen() == Gpu.Renderer.SOFTWARE) return null;
    synchronized (Gles.class) {
      if (looked) return found;
      looked = true;
      report = "gles=initializing";
      try {
        found = opened = (Gles) Class.forName("dev.apksim.art.Angle").getDeclaredConstructor().newInstance();
        report = "gles=metal glesDevice=" + found.name().replace(' ', '_');
        System.err.println("[apksim] art: OpenGL ES on " + found.name());
      } catch (ReflectiveOperationException | LinkageError e) {
        Throwable cause = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null ? e.getCause() : e;
        String why = cause instanceof ClassNotFoundException ? "built without a JDK 22 or newer" : String.valueOf(cause.getMessage());
        report = "gles=software glesReason=" + why.replace(' ', '_');
        System.err.println("[apksim] art: OpenGL ES in software: " + why);
      }
      return found;
    }
  }

  private static Gles opened; // also after a failure: what it made still has to be freed
  static synchronized Gles opened() { return opened; }

  /** No GPU for the contexts from here on. Those that exist report EGL_CONTEXT_LOST at their next swap. */
  static synchronized void failed(String reason) {
    if (found == null) return;
    System.err.println("[apksim] art: OpenGL ES on the GPU failed, new contexts are in software: " + reason);
    found = null;
    report = "gles=software glesReason=" + reason.replace(' ', '_');
  }

  private static Set<String> table;

  /** Whether an address can be given out for a function that software contexts lack. Does not open the library. */
  static synchronized boolean offers(String name) {
    if (Gpu.chosen() == Gpu.Renderer.SOFTWARE || (looked ? found == null : library() == null)) return false;
    if (table == null) {
      table = new java.util.HashSet<>();
      for (String line : table()) table.add(line.substring(0, line.indexOf(' ')));
    }
    return table.contains(name);
  }

  /** gles.txt without its comments. */
  static java.util.List<String> table() {
    try (var in = Gles.class.getResourceAsStream("gles.txt")) {
      return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines().filter(l -> !l.startsWith("#")).toList();
    } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
  }

  static String status() {
    String status = report;
    if (status != null) return status;
    return Gpu.chosen() == Gpu.Renderer.SOFTWARE ? "gles=software" : "gles=auto";
  }

  /** The folder with ANGLE's two libraries, or null: the places that scripts/gles.sh and dev.apksim.gl.Gl look in. */
  static Path library() {
    String explicit = System.getProperty("apksim.gles.dir"), runtime = System.getProperty("apksim.runtime"),
        installed = System.getProperty("apksim.gles.installed"), sdk = System.getProperty("apksim.gles.sdk");
    for (String d : new String[]{explicit, runtime == null ? null : runtime + "/gles", installed,
        sdk == null || sdk.isEmpty() ? null : sdk + "/emulator/lib64/gles_angle",
        System.getProperty("user.home") + "/Library/Android/sdk/emulator/lib64/gles_angle"}) {
      if (d == null || d.isEmpty()) continue;
      Path p = Path.of(d);
      if (Files.isReadable(p.resolve("libEGL.dylib")) && Files.isReadable(p.resolve("libGLESv2.dylib"))) return p;
    }
    return null;
  }
}
