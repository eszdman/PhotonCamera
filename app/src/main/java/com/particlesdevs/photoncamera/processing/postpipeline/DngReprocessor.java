package com.particlesdevs.photoncamera.processing.postpipeline;

import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import java.io.File;
import java.io.IOException;

/** Synchronous native DNG processing, independent of camera capture state. */
public final class DngReprocessor {
    private DngReprocessor() {}

    /**
     * Render using current processing preferences and the DNG's sensor metadata.
     * Run off the UI thread. The caller owns and must close the returned frame.
     * Native GPU work is not interruptible: cancellation must close/discard its result.
     * This method never modifies the input or chooses an output path.
     */
    public static NativeFrame render(File input) throws IOException {
        if (input == null || !input.isFile() || !input.canRead())
            throw new IOException("DNG input is not a readable file");
        NativeFrame frame = new NativeFrame();
        try {
            new NativePost().runDng(input, frame);
            return frame;
        } catch (IOException e) {
            frame.close();
            throw e;
        } catch (RuntimeException | LinkageError e) {
            frame.close();
            throw new IOException("Unable to reprocess DNG: " + e.getMessage(), e);
        } catch (Error e) {
            frame.close();
            throw e;
        }
    }
}
