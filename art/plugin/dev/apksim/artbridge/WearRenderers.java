package dev.apksim.artbridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.View;
import android.widget.TextView;
import dev.apksim.art.ServicePlugins;
import dev.apksim.plugin.TileRenderer;
import dev.apksim.plugin.WatchFaceRenderer;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipFile;

/** One visible plugin surface and its registrations, scoped to one application. */
final class WearRenderers {
  final List<TileRenderer> tiles = new ArrayList<>();
  final List<WatchFaceRenderer> faces = new ArrayList<>();
  private record Instance(ComponentName service, int id) {}
  private final Map<Instance, Integer> added = new LinkedHashMap<>();

  synchronized List<ServicePlugins.ActiveTile> activeTiles() {
    List<ServicePlugins.ActiveTile> result = new ArrayList<>();
    added.forEach((key, container) -> result.add(new ServicePlugins.ActiveTile(new ServicePlugins.Name(
        key.service.getPackageName(), key.service.getClassName()), key.id, container)));
    return result;
  }

  private synchronized boolean add(Request next, int container) {
    if (request != next) return false;
    return added.put(new Instance(next.service(), next.id()), container) == null;
  }

  private final Context context;
  private volatile Request request;
  private TileRenderer.Tile tile;
  private WatchFaceRenderer.Face face;
  private volatile IBinder updates;
  static final ComponentName SERVICE = new ComponentName("com.google.android.wearable.app", "dev.apksim.TileUpdates");
  private final Binder widgetUpdates = new Binder() {
    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
      IBinder current = updates;
      return current != null && current.transact(code, data, reply, flags);
    }
  };

  // AndroidX TileUpdateRequesterService. The provider can request an update from its own callback.
  private final Binder tileUpdates = new Binder("androidx.wear.tiles.TileUpdateRequesterService") {
    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
      if (code != 1 && code != 2) return super.onTransact(code, data, reply, flags);
      data.enforceInterface(getInterfaceDescriptor());
      if (code == 1) {
        reply.writeNoException();
        reply.writeInt(1);
      } else if (data.readInt() != 0) {
        var service = data.peer().readComponentName();
        new Handler(Looper.getMainLooper()).post(() -> {
          if (request != null && request.service().getPackageName().equals(service.pkg())
              && request.service().getClassName().equals(service.name())) action("update", "");
        });
      }
      return true;
    }
  };
  private View view;
  private boolean entered;
  private String error;

  WearRenderers(Context context) { this.context = context; }

  private record Request(Context context, ComponentName service, int id, boolean widget, int container)
      implements TileRenderer.Request {}

  IBinder updates(Intent intent) {
    if (tiles.isEmpty() || intent.getPackage() != null && !SERVICE.getPackageName().equals(intent.getPackage())
        || intent.getComponent() != null && !SERVICE.equals(intent.getComponent())) return null;
    if ("androidx.glance.wear.action.BIND_UPDATE_REQUESTER".equals(intent.getAction()))
      return updates == null ? null : widgetUpdates;
    return SERVICE.equals(intent.getComponent()) || "androidx.wear.tiles.action.BIND_UPDATE_REQUESTER".equals(intent.getAction())
        ? tileUpdates : null;
  }

  boolean showTile(String name, int id, boolean widget, int container) {
    ComponentName service = new ComponentName(context, name);
    Request next = new Request(context, service, id, widget, container);
    for (TileRenderer renderer : tiles) {
      try {
        var opened = renderer.open(next);
        if (opened == null) continue;
        close(false);
        request = next;
        tile = opened;
        int actual = widget ? tile.container() : 0;
        if (widget) {
          IBinder binder = tile.widgetUpdates();
          if (binder != null) updates = binder;
        }
        view = Objects.requireNonNull(tile.view());
        tile.bind(() -> add(next, actual));
        entered = true;
        tile.enter();
      } catch (Throwable t) { fail(t); }
      return true;
    }
    return false;
  }

  boolean showFace(Path apk) {
    if (faces.isEmpty()) return false;
    try (ZipFile zip = new ZipFile(apk.toFile())) {
      for (var renderer : faces) {
        var opened = renderer.open(context, path -> {
          if (!path.startsWith("res/") || path.contains("..")) throw new IOException("not a resource");
          var entry = zip.getEntry(path);
          if (entry == null) return null;
          int limit = 16 * 1024 * 1024;
          try (var stream = zip.getInputStream(entry)) {
            byte[] data = stream.readNBytes(limit + 1);
            if (data.length > limit) throw new IOException("resource too large");
            return data;
          }
        });
        if (opened == null) continue;
        close(false);
        face = opened;
        view = Objects.requireNonNull(face.view());
        return true;
      }
      return false;
    } catch (Throwable t) { fail(t); return true; }
  }

  private void fail(Throwable t) {
    close(false);
    error = "error: " + t.toString().replace('\n', ' ').replace('\r', ' ');
    TextView label = new TextView(context);
    label.setTextColor(0xffffffff);
    label.setText(error);
    view = label;
  }

  private void close(boolean remove) {
    if (tile != null) {
      if (entered) try { tile.leave(); } catch (Throwable t) { log(t); }
      if (remove) {
        synchronized (this) { added.remove(new Instance(request.service(), request.id())); }
      }
      try { if (remove) tile.remove(); else tile.close(); } catch (Throwable t) { log(t); }
    }
    if (face != null) try { face.close(); } catch (Throwable t) { log(t); }
    entered = false;
    request = null;
    tile = null;
    face = null;
    view = null;
    error = null;
  }

  private static void log(Throwable t) { System.err.println("[apksim] renderer cleanup: " + t); }

  BufferedImage render(int width, int height) {
    if (view == null) return null;
    var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE);
    Canvas canvas = new Canvas(image);
    canvas.drawColor(0xff000000);
    try { view.draw(canvas); }
    catch (Throwable t) { fail(t); view.draw(canvas); }
    return image;
  }

  String action(String verb, String arg) {
    if (view == null) return null;
    try {
      switch (verb) {
        case "close", "remove" -> close(verb.equals("remove"));
        case "status" -> {
          if (error != null) return error;
          String status = tile == null ? face.status() : request.service().getShortClassName() + " " + tile.status();
          return status.replace('\n', ' ').replace('\r', ' ');
        }
        case "text" -> { return view instanceof TextView text ? text.getText().toString() : ""; }
        case "tap" -> view.performClick();
        case "ambient" -> { if (face != null) face.ambient(arg.equals("on") || arg.equals("true")); }
        case "refresh" -> { if (tile != null) tile.refresh(); else if (face != null) face.refresh(); }
        case "enter" -> { if (tile != null) { entered = true; tile.enter(); } }
        case "leave" -> { if (entered) { entered = false; tile.leave(); } }
        case "update" -> { if (tile != null) tile.update(); }
        default -> { return null; }
      }
      return "ok";
    } catch (Throwable t) { fail(t); return error; }
  }
}
