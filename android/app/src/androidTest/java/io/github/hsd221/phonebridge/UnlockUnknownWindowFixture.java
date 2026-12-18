package io.github.hsd221.phonebridge;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.ResultReceiver;
import android.view.Gravity;
import android.widget.TextView;

/** 此窗口在测试包自己的进程中运行，不能依赖主 APK 的 Kotlin 运行库。 */
public class UnlockUnknownWindowFixture extends Activity {
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (getIntent().getBooleanExtra("close", false)) { finish(); return; }
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        TextView label = new TextView(this);
        label.setText("Synthetic unknown lock window");
        label.setGravity(Gravity.CENTER);
        label.setBackgroundColor(0xffeeeeee);
        label.setTextColor(0xff111111);
        setContentView(label);
    }

    @SuppressWarnings("deprecation")
    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!intent.getBooleanExtra("close", false)) return;
        ResultReceiver closed = intent.getParcelableExtra("closed");
        finish();
        if (closed != null) closed.send(RESULT_OK, null);
    }
}
