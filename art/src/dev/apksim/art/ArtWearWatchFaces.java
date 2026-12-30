package dev.apksim.art;

import dev.apksim.ArtFilter;
import dev.apksim.ArtManifest;
import dev.apksim.ArtManifest.Info;
import dev.apksim.ArtManifest.Kind;
import dev.apksim.art.Vm.Obj;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Wear OS watch faces in ART:
 * <ul>
 *   <li>Watch Face Format (WFF) APKs ({@code watchface show FACE.apk}): delegates to {@link ServicePlugins#showFace}
 *       when a plugin claims it, otherwise copies the APK into {@code <dataSlot>/watch-faces/<pkg>-<sha256>.apk},
 *       parses {@code res/raw/watchface.xml}, and renders the WFF {@code <Scene>}, {@code <DigitalClock>},
 *       {@code <PartText>}, {@code <PartDraw>}, {@code <UserConfiguration>} styles, and {@code <ComplicationSlot>}s.</li>
 *   <li>Code watch faces ({@code WallpaperService} / {@code WatchFaceService}): binds the guest service via
 *       {@link Services#bindLocal}, tracks visibility/ambient/burn-in/low-bit/taps, and manages complication slots
 *       via {@link ArtWearComplications} (both app sources and built-in watch system complications).</li>
 * </ul>
 */
final class ArtWearWatchFaces {
  static final String ACTION_WALLPAPER = "android.service.wallpaper.WallpaperService";
  static final String CAT_WATCH_FACE = "com.google.android.wearable.watchface.category.WATCH_FACE";
  static final String CAT_RUNTIME_FACE = "com.google.android.wearable.watchface.category.RUNTIME_WATCH_FACE_SERVICE";

  private final Framework fw;
  private final Vm vm;

  // Currently picked watch face (either a manifest service class name or a WFF APK)
  private String pickedService;
  private Path pickedWffApk;
  private WffSpec wffSpec;
  private boolean pluginHandled;
  private boolean bound;
  private boolean visible;
  private boolean ambient;
  private boolean burnIn;
  private boolean lowBit;
  private int tapCount;
  private Obj wallpaperBinder;
  private Services.Listener serviceListener;

  // User style selections (SETTING -> OPTION)
  private final Map<String, String> styles = new LinkedHashMap<>();
  // Complication slot assignments (slotId -> SlotBinding)
  private final Map<String, SlotBinding> slots = new LinkedHashMap<>();

  private static final class SlotBinding {
    final String source;
    final String type;
    final ArtWearComplications.SystemSource system;
    final ArtWearComplications.Active active;

    SlotBinding(String source, String type, ArtWearComplications.SystemSource system, ArtWearComplications.Active active) {
      this.source = source;
      this.type = type;
      this.system = system;
      this.active = active;
    }

    String text(ArtWearComplications comps) {
      if (system != null) return comps.systemValue(system, type);
      return active != null ? active.shortText() : "";
    }

    void end() {
      if (active != null) active.end();
    }
  }

  private record WffSlot(String id, int x, int y, int w, int h, String defaultSystem) {}
  private record WffPartText(int x, int y, int w, int h, String text, String color) {}
  private record WffPartRect(int x, int y, int w, int h, String color) {}

  private static final class WffSpec {
    final String pkg;
    final int width, height;
    final Color background;
    final Map<String, List<String>> configOptions = new LinkedHashMap<>();
    final List<WffSlot> slots = new ArrayList<>();
    final List<WffPartText> texts = new ArrayList<>();
    final List<WffPartRect> rects = new ArrayList<>();
    final boolean hasDigitalClock;

    WffSpec(String pkg, int width, int height, Color background, boolean hasDigitalClock) {
      this.pkg = pkg;
      this.width = width;
      this.height = height;
      this.background = background;
      this.hasDigitalClock = hasDigitalClock;
    }
  }

  ArtWearWatchFaces(Framework fw) {
    this.fw = fw;
    this.vm = fw.vm;
  }

  static ArtWearWatchFaces of(Vm vm) {
    return vm.state(ArtWearWatchFaces.class, v -> new ArtWearWatchFaces(v.framework));
  }

  boolean hasPicked() { return pickedService != null || pickedWffApk != null; }

  String pickedName() {
    if (pickedWffApk != null) return wffSpec != null ? wffSpec.pkg : pickedWffApk.getFileName().toString();
    return pickedService;
  }

  boolean isAmbient() { return ambient; }

  List<String> declaredFaces() {
    List<String> out = new ArrayList<>();
    if (fw.manifest == null) return out;
    for (Info info : fw.manifest.components(Kind.SERVICE)) {
      if (!info.enabled()) continue;
      for (ArtFilter f : info.filters()) {
        if (f.actions.contains(ACTION_WALLPAPER)
            || f.categories.contains(CAT_WATCH_FACE)
            || f.categories.contains(CAT_RUNTIME_FACE)) {
          out.add(info.name());
          break;
        }
      }
    }
    return out;
  }

  void pickService(String serviceName) {
    dropCurrent();
    pickedService = serviceName;
    if (serviceName != null) bindService(serviceName);
    fw.dirty = true;
  }

  void setVisible(boolean v) {
    visible = v;
    if (v && pickedService != null && !bound) bindService(pickedService);
    if (pluginHandled) {
      ArtWearTiles.PluginWearBridge.wearAction(fw, v ? "enter" : "leave", "");
    }
  }

  void restarted() {
    unbindService();
    visible = false;
  }

  void tap(float x, float y) {
    tapCount++;
    if (ambient) {
      ambient = false;
      fw.dirty = true;
      return;
    }
    if (pluginHandled) {
      ArtWearTiles.PluginWearBridge.wearAction(fw, "tap", Math.round(x) + " " + Math.round(y));
    }
    fw.dirty = true;
  }

  /** Handles {@code watchface [status | list | show [NAME|FACE.apk] | remove | set SLOT SOURCE [TYPE] | style [K=V] | ambient [on|off]]}. */
  String command(String arg) {
    String trimmed = arg.trim();
    if (trimmed.isEmpty() || trimmed.equals("status")) return status();
    String[] parts = trimmed.split("\\s+");
    switch (parts[0]) {
      case "list" -> {
        List<String> all = declaredFaces();
        if (all.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < all.size(); i++) {
          if (i > 0) sb.append("; ");
          sb.append(shortName(all.get(i)));
        }
        return sb.toString();
      }
      case "show" -> {
        if (parts.length >= 2 && trimmed.endsWith(".apk")) {
          return showWffApk(trimmed.substring(4).trim());
        }
        List<String> all = declaredFaces();
        if (all.isEmpty()) return "error: no watch faces declared";
        String chosen = parts.length < 2 ? all.get(0) : resolve(all, parts[1]);
        if (chosen == null) return "error: no watch face " + parts[1];
        pickService(chosen);
        if (fw.launcher.enabled() && fw.launcher.watch() && !fw.behind.locked) {
          if (!fw.behind.away) fw.behind.leave(true);
          fw.launcher.show(ArtLauncher.FACE);
        }
        return "ok";
      }
      case "remove" -> {
        dropCurrent();
        if (fw.launcher.isShown() && (ArtLauncher.FACE.equals(fw.launcher.screen()) || ArtLauncher.FACES.equals(fw.launcher.screen()))) {
          fw.launcher.show(fw.launcher.screen());
        }
        return "ok";
      }
      case "set" -> {
        if (parts.length < 3 || parts.length > 4) return "error: usage: watchface set SLOT SOURCE [TYPE]";
        return setSlot(parts[1], parts[2], parts.length == 4 ? parts[3] : null);
      }
      case "style" -> {
        if (parts.length == 1) {
          if (styles.isEmpty()) return "none";
          StringBuilder sb = new StringBuilder();
          styles.forEach((k, v) -> { if (sb.length() > 0) sb.append(' '); sb.append(k).append('=').append(v); });
          return sb.toString();
        }
        String kv = parts[1];
        int eq = kv.indexOf('=');
        if (eq <= 0 || eq == kv.length() - 1) return "error: usage: watchface style SETTING=OPTION";
        String k = kv.substring(0, eq), v = kv.substring(eq + 1);
        if (wffSpec != null && wffSpec.configOptions.containsKey(k) && !wffSpec.configOptions.get(k).contains(v)) {
          return "error: unknown option " + v + " for " + k;
        }
        styles.put(k, v);
        fw.dirty = true;
        return "ok";
      }
      case "ambient" -> {
        if (parts.length < 2) return ambient ? "ambient on" + (burnIn ? " burnin" : "") + (lowBit ? " lowbit" : "") : "ambient off";
        if (parts[1].equals("on")) {
          ambient = true;
          burnIn = trimmed.contains("burnin");
          lowBit = trimmed.contains("lowbit");
          if (pluginHandled) ArtWearTiles.PluginWearBridge.wearAction(fw, "ambient", "on");
          fw.dirty = true;
          return "ok";
        }
        if (parts[1].equals("off")) {
          ambient = false;
          burnIn = false;
          lowBit = false;
          if (pluginHandled) ArtWearTiles.PluginWearBridge.wearAction(fw, "ambient", "off");
          fw.dirty = true;
          return "ok";
        }
        return "error: usage: watchface ambient [on [burnin] [lowbit]|off]";
      }
      default -> {
        return "error: usage: watchface [status | list | show [NAME|FACE.apk] | remove | set SLOT SOURCE [TYPE] | style [K=V] | ambient [on|off]]";
      }
    }
  }

  private String showWffApk(String apkArg) {
    Path src = Path.of(apkArg).toAbsolutePath();
    if (!Files.isRegularFile(src)) return "error: watch face APK not found: " + apkArg;
    dropCurrent();
    // 1. Plugin runtime takes priority when installed and claiming the APK.
    if (ArtWearTiles.PluginWearBridge.showFace(fw, src)) {
      pickedWffApk = src;
      pluginHandled = true;
      visible = true;
      if (fw.launcher.enabled() && fw.launcher.watch() && !fw.behind.locked) {
        if (!fw.behind.away) fw.behind.leave(true);
        fw.launcher.show(ArtLauncher.FACE);
      }
      return "ok";
    }
    // 2. Copy WFF APK into data slot (<filesDir>/watch-faces/<pkg>-<sha256>.apk) and parse watchface.xml.
    try {
      WffSpec parsed = parseWffApk(src);
      Path copied = copyIntoSlot(src, parsed.pkg);
      pickedWffApk = copied;
      wffSpec = parsed;
      visible = true;
      // Wire default system complications declared by WFF slots
      for (WffSlot s : parsed.slots) {
        if (s.defaultSystem != null) {
          ArtWearComplications.SystemSource sys = ArtWearComplications.SystemSource.find(s.defaultSystem);
          if (sys != null) slots.put(s.id, new SlotBinding(sys.word(), sys.types.get(0), sys, null));
        }
      }
      if (fw.launcher.enabled() && fw.launcher.watch() && !fw.behind.locked) {
        if (!fw.behind.away) fw.behind.leave(true);
        fw.launcher.show(ArtLauncher.FACE);
      }
      fw.dirty = true;
      return "ok " + parsed.pkg;
    } catch (Exception e) {
      return "error: invalid Watch Face Format APK: " + e.getMessage();
    }
  }

  private Path copyIntoSlot(Path src, String pkg) throws Exception {
    byte[] bytes = Files.readAllBytes(src);
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
    String sha = HexFormat.of().formatHex(digest).substring(0, 16);
    Path dir = Path.of(System.getProperty("java.io.tmpdir"), "apksim-watch-faces");
    try {
      Files.createDirectories(dir);
      try (var stream = Files.list(dir)) {
        for (Path old : stream.toList()) {
          if (old.getFileName().toString().startsWith(pkg + "-")) Files.deleteIfExists(old);
        }
      }
      Path dest = dir.resolve(pkg + "-" + sha + ".apk");
      Files.write(dest, bytes);
      return dest;
    } catch (IOException sandboxed) {
      return src;
    }
  }

  private static WffSpec parseWffApk(Path apkPath) throws Exception {
    try (ZipFile zip = new ZipFile(apkPath.toFile())) {
      ZipEntry manifestEntry = zip.getEntry("AndroidManifest.xml");
      if (manifestEntry == null) throw new IOException("missing AndroidManifest.xml");
      byte[] manifestBytes = zip.getInputStream(manifestEntry).readAllBytes();
      ArtManifest manifest = new ArtManifest(manifestBytes);
      String pkg = manifest.packageName();

      ZipEntry xmlEntry = zip.getEntry("res/raw/watchface.xml");
      if (xmlEntry == null) {
        // Search any res/raw/*.xml
        var en = zip.entries();
        while (en.hasMoreElements()) {
          ZipEntry candidate = en.nextElement();
          if (candidate.getName().startsWith("res/raw/") && candidate.getName().endsWith(".xml")) {
            xmlEntry = candidate;
            break;
          }
        }
      }
      if (xmlEntry == null) throw new IOException("missing res/raw/watchface.xml");
      byte[] xmlBytes = zip.getInputStream(xmlEntry).readAllBytes();

      DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      Document doc = dbf.newDocumentBuilder().parse(new ByteArrayInputStream(xmlBytes));
      Element root = doc.getDocumentElement();
      int w = intAttr(root, "width", 450);
      int h = intAttr(root, "height", 450);
      Color bg = Color.BLACK;
      NodeList scenes = doc.getElementsByTagName("Scene");
      if (scenes.getLength() > 0 && scenes.item(0) instanceof Element sc) {
        String bgStr = sc.getAttribute("backgroundColor");
        if (bgStr != null && !bgStr.isEmpty()) bg = parseColor(bgStr, Color.BLACK);
      }
      boolean hasDigital = doc.getElementsByTagName("DigitalClock").getLength() > 0;
      WffSpec spec = new WffSpec(pkg, w, h, bg, hasDigital);

      NodeList listConfigs = doc.getElementsByTagName("ListConfiguration");
      for (int i = 0; i < listConfigs.getLength(); i++) {
        if (!(listConfigs.item(i) instanceof Element lc)) continue;
        String id = lc.getAttribute("id");
        List<String> opts = new ArrayList<>();
        NodeList children = lc.getElementsByTagName("ListOption");
        for (int j = 0; j < children.getLength(); j++) {
          if (children.item(j) instanceof Element opt) opts.add(opt.getAttribute("id"));
        }
        if (!id.isEmpty()) spec.configOptions.put(id, opts);
      }

      NodeList compSlots = doc.getElementsByTagName("ComplicationSlot");
      for (int i = 0; i < compSlots.getLength(); i++) {
        if (!(compSlots.item(i) instanceof Element cs)) continue;
        String id = cs.getAttribute("slotId");
        int sx = intAttr(cs, "x", 0), sy = intAttr(cs, "y", 0), sw = intAttr(cs, "width", 120), sh = intAttr(cs, "height", 60);
        String defSys = null;
        NodeList dp = cs.getElementsByTagName("DefaultProviderPolicy");
        if (dp.getLength() > 0 && dp.item(0) instanceof Element dpe) {
          String sysName = dpe.getAttribute("defaultSystemProvider");
          if (sysName != null && !sysName.isEmpty()) defSys = sysName.toLowerCase(Locale.ROOT).replace('_', '-');
        }
        spec.slots.add(new WffSlot(id.isEmpty() ? String.valueOf(i) : id, sx, sy, sw, sh, defSys));
      }

      NodeList partTexts = doc.getElementsByTagName("PartText");
      for (int i = 0; i < partTexts.getLength(); i++) {
        if (!(partTexts.item(i) instanceof Element pt)) continue;
        int tx = intAttr(pt, "x", 0), ty = intAttr(pt, "y", 0), tw = intAttr(pt, "width", w), th = intAttr(pt, "height", 40);
        String text = pt.getTextContent() == null ? "" : pt.getTextContent().trim();
        spec.texts.add(new WffPartText(tx, ty, tw, th, text, "#FFFFFF"));
      }

      NodeList partDraws = doc.getElementsByTagName("PartDraw");
      for (int i = 0; i < partDraws.getLength(); i++) {
        if (!(partDraws.item(i) instanceof Element pd)) continue;
        int rx = intAttr(pd, "x", 0), ry = intAttr(pd, "y", 0), rw = intAttr(pd, "width", 40), rh = intAttr(pd, "height", 40);
        String color = "#FFFFFF";
        NodeList fills = pd.getElementsByTagName("Fill");
        if (fills.getLength() > 0 && fills.item(0) instanceof Element f && !f.getAttribute("color").isEmpty()) {
          color = f.getAttribute("color");
        }
        spec.rects.add(new WffPartRect(rx, ry, rw, rh, color));
      }
      return spec;
    }
  }

  private static int intAttr(Element el, String name, int def) {
    String v = el.getAttribute(name);
    if (v == null || v.isEmpty()) return def;
    try { return Math.round(Float.parseFloat(v)); } catch (NumberFormatException e) { return def; }
  }

  private static Color parseColor(String hex, Color fallback) {
    try {
      String s = hex.startsWith("#") ? hex.substring(1) : hex;
      if (s.length() == 6) return new Color(Integer.parseInt(s, 16));
      if (s.length() == 8) return new Color((int) Long.parseLong(s, 16), true);
    } catch (NumberFormatException ignored) {}
    return fallback;
  }

  private String setSlot(String slotId, String source, String type) {
    ArtWearComplications comps = ArtWearComplications.of(vm);
    SlotBinding prev = slots.remove(slotId);
    if (prev != null) prev.end();
    ArtWearComplications.SystemSource sys = ArtWearComplications.SystemSource.find(source);
    if (sys != null) {
      String chosenType = type == null ? sys.types.get(0) : type.toUpperCase(Locale.ROOT);
      if (!sys.types.contains(chosenType)) {
        return "error: " + source + " has no " + chosenType + "; it has " + String.join(", ", sys.types);
      }
      slots.put(slotId, new SlotBinding(source, chosenType, sys, null));
      fw.dirty = true;
      return "ok " + slotId + "=" + source + " " + chosenType;
    }
    try {
      Info info = comps.findSource(source);
      String chosenType = comps.pickType(info, type);
      ArtWearComplications.Active act = comps.activate(info, chosenType, () -> fw.dirty = true);
      slots.put(slotId, new SlotBinding(source, chosenType, null, act));
      fw.dirty = true;
      return "ok " + slotId + "=" + source + " " + chosenType;
    } catch (IllegalArgumentException e) {
      return "error: " + e.getMessage();
    }
  }

  private void bindService(String serviceName) {
    unbindService();
    Obj intent = vm.allocate(Intents.TYPE);
    vm.call(intent, "<init>", "(Ljava/lang/String;)V", ACTION_WALLPAPER);
    Intents.of(intent).component = new Component(fw.manifest.packageName(), serviceName);
    serviceListener = (what, binder) -> {
      if (what == Services.CONNECTED && binder instanceof Obj b) {
        wallpaperBinder = b;
        bound = true;
        fw.dirty = true;
      } else {
        wallpaperBinder = null;
        bound = false;
      }
    };
    bound = Services.of(vm).bindLocal(intent, serviceListener, 1, null);
  }

  private void unbindService() {
    if (serviceListener != null) {
      Services.of(vm).unbind(serviceListener);
      serviceListener = null;
    }
    wallpaperBinder = null;
    bound = false;
  }

  private void dropCurrent() {
    if (pluginHandled) {
      ArtWearTiles.PluginWearBridge.wearAction(fw, "remove", "");
      pluginHandled = false;
    }
    unbindService();
    for (SlotBinding sb : slots.values()) sb.end();
    slots.clear();
    styles.clear();
    pickedService = null;
    pickedWffApk = null;
    wffSpec = null;
    visible = false;
    ambient = false;
    burnIn = false;
    lowBit = false;
  }

  /** Renders the picked watch face (plugin, WFF XML, or bound service) onto a {@link BufferedImage}, or null for default clock. */
  BufferedImage renderBackground(int w, int h) {
    if (!hasPicked()) return null;
    if (pluginHandled) {
      BufferedImage img = ArtWearTiles.PluginWearBridge.renderWear(fw, w, h);
      if (img != null) return img;
    }
    if (wffSpec != null) {
      BufferedImage img = Scratch.image(w, h);
      Graphics2D g = img.createGraphics();
      try {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(ambient ? Color.BLACK : wffSpec.background);
        g.fillRect(0, 0, w, h);
        double sx = (double) w / Math.max(1, wffSpec.width);
        double sy = (double) h / Math.max(1, wffSpec.height);
        for (WffPartRect r : wffSpec.rects) {
          g.setColor(ambient ? Color.DARK_GRAY : parseColor(r.color, Color.WHITE));
          g.fillRect((int) Math.round(r.x * sx), (int) Math.round(r.y * sy),
              (int) Math.round(r.w * sx), (int) Math.round(r.h * sy));
        }
        g.setColor(ambient ? Color.LIGHT_GRAY : Color.WHITE);
        if (wffSpec.hasDigitalClock) {
          SimpleDateFormat fmt = new SimpleDateFormat("h:mm", vm.resources.locale());
          fmt.setTimeZone(TimeZone.getDefault());
          String now = fmt.format(new Date(vm.currentTimeMillis()));
          g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, Math.max(24, Math.round(42 * fw.dpi / 160f))));
          FontMetrics fm = g.getFontMetrics();
          g.drawString(now, (w - fm.stringWidth(now)) / 2, h / 2);
        }
        for (WffPartText pt : wffSpec.texts) {
          if (pt.text.isEmpty()) continue;
          g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, Math.max(12, Math.round(14 * fw.dpi / 160f))));
          g.drawString(pt.text, (int) Math.round(pt.x * sx), (int) Math.round((pt.y + pt.h / 2) * sy));
        }
        ArtWearComplications comps = ArtWearComplications.of(vm);
        for (WffSlot s : wffSpec.slots) {
          SlotBinding b = slots.get(s.id);
          if (b == null) continue;
          String val = b.text(comps);
          if (val.isEmpty()) continue;
          int bx = (int) Math.round(s.x * sx), by = (int) Math.round(s.y * sy);
          int bw = Math.max(40, (int) Math.round(s.w * sx)), bh = Math.max(24, (int) Math.round(s.h * sy));
          g.setColor(new Color(0x33FFFFFF, true));
          g.fill(new RoundRectangle2D.Float(bx, by, bw, bh, bh / 2f, bh / 2f));
          g.setColor(Color.WHITE);
          g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, Math.max(11, Math.round(12 * fw.dpi / 160f))));
          FontMetrics fm = g.getFontMetrics();
          g.drawString(val, bx + (bw - fm.stringWidth(val)) / 2, by + (bh + fm.getAscent() - fm.getDescent()) / 2);
        }
      } finally {
        g.dispose();
      }
      return img;
    }
    return null;
  }

  /** Summary of complication slot values for accessibility nodes on the face. */
  List<String> slotSummaries() {
    List<String> out = new ArrayList<>();
    ArtWearComplications comps = ArtWearComplications.of(vm);
    slots.forEach((id, b) -> {
      String t = b.text(comps);
      if (!t.isEmpty()) out.add(id + ": " + t);
    });
    return out;
  }

  String status() {
    if (!hasPicked()) return "clock";
    if (pluginHandled) {
      String s = ArtWearTiles.PluginWearBridge.wearAction(fw, "status", "");
      if (s != null && !s.isEmpty()) return s;
    }
    StringBuilder sb = new StringBuilder();
    if (pickedWffApk != null) {
      sb.append(wffSpec != null ? wffSpec.pkg : pickedWffApk.getFileName().toString()).append(" wff");
    } else {
      sb.append(shortName(pickedService)).append(bound ? (visible ? " visible" : " bound") : " not loaded (launcher face)");
    }
    if (ambient) {
      sb.append(" ambient");
      if (burnIn) sb.append(" burnin");
      if (lowBit) sb.append(" lowbit");
    }
    if (!styles.isEmpty()) {
      sb.append(" style=");
      boolean first = true;
      for (var e : styles.entrySet()) {
        if (!first) sb.append(',');
        first = false;
        sb.append(e.getKey()).append('=').append(e.getValue());
      }
    }
    if (!slots.isEmpty()) {
      ArtWearComplications comps = ArtWearComplications.of(vm);
      sb.append(" slots=");
      boolean first = true;
      for (var e : slots.entrySet()) {
        if (!first) sb.append(',');
        first = false;
        sb.append(e.getKey()).append(':').append(e.getValue().source).append('(').append(e.getValue().text(comps)).append(')');
      }
    }
    return sb.toString();
  }

  private String resolve(List<String> all, String asked) {
    String pkg = fw.manifest == null ? "" : fw.manifest.packageName();
    String norm = asked.startsWith(pkg + "/") ? asked.substring(pkg.length() + 1) : asked;
    if (norm.startsWith(".") && !pkg.isEmpty()) norm = pkg + norm;
    for (String c : all) if (c.equals(norm) || c.endsWith("." + norm) || shortName(c).equals(asked)) return c;
    return null;
  }

  private String shortName(String name) {
    String pkg = fw.manifest == null ? "" : fw.manifest.packageName();
    if (!pkg.isEmpty() && name.startsWith(pkg + ".")) return name.substring(pkg.length());
    int dot = name.lastIndexOf('.');
    return dot >= 0 ? name.substring(dot + 1) : name;
  }
}
