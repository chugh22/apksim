package android.graphics;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;

/** The host side of a renderer's frame. */
public final class Canvas {
  private final BufferedImage image;
  public Canvas(BufferedImage image) { this.image = image; }
  public int getWidth() { return image.getWidth(); }
  public int getHeight() { return image.getHeight(); }
  public void drawColor(int color) {
    Graphics2D g = image.createGraphics();
    try {
      g.setColor(new Color(color, true));
      g.fillRect(0, 0, getWidth(), getHeight());
    } finally { g.dispose(); }
  }
  public void label(String text, int color, boolean centered) {
    Graphics2D g = image.createGraphics();
    try {
      g.setColor(new Color(color, true));
      g.setFont(g.getFont().deriveFont(Math.max(12f, getWidth() / 16f)));
      var metrics = g.getFontMetrics();
      int x = centered ? (getWidth() - metrics.stringWidth(text)) / 2 : 0;
      int y = centered ? (getHeight() - metrics.getHeight()) / 2 : 0;
      g.drawString(text, x, y + metrics.getAscent());
    } finally { g.dispose(); }
  }
}
