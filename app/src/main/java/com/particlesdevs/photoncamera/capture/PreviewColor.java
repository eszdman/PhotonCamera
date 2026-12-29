package com.particlesdevs.photoncamera.capture;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.RggbChannelVector;
import android.util.Rational;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.render.Converter;
import com.particlesdevs.photoncamera.processing.render.SpecificSettingSensor;

import java.util.Arrays;
import java.util.Objects;

/** Stream-local, single-threaded. Both returned arrays are borrowed until the next matrix() call. */
final class PreviewColor {
    private static final float[] IDENTITY = {1,0,0, 0,1,0, 0,0,1};
    private final float[] output = IDENTITY.clone(), gains = {1,1,1}, neutral = {1,1,1};
    private final float[] mix = new float[9], inverse = new float[9], reference = new float[3];
    private final double[] xy = new double[2];
    private Profile first, second;
    private boolean preferCcm, dirty = true, calibrated;
    private ColorSpaceTransform lastCcm;
    private final float[] ccm = new float[9];

    PreviewColor(CameraCharacteristics chars) {
        if (chars == null) return;
        try {
            SpecificSettingSensor s = PhotonCamera.getAppContext() == null ? null
                    : PhotonCamera.getSpecificSensor().selectedSensorSpecifics;
            if (s != null && !s.CCTExists) s = null;
            first = profile(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1),
                    chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1),
                    chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1),
                    chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1), s, true);
            second = profile(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2),
                    chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2),
                    chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2),
                    chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2), s, false);
            if (first == null) {
                first = second;
                second = null;
            }
            if (s == null && PhotonCamera.getAppContext() != null
                    && !PhotonCamera.getSpecific().specificSetting.isRawColorCorrection) {
                int method = PhotonCamera.getSettings().colorMethod;
                preferCcm = method == 2 || (method != 1 && second != null
                        && Arrays.equals(first.forward, second.forward));
            }
        } catch (RuntimeException malformedMetadata) {
            // Keep any usable first profile. A result CCM or WB alone can still be used.
        }
    }

    /** Row-major linear sensor RGB -> linear sRGB. Do NOT multiply the input by gains again. */
    float[] matrix(CaptureResult result) {
        if (result == null) return output;
        try {
            readBalance(result);
            if (!preferCcm && first != null) {
                if (dirty) calibrated = applyProfile(first, second);
                if (calibrated) {
                    dirty = false;
                    return output;
                }
            }
            ColorSpaceTransform transform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
            if (dirty || !Objects.equals(transform, lastCcm)) {
                if (readCcm(transform)) applyBalanced(ccm);
                else if (!preferCcm || first == null || !applyProfile(first, second)) applyBalanced(IDENTITY);
                lastCcm = transform;
                dirty = false;
            }
        } catch (RuntimeException malformedMetadata) {
            if (dirty) applyBalanced(IDENTITY);
        }
        return output;
    }

    /** Sensor WB for metering only, normalized so the weakest gain is one. */
    float[] gains() { return gains; }

    private boolean readCcm(ColorSpaceTransform transform) {
        if (transform == null) return false;
        Converter.convertColorspaceTransform(transform, ccm);
        if (preferCcm && first != null) {
            int nonzero = 0;
            for (float v : ccm) if (v != 0) nonzero++;
            if (nonzero <= 4) return false; // Some HALs return a placeholder identity.
        }
        return usable(ccm, inverse) && normalizeRows(ccm);
    }

    private void readBalance(CaptureResult result) {
        CaptureRequest request = result.getRequest();
        Integer mode = request == null ? null : request.get(CaptureRequest.CONTROL_AWB_MODE);
        if (mode == null) mode = result.get(CaptureResult.CONTROL_AWB_MODE);
        boolean manual = mode != null && mode == CaptureRequest.CONTROL_AWB_MODE_OFF;
        if (manual && request != null && setGains(request.get(CaptureRequest.COLOR_CORRECTION_GAINS))) return;
        if (manual && setGains(result.get(CaptureResult.COLOR_CORRECTION_GAINS))) return;
        Rational[] n = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
        if (n != null && n.length == 3 && n[0] != null && n[1] != null && n[2] != null
                && setNeutral(n[0].floatValue(), n[1].floatValue(), n[2].floatValue())) return;
        if (!manual) setGains(result.get(CaptureResult.COLOR_CORRECTION_GAINS));
    }

    private boolean setGains(RggbChannelVector g) {
        return g != null && setGains(g.getRed(), g.getGreenEven(), g.getGreenOdd(), g.getBlue());
    }

    boolean setGains(float r, float even, float odd, float b) {
        return even > 0 && odd > 0 && Math.max(even, odd) < 32 * Math.min(even, odd)
                && setNeutral(1 / r, 2 / (even + odd), 1 / b);
    }

    boolean setNeutral(float r, float g, float b) {
        float peak = Math.max(r, Math.max(g, b));
        // Reject malformed/near-zero components as a unit, retaining the prior WB.
        if (!(peak > 0 && Float.isFinite(peak) && Math.min(r, Math.min(g, b)) > peak / 32)) return false;
        r /= peak;
        g /= peak;
        b /= peak;
        if (neutral[0] != r || neutral[1] != g || neutral[2] != b) {
            neutral[0] = r; neutral[1] = g; neutral[2] = b;
            for (int c = 0; c < 3; c++) gains[c] = 1 / neutral[c];
            dirty = true;
        }
        return true;
    }

    private static Profile profile(Number ref, ColorSpaceTransform calibration, ColorSpaceTransform color,
                                   ColorSpaceTransform forward, SpecificSettingSensor s, boolean first) {
        int id = ref == null ? -1 : ref.intValue();
        if (s != null) {
            int override = first ? s.referenceIlluminant1 : s.referenceIlluminant2;
            if (override != -1) id = override;
        }
        float[] fm = read(forward, s == null ? null : first ? s.forwardMatrix1 : s.forwardMatrix2);
        if (fm == null) return null;
        float[] cc = read(calibration, s == null ? null : first ? s.calibrationTransform1 : s.calibrationTransform2);
        float[] cm = read(color, s == null ? null : first ? s.colorTransform1 : s.colorTransform2);
        return new Profile(Converter.sStandardIlluminates.get(id), cc, cm, fm);
    }

    private static float[] read(ColorSpaceTransform standard, ColorSpaceTransform override) {
        float[] out = new float[9];
        float[] scratch = new float[9];
        if (override != null) {
            Converter.convertColorspaceTransform(override, out);
            if (usable(out, scratch)) return out;
        }
        if (standard == null) return null;
        Converter.convertColorspaceTransform(standard, out);
        return usable(out, scratch) ? out : null;
    }

    // Capture's Converter.interpolateColor allocates and logs on every iteration. Cache
    // its fixed terms here, sharing its matrix, white-point and temperature math.
    static final class Profile {
        final int kelvin;
        final float[] calibration, xyzToCamera, forward;

        Profile(int kelvin, float[] cc, float[] cm, float[] fm) {
            this.kelvin = kelvin;
            calibration = cc == null ? IDENTITY : cc;
            forward = fm.clone();
            Converter.normalizeFM(forward);
            if (cm != null && kelvin > 0) {
                float[] normalized = cm.clone();
                Converter.normalizeFM(normalized);
                xyzToCamera = new float[9];
                Converter.multiply(calibration, normalized, xyzToCamera);
            } else xyzToCamera = null;
        }
    }

    private double factor(Profile a, Profile b) {
        if (a.xyzToCamera == null || b.xyzToCamera == null || a.kelvin == b.kelvin) return 0;
        double f = 0.5;
        for (int i = 0; i < 30; i++) {
            Converter.lerp(a.xyzToCamera, b.xyzToCamera, f, mix);
            if (!Converter.invert(mix, inverse)) return 0;
            Converter.map(inverse, neutral, reference);
            Converter.calculateCIExyCoordinates(reference[0], reference[1], reference[2], xy);
            double t = Converter.calculateColorTemperature(xy[0], xy[1]);
            if (!Double.isFinite(t)) return 0;
            double target = (1 / Math.max(1, t) - 1.0 / a.kelvin) / (1.0 / b.kelvin - 1.0 / a.kelvin);
            double delta = (Math.max(0, Math.min(1, target)) - f) * 0.5;
            f += delta;
            if (Math.abs(delta) <= 1e-4) break;
        }
        return f;
    }

    boolean applyProfile(Profile a, Profile b) {
        double f = b == null ? 0 : factor(a, b);
        if (f == 0) b = a;
        Converter.lerp(a.calibration, b.calibration, f, mix);
        if (!Converter.invert(mix, inverse)) return false;
        Converter.map(inverse, neutral, reference);
        float peak = Math.max(reference[0], Math.max(reference[1], reference[2]));
        // DNG: forward * diag(1 / referenceNeutral) * inverse(calibration).
        for (int row = 0; row < 3; row++) {
            if (!(reference[row] > peak / 32)) return false;
            float gain = peak / reference[row];
            for (int col = 0; col < 3; col++) inverse[row * 3 + col] *= gain;
        }
        Converter.lerp(a.forward, b.forward, f, mix);
        Converter.multiply(Converter.sXYZtoSRGB, mix, ccm);
        Converter.multiply(ccm, inverse, mix);
        if (!usable(mix, inverse)) return false;
        System.arraycopy(mix, 0, output, 0, 9);
        return true;
    }

    private static boolean usable(float[] m, float[] scratch) {
        for (float v : m) if (!Float.isFinite(v) || Math.abs(v) > 128) return false;
        return Converter.invert(m, scratch);
    }

    static boolean normalizeRows(float[] m) {
        for (int i = 0; i < 9; i += 3) {
            float sum = m[i] + m[i + 1] + m[i + 2];
            if (!(sum > 1e-4f)) return false;
            for (int j = i; j < i + 3; j++) {
                m[j] /= sum;
                if (!(Math.abs(m[j]) < 8)) return false;
            }
        }
        return true;
    }

    void applyBalanced(float[] balanced) {
        // Camera2 CCM maps already balanced RGB: scale its columns, never its rows.
        for (int i = 0; i < 9; i++) output[i] = balanced[i] * gains[i % 3];
    }
}
