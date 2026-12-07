//
// Created by eszdman on 19.11.2026.
//

package com.particlesdevs.photoncamera.processing.processor;

import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.processing.encoder.HeicSupport;
import com.particlesdevs.photoncamera.processing.encoder.StillEncoder;
import com.particlesdevs.photoncamera.api.ParseExif;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Environment;
import androidx.exifinterface.media.ExifInterface;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import android.content.SharedPreferences;
import android.graphics.Point;
import android.graphics.Rect;
import android.util.Pair;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.render.ColorCorrectionTransform;
import com.particlesdevs.photoncamera.processing.ImageFrame;
import com.particlesdevs.photoncamera.processing.postpipeline.PostPipeline;
import com.particlesdevs.photoncamera.processing.parameters.IsoExpoSelector;
import com.particlesdevs.photoncamera.processing.render.NoiseModeler;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.util.Allocator;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class KomputeBurstDeviceTest {
    @Test public void mergePackedAndUnpackedFramesForPostPipeline() throws IOException {
        checkBurst("halide", false);
    }

    @Test public void mergeFlowNetFramesForPostPipeline() throws IOException {
        checkBurst("flownet", false);
    }

    @Test public void mergeWithoutLocalAlignment() throws IOException {
        checkBurst("off", false);
    }

    @Test public void gyroOnlyOverridesFlowNet() throws IOException {
        checkBurst("flownet", true);
    }

    @Test public void invalidInputReleasesEveryFrame() {
        Parameters p = new Parameters();
        p.rawSize = new Point(16, 16);
        ArrayList<ImageFrame> frames = new ArrayList<>();
        try {
            for (int i = 0; i < 2; ++i) {
                ImageFrame f = new ImageFrame(ByteBuffer.allocateDirect(512));
                f.width = 16;
                f.height = i == 0 ? 16 : 8;
                frames.add(f);
            }
            try {
                KomputeBurst.merge(frames, p);
                fail("Mismatched frame dimensions accepted");
            } catch (IllegalArgumentException expected) {
                for (ImageFrame f : frames) assertNull(f.buffer);
            }
        } finally {
            for (ImageFrame f : frames) if (f.buffer != null) f.close();
        }
    }

    private void checkBurst(String aligner, boolean gyroOnly) throws IOException {
        final int width = 320, height = 192;
        Parameters p = new Parameters();
        p.rawSize = new Point(width, height);
        p.blackLevel = new float[]{64,64,64,64};
        p.whiteLevel = 1024;
        p.cfaPattern = 1;
        p.mapSize = new Point(1,1);
        p.gainMap = new float[]{1,1,1,1};
        p.iso = 100;
        Pair<Double,Double> n = new Pair<>(.0001,.00001);
        p.noiseModeler = new NoiseModeler(new Pair[]{n,n,n}, 800, 100, 1, null);
        ByteBuffer input = ByteBuffer.allocateDirect(width*height*2).order(ByteOrder.nativeOrder());
        for (int i=0; i<width*height; i++) input.putShort(i*2,(short)544);
        ArrayList<ImageFrame> frames = new ArrayList<>();
        KomputeBurst result = null;
        PostPipeline pipeline = new PostPipeline();
        SharedPreferences prefs = PhotonCamera.getSettingsManagerStatic().getDefaultPreferences();
        String key = "pref_tunable_postpipeline_denoiser";
        String saved = prefs.getString(key, null);
        String alignerKey = "pref_tunable_esd4d_alignerselect";
        String savedAligner = prefs.getString(alignerKey, null);
        String gyroKey = "pref_tunable_esd4d_gyroonly";
        boolean hadGyro = prefs.contains(gyroKey);
        int savedGyro = prefs.getInt(gyroKey, 0);
        String refineKey = "pref_tunable_esd4d_refinenet";
        boolean hadRefine = prefs.contains(refineKey);
        int savedRefine = prefs.getInt(refineKey, 0);
        boolean originalHdr = PhotonCamera.getSettings().ultraHdr;
        boolean originalNr = PhotonCamera.getSettings().hdrxNR;
        try {
            prefs.edit().putString(alignerKey, aligner).putInt(gyroKey, gyroOnly ? 1 : 0)
                    .putInt(refineKey, 1).commit();
            for (int i=0; i<3; i++) {
                ImageFrame frame = new ImageFrame(input);
                frames.add(frame);
                frame.width = width;
                frame.height = height;
                frame.pair = new IsoExpoSelector.ExpoPair(10000,1000,1000000,100,25,800,100);
                if (i == 1) {
                    ByteBuffer packed = Allocator.packBits(frame.buffer,width*height,10,false);
                    assertNotNull(packed);
                    frame.close();
                    frame.buffer = packed;
                    frame.packedBits = 10;
                }
            }
            result = KomputeBurst.merge(frames,p);
            for (ImageFrame frame : frames) assertNull(frame.buffer);
            assertEquals(width*height*2,result.bayer.capacity());
            java.nio.ShortBuffer pixels = result.bayer.order(ByteOrder.nativeOrder()).asShortBuffer();
            for (int i=0; i<pixels.capacity(); i++) assertEquals(0x3800,pixels.get(i),2);
            result.handOffKernels(pipeline);
            assertEquals(new Point(82,48),pipeline.kernelParamsSize);
            assertEquals(82*48*4,pipeline.kernelParams.capacity());
            for (int i = 0; i < pipeline.kernelParams.capacity(); i += 4) {
                for (int c = 0; c < 3; ++c)
                    assertTrue(Float.isFinite(android.util.Half.toFloat(pipeline.kernelParams.get(i+c))));
                assertEquals((short)0x3c00, pipeline.kernelParams.get(i+3));
            }
            assertTrue("Reference kernel sigma", pipeline.kernelSigma > 0);
            p.whitePoint = new float[]{1, 1, 1};
            p.sensorPix = new Rect(0, 0, width, height);
            p.sensorToProPhoto = new float[]{1,0,0,0,1,0,0,0,1};
            p.CCT = new ColorCorrectionTransform();
            p.CCT.matrix = p.sensorToProPhoto.clone();
            p.noiseModeler.computeStackingNoiseModel(frames.size());
            prefs.edit().putString(key, "kernel_v3").commit();
            PhotonCamera.getSettings().hdrxNR = true;
            boolean hdr = aligner.equals("halide");
            PhotonCamera.getSettings().ultraHdr = hdr;
            try (NativeFrame frame = new NativeFrame()) {
                pipeline.runCapture(result.bayer, p, frame);
                assertTrue(frame.width() > 0 && frame.height() > 0);
                assertEquals(hdr, frame.hasGainMap());
                if (hdr || aligner.equals("off")) {
                    checkStill(frame, false);
                    if (HeicSupport.isHeicEncodeSupported()) checkStill(frame, true);
                }
            }
        } finally {
            SharedPreferences.Editor restore = prefs.edit().putString(key, saved).putString(alignerKey, savedAligner);
            if (hadGyro) restore.putInt(gyroKey, savedGyro);
            else restore.remove(gyroKey);
            if (hadRefine) restore.putInt(refineKey, savedRefine);
            else restore.remove(refineKey);
            restore.commit();
            PhotonCamera.getSettings().hdrxNR = originalNr;
            PhotonCamera.getSettings().ultraHdr = originalHdr;
            for (ImageFrame f : frames) if (f.buffer != null) f.close();
            if (result != null) {
                Allocator.free(result.bayer);
                result.releaseKernels();
            }
            pipeline.close();
        }
    }

    private void checkStill(NativeFrame frame, boolean heic) throws IOException {
        Path parent = Build.VERSION.SDK_INT >= 30
                ? Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM).toPath()
                : PhotonCamera.getAppContext().getExternalFilesDir(null).toPath();
        Path dir = Files.createTempDirectory(parent, "photon-test-");
        Path dest = dir.resolve(heic ? "capture.heic" : "capture.jpg");
        try {
            ParseExif.ExifData exif = new ParseExif.ExifData();
            exif.IMAGE_DESCRIPTION = "Native output test";
            StillEncoder.Result result = StillEncoder.encodeStill(dest, frame, exif, heic);
            assertTrue(result.saved);
            boolean savedAsHeic = heic && dest.equals(result.file);
            if (!savedAsHeic) assertEquals(dir.resolve("capture.jpg"), result.file);
            assertEquals(exif.IMAGE_DESCRIPTION, new ExifInterface(result.file.toFile())
                    .getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION));
            Bitmap decoded = BitmapFactory.decodeFile(result.file.toString());
            assertNotNull(decoded);
            try {
                assertEquals(frame.width(), decoded.getWidth());
                assertEquals(frame.height(), decoded.getHeight());
                if (!heic && Build.VERSION.SDK_INT >= 34)
                    assertEquals(frame.hasGainMap(), decoded.hasGainmap());
            } finally {
                decoded.recycle();
            }
        } finally {
            Files.deleteIfExists(dest);
            Files.deleteIfExists(dir.resolve("capture.jpg"));
            Files.delete(dir);
        }
    }
}
