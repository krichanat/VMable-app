// Test tool: a second monitor for the device that is not there. It is like one on a cable: it shows what the device's own screen shows
// until an app draws on it by itself. It belongs to the adb shell and locks together with the device. scripts/dev/monitor.sh builds it.
//   Monitor WIDTH HEIGHT DPI          writes what the monitor gets as H.264 to its output, and ends with that
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Looper;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.channels.FileChannel;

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
        FileChannel out = new FileOutputStream(FileDescriptor.out).getChannel();
        System.setOut(System.err);          // only the video goes there
        Looper.prepareMainLooper();
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Context context = new Shell((Context) thread.getMethod("getSystemContext").invoke(thread.getMethod("systemMain").invoke(null)));
        Constructor<DisplayManager> make = DisplayManager.class.getDeclaredConstructor(Context.class);
        make.setAccessible(true);
        int w = Integer.parseInt(a[0]), h = Integer.parseInt(a[1]);
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 16_000_000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        f.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);       // so that the end of the output is noticed when nothing moves, too
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        // Public, and not only for its own content: then Android puts a copy of the main screen there while no app draws on it.
        VirtualDisplay d = make.newInstance(context).createVirtualDisplay("Second monitor", w, h, Integer.parseInt(a[2]), codec.createInputSurface(),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION);
        codec.start();
        System.err.println("display " + d.getDisplay().getDisplayId() + ", " + w + "x" + h);
        try {
            MediaCodec.BufferInfo about = new MediaCodec.BufferInfo();
            while (true) {
                int n = codec.dequeueOutputBuffer(about, -1);
                if (n < 0) continue;
                java.nio.ByteBuffer b = codec.getOutputBuffer(n);
                b.position(about.offset).limit(about.offset + about.size);
                while (b.hasRemaining()) out.write(b);
                codec.releaseOutputBuffer(n, false);
            }
        } catch (IOException e) { /* the window is closed */ }
        d.release();
        System.exit(0);
    }
}
