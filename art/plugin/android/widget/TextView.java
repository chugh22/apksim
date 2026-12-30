package android.widget;

import android.content.Context;
import android.graphics.Canvas;
import android.view.Gravity;
import android.view.View;

public class TextView extends View {
  private CharSequence text = "";
  private int color = 0xff000000, gravity;
  public TextView(Context context) { super(context); }
  public void setText(CharSequence value) { text = value == null ? "" : value; invalidate(); }
  public CharSequence getText() { return text; }
  public void setTextColor(int value) { color = value; invalidate(); }
  public void setGravity(int value) { gravity = value; invalidate(); }
  @Override protected void onDraw(Canvas canvas) { canvas.label(text.toString(), color, gravity == Gravity.CENTER); }
}
