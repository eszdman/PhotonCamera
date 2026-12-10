package com.particlesdevs.photoncamera.processing.postpipeline;

import android.content.Context;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.processing.DngCreator;
import com.particlesdevs.photoncamera.processing.ProcessingXmp;
import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.util.BurstArchive;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class BurstZipDeviceTest {
    @Test public void renderSavedDngBurst() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        androidx.preference.PreferenceManager.setDefaultValues(context, R.xml.preferences, false);
        PreferenceKeys.setDefaults(context);
        File archive = File.createTempFile("zip-replay-", ".zip", context.getCacheDir());
        File merged = new File(archive.getParentFile(), archive.getName() + ".dng");
        final int w = 192, h = 128;
        try {
            BurstArchive.write(new FileOutputStream(archive), "input", 2, (i, out) -> {
                ByteBuffer pixels = ByteBuffer.allocateDirect(w*h*2).order(ByteOrder.nativeOrder());
                for (int y=0; y<h; ++y) for (int x=0; x<w; ++x) pixels.putShort((short)(1000+x*3+y+i));
                pixels.rewind();
                DngCreator d = new DngCreator();
                try {
                    double[] id = {1,0,0,0,1,0,0,0,1};
                    d.setCompression(false); d.setCFAPattern(0); d.setOrientation(0);
                    d.setWhiteLevel(4095); d.setBlackLevel(new short[4]);
                    d.setColorMatrix1(id); d.setColorMatrix2(id); d.setCalibrationIlluminant1((short)21);
                    d.setCalibrationIlluminant2((short)21); d.setAsShotNeutral(new double[]{1,1,1});
                    d.setCameraCalibration1(id); d.setCameraCalibration2(id);
                    d.setIso((short)100); d.setExposureTime(0.01);
                    d.setDescription("PhotonCamera burst frame layerMpy=1.0000 timestamp=" + i + " ns"
                            + "\n\nparameters:\n FrameCount=2");
                    d.setXmpPacket(ProcessingXmp.burstInputPacket("ZIP", 2));
                    d.writeBuffer(out, pixels, w, h);
                } finally { d.close(); }
            });
            try (NativeFrame frame = BurstReprocessor.render(archive, context.getCacheDir(), merged);
                 NativeFrame rerender = DngReprocessor.render(merged)) {
                // The decoder rejects RGB, invalid CFA/levels, or missing camera color tags.
                assertTrue(frame.width()>0 && frame.height()>0);
                assertEquals(frame.width(), rerender.width());
                assertEquals(frame.height(), rerender.height());
            }
            ExifInterface mergedExif = new ExifInterface(merged);
            assertTrue(mergedExif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION).contains("ReplaySource=ZIP"));
            assertTrue(mergedExif.getAttribute(ExifInterface.TAG_XMP).contains("VulkanMergeWallMs"));
            long size = merged.length();
            assertTrue(size > 0);
            try (NativeFrame ignored = BurstReprocessor.render(archive, context.getCacheDir(), merged)) {
                fail("Refusing to overwrite existing DNG");
            } catch (java.nio.file.FileAlreadyExistsException expected) {
                assertEquals(size, merged.length());
            }
            assertTrue(merged.delete());
            java.nio.file.Files.write(archive.toPath(), new byte[]{'P','K',3,4});
            try (NativeFrame ignored = BurstReprocessor.render(archive, context.getCacheDir(), merged)) {
                fail("Incomplete ZIP accepted");
            } catch (java.io.IOException expected) {
                assertFalse("Failed replay must remove the staged DNG", merged.exists());
            }
        } finally {
            java.nio.file.Files.deleteIfExists(merged.toPath());
            assertTrue(archive.delete());
        }
    }
}
