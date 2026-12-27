// Test tool: a second monitor for the device that is not there. It belongs to the adb shell, is there for as long as this runs, and
// locks together with the device. scripts/dev/monitor.sh builds it and shows its picture in a window on the PC.
//   Monitor WIDTH HEIGHT DPI          prints the display's number, ends with its input
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.ImageFormat;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import java.lang.reflect.Constructor;

public class Monitor {
    /** Android wants to know which app asks. The shell has one, too. */
    static class Shell extends ContextWrapper {
        Shell(Context c) { super(c); }
        @Override public String getPackageName() { return "com.android.shell"; }
        @Override public String getOpPackageName() { return "com.android.shell"; }
        @Override public AttributionSource getAttributionSource() { return new AttributionSource.Builder(2000).setPackageName("com.android.shell").build(); }
        @Override public Context getApplicationContext() { return this; }
    }

    public static void main(String[] a) throws Exception {
        Looper.prepareMainLooper();
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Context context = new Shell((Context) thread.getMethod("getSystemContext").invoke(thread.getMethod("systemMain").invoke(null)));
        Constructor<DisplayManager> make = DisplayManager.class.getDeclaredConstructor(Context.class);
        make.setAccessible(true);
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        HandlerThread worker = new HandlerThread("pictures");
        worker.start();
        // Somebody has to take the pictures, or Android stops drawing them. scrcpy makes its own copy of the display.
        ImageReader reader = ImageReader.newInstance(w, h, ImageFormat.PRIVATE, 3, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
        reader.setOnImageAvailableListener(r -> { Image i = r.acquireLatestImage(); if (i != null) i.close(); }, new Handler(worker.getLooper()));
        VirtualDisplay d = make.newInstance(context).createVirtualDisplay("Test monitor", w, h, Integer.parseInt(a[2]), reader.getSurface(),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
        System.out.println("display " + d.getDisplay().getDisplayId());
        while (System.in.read() >= 0) { }
        d.release();
        System.exit(0);
    }
}
