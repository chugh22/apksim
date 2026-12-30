package dev.apksim.art;

import java.awt.image.BufferedImage;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The computer's GPU, for windows' canvases and AGSL: what GpuFrame needs of it. Metal implements this on Apple Silicon
 * Macs. Without one, or once it has failed, everything is drawn by the software canvas, which is also the reference
 * that GpuTest compares its pictures with.
 */
abstract class Gpu {
  /** What --renderer asked for. AUTO is decided by measurements: see {@link #canvas}. */
  enum Renderer { AUTO, METAL, SOFTWARE }

  /** The GPU could not do it. What it was drawing is drawn again in software. */
  static final class Failed extends RuntimeException {
    Failed(String why) { super(why); }
  }

  /** Memory that the GPU and the CPU share. */
  abstract static class Memory {
    final int id, words;
    final IntBuffer ints;
    Memory(int id, int words, IntBuffer ints) { this.id = id; this.words = words; this.ints = ints; }
    abstract void free();
  }

  abstract String name();
  /** A pipeline's number for a fragment function "f" or a kernel "k". */
  abstract int compile(String source, boolean kernel, boolean fast);
  abstract Memory allocate(int words);
  /** Draws a command list (native/artmetal.m) and waits for it. Answers the GPU's milliseconds. */
  abstract double submit(int[] commands, int length);
  /** Words that a target's row is a multiple of. */
  abstract int alignment();

  // ---- which one ----

  private static volatile Renderer wanted = Renderer.SOFTWARE; // until a launch chooses: tests of the software canvas stay so
  private static Gpu found;
  private static boolean looked;
  private static String why = "not asked for";

  static synchronized void choose(Renderer r) {
    wanted = r;
    looked = false;
    found = null;
    why = "not asked for";
  }
  static Renderer chosen() { return wanted; }

  /** The GPU, or null. Looks for one the first time something is to be drawn with it. */
  static Gpu get() {
    if (wanted == Renderer.SOFTWARE) return null;
    synchronized (Gpu.class) {
      if (looked) return found;
      looked = true;
      try {
        found = (Gpu) Class.forName("dev.apksim.art.Metal").getDeclaredConstructor().newInstance();
        why = null;
        System.err.println("[apksim] art: drawing on " + found.name() + " (Metal)");
      } catch (ReflectiveOperationException | LinkageError e) {
        Throwable cause = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null ? e.getCause() : e;
        why = cause instanceof ClassNotFoundException ? "built without a JDK 22 or newer" : String.valueOf(cause.getMessage());
        if (wanted == Renderer.METAL) System.err.println("[apksim] art: no Metal, drawing in software: " + why);
      }
      return found;
    }
  }

  /** The GPU for a window's canvas, or null to draw it in software. */
  static Gpu canvas() { return wanted == Renderer.METAL ? get() : null; }

  /** Software from here on. */
  static synchronized void failed(Failed e) {
    if (found == null) return;
    System.err.println("[apksim] art: Metal failed, drawing in software from here on: " + e.getMessage());
    why = e.getMessage();
    found = null;
  }

  /** For the control command {@code renderer}: what draws, and how much of it. */
  static synchronized String status() {
    String canvas = found != null && wanted == Renderer.METAL ? "metal" : "software";
    String shaders = found != null ? "metal" : wanted == Renderer.AUTO && !looked ? "auto" : "software";
    String out = "canvas=" + canvas + " agsl=" + shaders;
    if (found == null) return out + (why == null ? "" : " reason=" + why.replace(' ', '_'));
    return out + " device=" + found.name().replace(' ', '_') + " " + found.counters();
  }

  // ---- counters ----

  long frames, draws, fallbacks, compiled, bytes;
  double gpuMillis, compileMillis;

  private synchronized String counters() {
    return String.format(java.util.Locale.ROOT, "frames=%d draws=%d cpuSources=%d pipelines=%d compileMs=%.1f gpuMs=%.1f memoryKb=%d",
        frames, draws, fallbacks, compiled, compileMillis, gpuMillis, bytes >> 10);
  }

  // ---- pipelines ----

  private final Map<String, Object> pipelines = new HashMap<>();

  /** The number of a program's pipeline. One that did not compile fails again without the compiler. */
  synchronized int pipeline(String source, boolean kernel, boolean fast) {
    Object known = pipelines.get(source);
    if (known == null) {
      long start = System.nanoTime();
      try {
        known = compile(kernel ? source : GpuCode.PRELUDE + source, kernel, fast);
        compiled++;
      } catch (Failed e) { known = e; }
      compileMillis += (System.nanoTime() - start) / 1e6;
      pipelines.put(source, known);
      if (known instanceof Failed e) System.err.println("[apksim] art: a shader does not compile for Metal, its colors come from the CPU: " + e.getMessage());
    }
    if (known instanceof Failed e) throw e;
    return (int) known;
  }

  private final java.util.Set<String> said = new java.util.HashSet<>();
  synchronized void unsupported(String what) {
    if (said.add(what)) System.err.println("[apksim] art: on the CPU, for Metal has no " + what);
  }

  // ---- memory ----

  private static final int KEPT = 12, IMAGES = 24 << 20; // free blocks, and words of bitmaps
  private final ArrayDeque<Memory> spare = new ArrayDeque<>();

  /** A block of at least this many words, with whatever its last user left in it. */
  synchronized Memory take(int words) {
    Memory best = null;
    for (Memory m : spare) if (m.words >= words && m.words <= 2L * words + 65_536 && (best == null || m.words < best.words)) best = m;
    if (best != null) { spare.remove(best); return best; }
    Memory made = allocate(words);
    bytes += 4L * made.words;
    return made;
  }

  synchronized void give(Memory m) {
    spare.addLast(m);
    if (spare.size() > KEPT) drop(spare.removeFirst());
  }

  private void drop(Memory m) {
    bytes -= 4L * m.words;
    m.free();
  }

  private record Copy(Memory memory, java.lang.ref.WeakReference<BufferedImage> of) {}
  /** Bitmaps that cannot change by identity hash, least recently used first. */
  private final LinkedHashMap<Integer, java.util.List<Copy>> images = new LinkedHashMap<>(16, .75f, true);
  private int imageWords;

  /** The pixels of an immutable bitmap on the GPU, or null for one that may change. */
  synchronized Memory image(BufferedImage image) {
    if (!(image instanceof Bitmaps.Pixels p) || p.mutable) return null;
    int[] pixels = Bitmaps.pixels(image);
    if (pixels.length > IMAGES / 4) return null;
    var same = images.computeIfAbsent(System.identityHashCode(image), k -> new java.util.ArrayList<>(1));
    for (Copy c : same) if (c.of.get() == image) return c.memory;
    Memory m = allocate(pixels.length);
    m.ints.put(0, pixels);
    bytes += 4L * m.words;
    imageWords += m.words;
    same.add(new Copy(m, new java.lang.ref.WeakReference<>(image)));
    return m;
  }

  /** Between frames only: a command list names its buffers by number. */
  synchronized void tidy() {
    if (imageWords <= IMAGES && !gone()) return;
    for (Iterator<java.util.List<Copy>> i = images.values().iterator(); i.hasNext();) {
      var same = i.next();
      boolean full = imageWords > IMAGES;
      same.removeIf(c -> {
        if (!full && c.of.get() != null) return false;
        imageWords -= c.memory.words;
        drop(c.memory);
        return true;
      });
      if (same.isEmpty()) i.remove();
    }
  }
  private boolean gone() {
    for (var same : images.values()) for (Copy c : same) if (c.of.get() == null) return true;
    return false;
  }

  int open; // frames being drawn

  /** A quiet app keeps no buffers. The compiled pipelines stay. */
  static void idle() {
    Gpu g;
    synchronized (Gpu.class) { g = found; }
    if (g != null) synchronized (g) {
      if (g.open > 0) return;
      while (!g.spare.isEmpty()) g.drop(g.spare.removeFirst());
      for (var same : g.images.values()) for (Copy c : same) g.drop(c.memory);
      g.images.clear();
      g.imageWords = 0;
    }
  }
}
