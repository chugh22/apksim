package android.view;

import android.content.Context;
import android.graphics.Canvas;
import java.util.Objects;

/** One full-screen plugin view. Guest windows and the guest View class stay in the interpreter. */
public class View {
  private final Context context;
  private int background, width, height;
  private OnClickListener click;

  public View(Context context) { this.context = Objects.requireNonNull(context); }
  public Context getContext() { return context; }
  public int getWidth() { return width; }
  public int getHeight() { return height; }
  public void setBackgroundColor(int color) { background = color; invalidate(); }
  public void invalidate() { android.os.Looper.invalidateView(); }
  public boolean post(Runnable task) { context.getMainExecutor().execute(task); return true; }
  public interface OnClickListener { void onClick(View v); }
  public void setOnClickListener(OnClickListener listener) { click = listener; }
  public boolean performClick() {
    if (click == null) return false;
    click.onClick(this);
    return true;
  }
  public void draw(Canvas canvas) {
    width = canvas.getWidth();
    height = canvas.getHeight();
    canvas.drawColor(background);
    onDraw(canvas);
  }
  protected void onDraw(Canvas canvas) {}
}
