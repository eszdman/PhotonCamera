package com.particlesdevs.photoncamera.processing.processor;

import android.graphics.ImageFormat;
import com.particlesdevs.photoncamera.util.RawFormat;
import androidx.annotation.Keep;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import java.nio.ByteBuffer;

/** One streaming Bayer stack. The camera owns each input plane until add returns. */
@Keep
final class UnlimitedRaw implements AutoCloseable {
    static { System.loadLibrary("ncnnMl"); }

    private final int width, height;
    private long handle;

    UnlimitedRaw(Parameters p) {
        width = p.rawSize.x;
        height = p.rawSize.y;
        handle = create(width, height, p.whiteLevel, p.blackLevel, p.whitePoint, p.cfaPattern);
    }

    int add(ByteBuffer plane, int rowStride, int pixelStride, int format, int w, int h) {
        if (handle == 0) throw new IllegalStateException("Unlimited RAW stack is closed");
        int bits = RawFormat.packedBits(format);
        if (w != width || h != height || (bits == 0 && (format != ImageFormat.RAW_SENSOR || pixelStride != Short.BYTES)))
            throw new IllegalArgumentException("Unlimited RAW requires matching packed or 16-bit Bayer frames");
        return accumulate(handle, plane.slice(), rowStride, bits);
    }

    void finish(ByteBuffer output) {
        if (handle == 0) throw new IllegalStateException("Unlimited RAW stack is closed");
        write(handle, output);
    }

    @Override public void close() {
        destroy(handle);
        handle = 0;
    }

    private static native long create(int width, int height, int white, float[] black, float[] neutral, int cfa);
    private static native int accumulate(long handle, ByteBuffer input, int rowStride, int bits);
    private static native void write(long handle, ByteBuffer output);
    private static native void destroy(long handle);
}
