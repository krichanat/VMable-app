// Test tool: swipes with several fingers, sent through Android's own input system the way scrcpy does it, so that
// the gestures of the system get their say as well. scripts/dev/fingers.sh builds and runs it.
//   Fingers MS X,Y:X,Y [X,Y:X,Y ...]          (screen coordinates; every finger goes from the first point to the second)
//   Fingers shake=MS/X,Y:X,Y/N ...             one finger that goes there and back N times without leaving the glass
//   Fingers tap=X,Y wait=MS hold=MS swipe=MS/X,Y:X,Y/X,Y:X,Y ...       a series, from one process: starting one costs the frames we measure
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;

public class Fingers {
    static Object manager;
    static Method inject;
    static int hold;                                // how long the fingers rest before they move

    static void send(long down, int action, int count, float[][] from, float[][] to, float at) throws Exception {
        MotionEvent.PointerProperties[] p = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] c = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            p[i] = new MotionEvent.PointerProperties();
            p[i].id = i;
            p[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            c[i] = new MotionEvent.PointerCoords();
            c[i].x = from[i][0] + (to[i][0] - from[i][0]) * at;
            c[i].y = from[i][1] + (to[i][1] - from[i][1]) * at;
            c[i].pressure = 1;
            c[i].size = 0.1f;
        }
        MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, p, c, 0, 0, 1, 1, 0, 0, 0x1002 /* touchscreen */, 0);
        inject.invoke(manager, e, 0);
        e.recycle();
    }

    public static void main(String[] args) throws Exception {
        Class<?> type = Class.forName("android.hardware.input.InputManagerGlobal");
        manager = type.getMethod("getInstance").invoke(null);
        inject = type.getMethod("injectInputEvent", InputEvent.class, int.class);
        if (!args[0].contains("=")) { swipe(args); return; }
        SystemClock.sleep(700);                     // the start of this process is over
        for (String a : args) {
            String v = a.substring(a.indexOf('=') + 1);
            if (a.startsWith("wait=")) SystemClock.sleep(Integer.parseInt(v));
            else if (a.startsWith("hold=")) hold = Integer.parseInt(v);          // for the swipes after it
            else if (a.startsWith("tap=")) swipe(new String[]{"40", v + ":" + v});
            else if (a.startsWith("shake=")) shake(v.split("/"));
            else swipe(v.split("/"));
        }
    }

    static void shake(String[] args) throws Exception {
        int ms = Integer.parseInt(args[0]), times = Integer.parseInt(args[2]);
        String[] v = args[1].split("[,:]");
        float[][] from = {{Float.parseFloat(v[0]), Float.parseFloat(v[1])}}, to = {{Float.parseFloat(v[2]), Float.parseFloat(v[3])}};
        long down = SystemClock.uptimeMillis(), start = down + hold;
        send(down, MotionEvent.ACTION_DOWN, 1, from, to, 0);
        for (long t = start; t <= start + ms; t += 8) {
            long wait = t - SystemClock.uptimeMillis();
            if (wait > 0) SystemClock.sleep(wait);
            send(down, MotionEvent.ACTION_MOVE, 1, from, to, (float) (1 - Math.cos((t - start) * 2 * Math.PI * times / ms)) / 2);
        }
        send(down, MotionEvent.ACTION_UP, 1, from, to, 0);
    }

    static void swipe(String[] args) throws Exception {
        int ms = Integer.parseInt(args[0]), n = args.length - 1, steps = Math.max(1, ms / 8);
        float[][] from = new float[n][2], to = new float[n][2];
        for (int i = 0; i < n; i++) {
            String[] v = args[i + 1].split("[,:]");
            for (int k = 0; k < 2; k++) { from[i][k] = Float.parseFloat(v[k]); to[i][k] = Float.parseFloat(v[k + 2]); }
        }
        long down = SystemClock.uptimeMillis();
        for (int i = 0; i < n; i++) send(down, i == 0 ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_POINTER_DOWN | i << 8, i + 1, from, to, 0);
        SystemClock.sleep(hold);
        long start = SystemClock.uptimeMillis();
        for (int k = 1; k <= steps; k++) {
            long wait = start + k * 8L - SystemClock.uptimeMillis();
            if (wait > 0) SystemClock.sleep(wait);
            send(down, MotionEvent.ACTION_MOVE, n, from, to, (float) k / steps);
        }
        for (int i = n - 1; i >= 0; i--) send(down, i == 0 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_POINTER_UP | i << 8, i + 1, from, to, 1);
    }
}
