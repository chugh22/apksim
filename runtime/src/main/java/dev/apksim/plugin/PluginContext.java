package dev.apksim.plugin;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import java.util.List;
import java.util.function.Predicate;

/** Registration is synchronous and available only during onInstall. */
public interface PluginContext {
  Application application();

  /** Optional ART extension. Built-in commands take precedence. The handler receives the argument string. */
  default void addControlCommand(String verb, java.util.function.Function<String, String> handler) {
    throw new UnsupportedOperationException("custom control commands");
  }

  record ActivityReply(int code, Intent data) {}

  /** Optional ART extension. Answer an unresolved external startActivityForResult. Return null to decline. */
  default void addActivityResultHandler(java.util.function.Function<Intent, ActivityReply> handler) {
    throw new UnsupportedOperationException("external activity results");
  }

  /** Make a simulated package and its services visible to PackageManager. */
  void addPackage(PackageInfo info, List<ResolveInfo> services);

  /** The matcher also answers service discovery. Only a bind calls the handler. */
  void addBoundService(ComponentName component, Predicate<Intent> matcher, BoundServiceHandler handler);

  /** Engine-backed portable registry with full Parcel, lifecycle, and host support. */
  default PortablePlugin.Registry portable() {
    return new PortableRegistry(this);
  }

  /**
   * Draws the app's tiles and Wear widgets in place of apksim's own renderer. Renderers are asked in the order they were added, those of
   * all the launch's plugins.
   */
  void addTileRenderer(TileRenderer renderer);

  /** Optional ART host for a plugin that renders a Watch Face Format resource package. */
  default void addWatchFaceRenderer(WatchFaceRenderer renderer) {
    throw new UnsupportedOperationException("watch face renderer");
  }
}
