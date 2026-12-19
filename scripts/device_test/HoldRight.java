import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.KeyEvent;

/** Send one timed D-pad hold as the ADB shell, with a matching downTime. */
public final class HoldRight {
    public static void main(String[] args) {
        Instrumentation input = new Instrumentation();
        long start = SystemClock.uptimeMillis();
        try {
            for (int i = 0; i <= 22; i++) {
                input.sendKeySync(new KeyEvent(start, SystemClock.uptimeMillis(),
                        KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, i));
                SystemClock.sleep(i == 0 ? 480 : 100);
            }
        } finally {
            input.sendKeySync(new KeyEvent(start, SystemClock.uptimeMillis(),
                    KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT, 0));
        }
    }
}
