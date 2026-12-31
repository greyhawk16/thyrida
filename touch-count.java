package lab.touch;
import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.view.*;
import android.widget.TextView;
import java.util.HashSet;
/** Logs, per gesture, how many touch points an app sees. Extra "unbuffered" turns off per-frame batching. */
public class Count extends Activity {
    int events, samples, repeats; float lastX, lastY;
    final HashSet<Long> times = new HashSet<>();
    boolean unbuffered;
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        unbuffered = getIntent().getBooleanExtra("unbuffered", false);
        TextView v = new TextView(this) {
            @Override public boolean onTouchEvent(MotionEvent e) { take(this, e); return true; }
        };
        v.setText("touch count, unbuffered=" + unbuffered);
        setContentView(v);
        Log.i("TouchCount", "ready unbuffered=" + unbuffered);
    }
    void add(long t, float x, float y) {
        samples++; times.add(t);
        if (x == lastX && y == lastY) repeats++;
        lastX = x; lastY = y;
    }
    void take(View v, MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            events = samples = repeats = 0; times.clear(); lastX = lastY = Float.NaN;
            if (unbuffered) v.requestUnbufferedDispatch(e);
        }
        if (a == MotionEvent.ACTION_MOVE) {
            events++;
            for (int i = 0; i < e.getHistorySize(); i++) add(e.getHistoricalEventTime(i), e.getHistoricalX(i), e.getHistoricalY(i));
            add(e.getEventTime(), e.getX(), e.getY());
        }
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL)
            Log.i("TouchCount", "unbuffered=" + unbuffered + " end=" + a + " moveEvents=" + events + " samples=" + samples
                + " distinctTimes=" + times.size() + " repeatedPosition=" + repeats + " ms=" + (e.getEventTime() - e.getDownTime()));
    }
}
