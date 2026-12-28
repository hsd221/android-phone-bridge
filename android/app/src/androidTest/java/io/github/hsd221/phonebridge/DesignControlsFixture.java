package io.github.hsd221.phonebridge;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.View;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A foreign package in the test APK. Java keeps its standalone process independent of target-APK Kotlin libraries. */
@SuppressWarnings("deprecation")
public class DesignControlsFixture extends Activity {
    private void updateStatus(TextView status, String value) {
        status.setText(value);
        try (java.io.FileOutputStream output = openFileOutput("design-fixture-state.txt", MODE_PRIVATE)) {
            output.write(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException error) { throw new IllegalStateException(error); }
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (getIntent().getBooleanExtra("close", false)) { finish(); return; }
        TextView status = new TextView(this);
        status.setTextSize(14);
        status.setSingleLine(true);
        updateStatus(status, "fixture ready");
        status.setContentDescription("fixture status");
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(16, 16, 16, 16);
        LinearLayout outer = new LinearLayout(this);
        LinearLayout inner = new LinearLayout(this);
        outer.setOnClickListener(view -> updateStatus(status, "outer clicked"));
        inner.setOnClickListener(view -> {
            updateStatus(status, "inner clicked");
            // 模拟图片稍后加载完成，已出现的选项位置和选中态随之变化。
            status.postDelayed(() -> {
                LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) status.getLayoutParams();
                params.leftMargin = 24;
                status.setLayoutParams(params);
                status.setSelected(true);
            }, 150);
        });
        status.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        inner.addView(status);
        outer.addView(inner);
        body.addView(outer);
        TextView touch = new TextView(this);
        touch.setTextSize(14);
        touch.setSingleLine(true);
        touch.setText("touch pending");
        touch.setContentDescription("fixture touch status");
        body.addView(touch);
        body.addView(new HiddenParentView(this), new LinearLayout.LayoutParams(-1, 60));
        Button button = new Button(this) {
            private long down;
            private long downWall;
            @Override public boolean onTouchEvent(MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    down = event.getEventTime();
                    downWall = android.os.SystemClock.uptimeMillis();
                    touch.setText("touch down at " + (int) event.getRawX() + "," + (int) event.getRawY());
                } else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    touch.setText("touch event=" + (event.getEventTime() - down) + "ms wall=" + (android.os.SystemClock.uptimeMillis() - downWall) + "ms");
                } else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) touch.setText("touch cancelled");
                return super.onTouchEvent(event);
            }
        };
        button.setText("Coordinate control");
        button.setContentDescription("fixture coordinate control");
        button.setOnClickListener(view -> updateStatus(status, "coordinate clicked"));
        button.setOnLongClickListener(view -> { updateStatus(status, "coordinate long pressed"); return true; });
        body.addView(button);
        EditText first = new EditText(this);
        first.setId(0x00f00001);
        first.setContentDescription("fixture first input");
        first.setSingleLine();
        first.setTextSize(14);
        first.setImeOptions(EditorInfo.IME_ACTION_DONE);
        first.setOnEditorActionListener((view, action, event) -> { updateStatus(status, "editor submitted"); return true; });
        body.addView(first);
        EditText second = new EditText(this);
        second.setId(0x00f00002);
        second.setContentDescription("fixture second input");
        second.setSingleLine();
        second.setTextSize(14);
        first.setNextFocusForwardId(second.getId());
        second.setNextFocusForwardId(first.getId());
        body.addView(second);
        setContentView(body);
    }
    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra("close", false)) finish();
    }

    /** Reproduces frameworks whose invisible grouping node has visible, actionable children. */
    private static class HiddenParentView extends View {
        private String label = "Visible virtual descendant";
        private final Paint paint = new Paint();
        HiddenParentView(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            paint.setColor(0xff111111);
            paint.setTextSize(20);
        }
        @Override public void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawText(label, 10, 35, paint);
        }
        private void changed(String value) {
            label = value;
            invalidate();
            sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        }
        @Override public AccessibilityNodeProvider getAccessibilityNodeProvider() {
            return new AccessibilityNodeProvider() {
                @Override public AccessibilityNodeInfo createAccessibilityNodeInfo(int id) {
                    if (id == HOST_VIEW_ID) {
                        AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(HiddenParentView.this);
                        HiddenParentView.this.onInitializeAccessibilityNodeInfo(info);
                        info.addChild(HiddenParentView.this, 1);
                        return info;
                    }
                    if (id < 1 || id > 3) return null;
                    int[] location = new int[2];
                    getLocationOnScreen(location);
                    AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain();
                    info.setPackageName(getContext().getPackageName());
                    info.setClassName(id == 1 ? "android.view.ViewGroup" : id == 2 ? "android.view.View" : "android.widget.Button");
                    info.setSource(HiddenParentView.this, id);
                    info.setParent(HiddenParentView.this, id == 1 ? HOST_VIEW_ID : id - 1);
                    info.setBoundsInParent(new Rect(0, 0, getWidth(), getHeight()));
                    info.setBoundsInScreen(new Rect(location[0], location[1], location[0] + getWidth(), location[1] + getHeight()));
                    info.setEnabled(true);
                    info.setVisibleToUser(id != 1);
                    if (id < 3) {
                        if (id == 1) info.setText("Hidden virtual container");
                        info.addChild(HiddenParentView.this, id + 1);
                    } else {
                        info.setText(label);
                        info.setSelected(true);
                        info.setCheckable(true);
                        if (android.os.Build.VERSION.SDK_INT >= 36 && label.equals("Virtual descendant clicked")) {
                            info.setChecked(AccessibilityNodeInfo.CHECKED_STATE_PARTIAL);
                        } else info.setChecked(true);
                        info.setClickable(true);
                        info.setLongClickable(true);
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK);
                    }
                    return info;
                }
                @Override public boolean performAction(int id, int action, Bundle arguments) {
                    if (id != 3) return false;
                    if (action == AccessibilityNodeInfo.ACTION_CLICK) { changed("Virtual descendant clicked"); return true; }
                    if (action == AccessibilityNodeInfo.ACTION_LONG_CLICK) { changed("Virtual descendant long pressed"); return true; }
                    return false;
                }
            };
        }
    }
}
