import com.particlesdevs.photoncamera.util.AdaptiveNoiseModel;
import com.particlesdevs.photoncamera.util.NoiseHistogramCalibration;
import java.io.BufferedInputStream;
import java.io.DataInputStream;

/** Binary-stdin bridge: exercise the production Java fit without Android or caps/storage. */
public final class SpatialFitRunner {
    private static String model(AdaptiveNoiseModel.Model m) {
        return m == null ? "null" : m.s + "," + m.o + "," + m.points + "," + m.rows + "," + m.textureRows;
    }
    public static void main(String[] args) throws Exception {
        DataInputStream in = new DataInputStream(new BufferedInputStream(System.in));
        int cases = in.readInt();
        for (int c = 0; c < cases; c++) {
            int brightnessBins = in.readInt(), varianceBins = in.readInt();
            double brightnessScale = in.readDouble(), varianceScale = in.readDouble();
            double response = in.readDouble(), legacyScale = in.readDouble(), legacyCalibration = in.readDouble();
            int frames = in.readInt(), binned = in.readInt(), cfa = in.readInt();
            double priorS = in.readDouble(), priorO = in.readDouble(), rawStep = in.readDouble();
            double actualResponse = NoiseHistogramCalibration.residualStdResponse(frames, binned != 0, cfa);
            double actualScale = NoiseHistogramCalibration.varianceScale(varianceBins, actualResponse,
                    priorS, priorO, rawStep, 4.0);
            if (Math.abs(response / actualResponse - 1) > 1e-12
                    || Math.abs(varianceScale / actualScale - 1) > 1e-12) {
                throw new AssertionError("Harness axis differs from production calibration");
            }
            int[] histogram = new int[brightnessBins * varianceBins];
            int[] legacy = new int[histogram.length];
            for (int i = 0; i < histogram.length; i++) histogram[i] = in.readInt();
            for (int i = 0; i < legacy.length; i++) legacy[i] = in.readInt();
            AdaptiveNoiseModel.Model fitted = AdaptiveNoiseModel.fitSpatialHistogram(histogram,
                    brightnessBins, varianceBins, brightnessScale, actualScale, actualResponse);
            AdaptiveNoiseModel.Model previous = AdaptiveNoiseModel.fitHistogram(legacy,
                    brightnessBins, varianceBins, brightnessScale, legacyScale, legacyCalibration, 45, 2.0);
            System.out.println(c + "\t" + model(fitted) + "\t" + model(previous));
        }
    }
}
