package com.particlesdevs.photoncamera.processing.render;

import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.ColorSpaceTransform;
import com.particlesdevs.photoncamera.util.Log;
import android.util.SparseIntArray;

import java.util.Arrays;

public class Converter {
    /**
     * Matrix to convert from XYZ output to sRGB space.
     */
    public static final float[] sXYZtoSRGB = new float[]{
            3.1338561f, -1.6168667f, -0.4906146f,
            -0.9787684f, 1.9161415f, 0.0334540f,
            0.0719453f, -0.2289914f, 1.4052427f
    };
    /**
     * Matrix to convert linear sRGB to linear Display P3 (both D65).
     * Standard Display P3 primaries; rows sum to one so neutral white stays
     * neutral.
     */
    public static final float[] sRGBtoDisplayP3 = new float[]{
            0.8224621f, 0.1775379f, 0.0000000f,
            0.0331942f, 0.9668058f, 0.0000000f,
            0.0170826f, 0.0723974f, 0.9105200f
    };
    /**
     * Display P3 luminance coefficients (the Y row of the P3 RGB -> XYZ
     * matrix). Used by the Ultra HDR gain-map passes so Ysdr/Yhdr are both
     * measured in the base image's color space.
     */
    public static final float[] sDisplayP3Luma = new float[]{
            0.2289746f, 0.6917385f, 0.0792869f
    };
    /**
     * Coefficients for a 3rd order polynomial, ordered from highest to lowest power.
     * Adapted to transform from [0,1] to [0,1]
     */
    public static final float[] CUSTOM_ACR3_TONEMAP_CURVE_COEFFS = new float[]{
            -0.78360f / 1.0063f, 0.84690f / 1.0063f, 0.9430f / 1.0063f, 0f
            //-1.087f, 1.643f, 0.443f, 0f
    };
    /**
     * Matrix to convert from the ProPhoto RGB colorspace to CIE XYZ colorspace.
     */
    public static final float[] sProPhotoToXYZ = new float[]{
            0.797779f, 0.135213f, 0.031303f,
            0.288000f, 0.711900f, 0.000100f,
            0.000000f, 0.000000f, 0.825105f
    };
    /**
     * Matrix to convert from CIE XYZ colorspace to ProPhoto RGB colorspace.
     */
    public static final float[] sXYZtoProPhoto = new float[]{
            1.345753f, -0.255603f, -0.051025f,
            -0.544426f, 1.508096f, 0.020472f,
            0.000000f, 0.000000f, 1.211968f
    };
    private static final int NO_ILLUMINANT = -1;
    public static final SparseIntArray sStandardIlluminates = new SparseIntArray();
    /**
     * The D50 whitepoint coordinates in CIE XYZ colorspace.
     */
    private static final float[] D50_XYZ = new float[]{0.9642f, 1, 0.8249f};
    private static final String TAG = "Converter";
    private static final boolean DEBUG = true;

    // Retain the Android lookup used by manual WB. The interpolation itself also runs
    // on the JVM, where SparseIntArray is an Android stub.
    static {
        for (int id = 1; id <= CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_ISO_STUDIO_TUNGSTEN; id++) {
            int temperature = illuminantTemperature(id);
            if (temperature != NO_ILLUMINANT) sStandardIlluminates.append(id, temperature);
        }
    }

    private static int illuminantTemperature(int id) {
        return switch (id) {
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT -> 6504;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLUORESCENT -> 4230;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN -> 2856;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLASH -> 5500;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FINE_WEATHER -> 5500;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_CLOUDY_WEATHER -> 6500;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_SHADE -> 7500;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT_FLUORESCENT -> 6430;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAY_WHITE_FLUORESCENT -> 5000;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_COOL_WHITE_FLUORESCENT -> 4230;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_WHITE_FLUORESCENT -> 3450;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A -> 2856;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_B -> 4874;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_C -> 6774;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55 -> 5503;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65 -> 6504;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75 -> 7504;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50 -> 5003;
            case CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_ISO_STUDIO_TUNGSTEN -> 3200;
            default -> NO_ILLUMINANT;
        };
    }

    /** Capture and CRAW replay share the same DNG interpolation and ProPhoto working space.
     * A single profile (no second forward matrix) needs no temperature estimate.
     * Returns the interpolation factor used by the capture profile's hue/saturation maps. */
    public static double interpolateColor(int ref1, int ref2, float[] calibration1, float[] calibration2,
            float[] color1, float[] color2, float[] forward1, float[] forward2, float[] neutral,
            float[] sensorToProPhoto, float[] proPhotoToSRGB) {
        double factor = 0;
        if (forward2 != null) {
            factor = findDngInterpolationFactor(ref1, ref2, calibration1, calibration2,
                    normalized(color1), normalized(color2), neutral);
        } else {
            forward2 = forward1;
            calibration2 = calibration1;
        }
        float[] sensorToXYZ = new float[9];
        calculateCameraToXYZD50Transform(normalized(forward1), normalized(forward2),
                calibration1, calibration2, neutral, factor, sensorToXYZ);
        multiply(sXYZtoProPhoto, sensorToXYZ, sensorToProPhoto);
        multiply(sXYZtoSRGB, sProPhotoToXYZ, proPhotoToSRGB);
        return factor;
    }

    private static float[] normalized(float[] matrix) {
        float[] copy = matrix.clone();
        normalizeFM(copy);
        return copy;
    }

    /**
     * Calculate the transform from the raw camera sensor colorspace to CIE XYZ colorspace with a
     * D50 whitepoint.
     *
     * @param forwardTransform1     forward transform matrix corresponding to the first reference
     *                              illuminant.
     * @param forwardTransform2     forward transform matrix corresponding to the second reference
     *                              illuminant.
     * @param calibrationTransform1 calibration transform matrix corresponding to the first
     *                              reference illuminant.
     * @param calibrationTransform2 calibration transform matrix corresponding to the second
     *                              reference illuminant.
     * @param neutralColorPoint     the neutral color point used to calculate the interpolation factor.
     * @param interpolationFactor   the interpolation factor to use for the forward and
     *                              calibration transforms.
     * @param outputTransform       set to the full sensor to XYZ colorspace transform.
     */
    public static void calculateCameraToXYZD50Transform(float[] forwardTransform1,
                                                        float[] forwardTransform2, float[] calibrationTransform1, float[] calibrationTransform2,
                                                        float[/*3*/] neutralColorPoint, double interpolationFactor,
            /*out*/float[] outputTransform) {
        float[] cameraNeutral = new float[]{neutralColorPoint[0],
                neutralColorPoint[1], neutralColorPoint[2]};
        if (DEBUG) Log.d(TAG, "Camera neutral: " + Arrays.toString(cameraNeutral));
        float[] interpolatedCC = new float[9];
        lerp(calibrationTransform1, calibrationTransform2, interpolationFactor,
                interpolatedCC);
        float[] inverseInterpolatedCC = new float[9];
        if (!invert(interpolatedCC, /*out*/inverseInterpolatedCC)) {
            throw new IllegalArgumentException("Cannot invert interpolated calibration transform" +
                    ", input matrices are invalid.");
        }
        if (DEBUG) Log.d(TAG, "Inverted interpolated CalibrationTransform: " +
                Arrays.toString(inverseInterpolatedCC));
        float[] referenceNeutral = new float[3];
        map(inverseInterpolatedCC, cameraNeutral, /*out*/referenceNeutral);
        if (DEBUG) Log.d(TAG, "Reference neutral: " + Arrays.toString(referenceNeutral));
        
        float refN0 = Math.max(referenceNeutral[0], 1e-6f);
        float refN1 = Math.max(referenceNeutral[1], 1e-6f);
        float refN2 = Math.max(referenceNeutral[2], 1e-6f);
        float maxNeutral = Math.max(Math.max(refN0, refN1), refN2);
        
        float[] D = new float[]{maxNeutral / refN0, 0, 0,
                0, maxNeutral / refN1, 0,
                0, 0, maxNeutral / refN2};
        if (DEBUG) Log.d(TAG, "Reference Neutral Diagonal: " + Arrays.toString(D));
        float[] intermediate = new float[9];
        float[] intermediate2 = new float[9];
        lerp(forwardTransform1, forwardTransform2, interpolationFactor, /*out*/intermediate);
        if (DEBUG) Log.d(TAG, "Interpolated ForwardTransform: " + Arrays.toString(intermediate));
        multiply(D, inverseInterpolatedCC, /*out*/intermediate2);
        multiply(intermediate, intermediate2, /*out*/outputTransform);
    }

    /**
     * Find the interpolation factor to use with the RAW matrices given a neutral color point.
     *
     * @param referenceIlluminant1  first reference illuminant.
     * @param referenceIlluminant2  second reference illuminant.
     * @param calibrationTransform1 calibration matrix corresponding to the first reference
     *                              illuminant.
     * @param calibrationTransform2 calibration matrix corresponding to the second reference
     *                              illuminant.
     * @param colorMatrix1          color matrix corresponding to the first reference illuminant.
     * @param colorMatrix2          color matrix corresponding to the second reference illuminant.
     * @param neutralColorPoint     the neutral color point used to calculate the interpolation factor.
     * @return the interpolation factor corresponding to the given neutral color point.
     */
    public static double findDngInterpolationFactor(int referenceIlluminant1,
                                                    int referenceIlluminant2, float[] calibrationTransform1, float[] calibrationTransform2,
                                                    float[] colorMatrix1, float[] colorMatrix2, float[/*3*/] neutralColorPoint) {
        int colorTemperature1 = illuminantTemperature(referenceIlluminant1);
        if (colorTemperature1 == NO_ILLUMINANT) {
            throw new IllegalArgumentException("No such illuminant for reference illuminant 1: " +
                    referenceIlluminant1);
        }
        int colorTemperature2 = illuminantTemperature(referenceIlluminant2);
        if (colorTemperature2 == NO_ILLUMINANT) {
            throw new IllegalArgumentException("No such illuminant for reference illuminant 2: " +
                    referenceIlluminant2);
        }
        if (DEBUG) Log.d(TAG, "ColorTemperature1: " + colorTemperature1);
        if (DEBUG) Log.d(TAG, "ColorTemperature2: " + colorTemperature2);
        double interpolationFactor = 0.5; // Initial guess for interpolation factor
        double oldInterpolationFactor = interpolationFactor;
        double lastDiff = Double.MAX_VALUE;
        double tolerance = 0.0001;
        float[] XYZToCamera1 = new float[9];
        float[] XYZToCamera2 = new float[9];
        multiply(calibrationTransform1, colorMatrix1, /*out*/XYZToCamera1);
        multiply(calibrationTransform2, colorMatrix2, /*out*/XYZToCamera2);
        float[] cameraNeutral = new float[]{neutralColorPoint[0],
                neutralColorPoint[1], neutralColorPoint[2]};
        float[] neutralGuess = new float[3];
        float[] interpolationXYZToCamera = new float[9];
        float[] interpolationXYZToCameraInverse = new float[9];
        double lower = Math.min(colorTemperature1, colorTemperature2);
        double upper = Math.max(colorTemperature1, colorTemperature2);
        if (DEBUG) {
            Log.d(TAG, "calibrationTransform1: " + Arrays.toString(calibrationTransform1));
            Log.d(TAG, "colorMatrix1: " + Arrays.toString(colorMatrix1));
            Log.d(TAG, "XYZtoCamera1: " + Arrays.toString(XYZToCamera1));
            Log.d(TAG, "XYZtoCamera2: " + Arrays.toString(XYZToCamera2));
            Log.d(TAG, "Finding interpolation factor, initial guess 0.5...");
        }
        
        double[] xy = new double[2];
        // Iteratively guess xy value, find new CCT, and update interpolation factor.
        int loopLimit = 30;
        int count = 0;
        while (lastDiff > tolerance && loopLimit > 0) {
            if (DEBUG) Log.d(TAG, "Loop count " + count);
            lerp(XYZToCamera1, XYZToCamera2, interpolationFactor, interpolationXYZToCamera);
            if (!invert(interpolationXYZToCamera, /*out*/interpolationXYZToCameraInverse)) {
                throw new IllegalArgumentException(
                        "Cannot invert XYZ to Camera matrix, input matrices are invalid." + Arrays.toString(interpolationXYZToCamera) + " " + Arrays.toString(interpolationXYZToCameraInverse));
            }
            map(interpolationXYZToCameraInverse, cameraNeutral, /*out*/neutralGuess);
            calculateCIExyCoordinates(neutralGuess[0], neutralGuess[1], neutralGuess[2], /*out*/xy);
            double colorTemperature = calculateColorTemperature(xy[0], xy[1]);
            if (colorTemperature <= lower) {
                interpolationFactor = 1;
            } else if (colorTemperature >= upper) {
                interpolationFactor = 0;
            } else {
                double invCT = 1.0 / colorTemperature;
                interpolationFactor = (invCT - 1.0 / upper) / (1.0 / lower - 1.0 / upper);
            }
            if (lower == colorTemperature1) {
                interpolationFactor = 1.0 - interpolationFactor;
            }
            interpolationFactor = (interpolationFactor + oldInterpolationFactor) / 2;
            lastDiff = Math.abs(oldInterpolationFactor - interpolationFactor);
            oldInterpolationFactor = interpolationFactor;
            loopLimit--;
            count++;
            if (DEBUG) {
                Log.d(TAG, "CameraToXYZ chosen: " + Arrays.toString(interpolationXYZToCameraInverse));
                Log.d(TAG, "XYZ neutral color guess: " + Arrays.toString(neutralGuess));
                Log.d(TAG, "xy coordinate: " + Arrays.toString(xy));
                Log.d(TAG, "xy color temperature: " + colorTemperature);
                Log.d(TAG, "New interpolation factor: " + interpolationFactor);
            }
        }
        if (loopLimit == 0) {
            Log.w(TAG, "Could not converge on interpolation factor, using factor " + interpolationFactor +
                    " with remaining error factor of " + lastDiff);
        }
        return interpolationFactor;
    }

    /**
     * Calculate the x,y chromaticity coordinates in CIE 1931 x,y chromaticity space from the given
     * CIE XYZ coordinates.
     *
     * @param X the CIE XYZ X coordinate.
     * @param Y the CIE XYZ Y coordinate.
     * @param Z the CIE XYZ Z coordinate.
     * @return the [x, y] chromaticity coordinates as doubles.
     */
    public static double[] calculateCIExyCoordinates(double X, double Y, double Z) {
        double[] ret = new double[]{0.0, 0.0};
        calculateCIExyCoordinates(X, Y, Z, ret);
        return ret;
    }

    /**
     * In-place allocation-free calculation of CIE 1931 x,y chromaticity coordinates.
     */
    public static void calculateCIExyCoordinates(double X, double Y, double Z, /*out*/double[] outXy) {
        double sum = X + Y + Z;
        if (sum <= 1e-9) {
            outXy[0] = 0.3127; // D65 fallback
            outXy[1] = 0.3290;
            return;
        }
        outXy[0] = X / sum;
        outXy[1] = Y / sum;
    }

    /**
     * Calculate the correlated color temperature (CCT) for a given x,y chromaticity in CIE 1931 x,y
     * chromaticity space using McCamy's cubic approximation algorithm given in:
     * <p>
     * McCamy, Calvin S. (April 1992).
     * "Correlated color temperature as an explicit function of chromaticity coordinates".
     * Color Research & Application 17 (2): 142–144
     *
     * @param x x chromaticity component.
     * @param y y chromaticity component.
     * @return the CCT associated with this chromaticity coordinate.
     */
    public static double calculateColorTemperature(double x, double y) {
        double denom = y - 0.1858;
        if (Math.abs(denom) < 1e-9) {
            denom = (denom < 0) ? -1e-9 : 1e-9;
        }
        double n = (x - 0.332) / denom;
        return -449 * Math.pow(n, 3) + 3525 * Math.pow(n, 2) - 6823.3 * n + 5520.33;
    }

    /**
     * Invert a 3x3 matrix, or return false if the matrix is singular.
     *
     * @param m      matrix to invert.
     * @param output set the output to be the inverse of m.
     */
    public static boolean invert(float[] m, /*out*/float[] output) {
        double a00 = m[0];
        double a01 = m[1];
        double a02 = m[2];
        double a10 = m[3];
        double a11 = m[4];
        double a12 = m[5];
        double a20 = m[6];
        double a21 = m[7];
        double a22 = m[8];
        double t00 = a11 * a22 - a21 * a12;
        double t01 = a21 * a02 - a01 * a22;
        double t02 = a01 * a12 - a11 * a02;
        double t10 = a20 * a12 - a10 * a22;
        double t11 = a00 * a22 - a20 * a02;
        double t12 = a10 * a02 - a00 * a12;
        double t20 = a10 * a21 - a20 * a11;
        double t21 = a20 * a01 - a00 * a21;
        double t22 = a00 * a11 - a10 * a01;
        double det = a00 * t00 + a01 * t10 + a02 * t20;
        if (Math.abs(det) < 1e-9) {
            return false; // Inverse too close to zero, not invertible.
        }
        output[0] = (float) (t00 / det);
        output[1] = (float) (t01 / det);
        output[2] = (float) (t02 / det);
        output[3] = (float) (t10 / det);
        output[4] = (float) (t11 / det);
        output[5] = (float) (t12 / det);
        output[6] = (float) (t20 / det);
        output[7] = (float) (t21 / det);
        output[8] = (float) (t22 / det);
        return true;
    }

    /**
     * Map a 3d column vector using the given matrix.
     *
     * @param matrix float array containing 3x3 matrix to map vector by.
     * @param input  3 dimensional vector to map.
     * @param output 3 dimensional vector result.
     */
    public static void map(float[] matrix, float[] input, /*out*/float[] output) {
        output[0] = input[0] * matrix[0] + input[1] * matrix[1] + input[2] * matrix[2];
        output[1] = input[0] * matrix[3] + input[1] * matrix[4] + input[2] * matrix[5];
        output[2] = input[0] * matrix[6] + input[1] * matrix[7] + input[2] * matrix[8];
    }

    /**
     * Pre-multiplies a linear-sRGB display matrix with the sRGB -> Display P3
     * transform, returning a new matrix. The input is not modified.
     */
    public static float[] toDisplayP3(float[] matrix) {
        if (matrix == null) {
            return null;
        }
        float[] out = new float[9];
        multiply(sRGBtoDisplayP3, matrix, out);
        return out;
    }

    /** Applies {@link #toDisplayP3(float[])} to every matrix in a cube set. */
    public static float[][] toDisplayP3(float[][] matrices) {
        if (matrices == null) {
            return null;
        }
        float[][] out = new float[matrices.length][];
        for (int i = 0; i < matrices.length; i++) {
            out[i] = toDisplayP3(matrices[i]);
        }
        return out;
    }

    //Multiply matrices
    public static void multiply(float[] a, float[] b, /*out*/float[] output) {
        output[0] = a[0] * b[0] + a[1] * b[3] + a[2] * b[6];
        output[3] = a[3] * b[0] + a[4] * b[3] + a[5] * b[6];
        output[6] = a[6] * b[0] + a[7] * b[3] + a[8] * b[6];
        output[1] = a[0] * b[1] + a[1] * b[4] + a[2] * b[7];
        output[4] = a[3] * b[1] + a[4] * b[4] + a[5] * b[7];
        output[7] = a[6] * b[1] + a[7] * b[4] + a[8] * b[7];
        output[2] = a[0] * b[2] + a[1] * b[5] + a[2] * b[8];
        output[5] = a[3] * b[2] + a[4] * b[5] + a[5] * b[8];
        output[8] = a[6] * b[2] + a[7] * b[5] + a[8] * b[8];
    }

    public static double lerp(double a, double b, double f) {
        return (a * (1.0f - f)) + (b * f);
    }

    public static void lerp(float[] a, float[] b, double f, /*out*/float[] result) {
        for (int i = 0; i < 9; i++) {
            result[i] = (float) lerp(a[i], b[i], f);
        }
    }

    /**
     * Transpose a 3x3 matrix in-place.
     *
     * @param m the matrix to transpose.
     * @return the transposed matrix.
     */
    public static float[] transpose(/*inout*/float[/*9*/] m) {
        float t = m[1];
        m[1] = m[3];
        m[3] = t;
        t = m[2];
        m[2] = m[6];
        m[6] = t;
        t = m[5];
        m[5] = m[7];
        m[7] = t;
        return m;
    }

    /**
     * Convert a 9x9 {@link ColorSpaceTransform} to a matrix and write the matrix into the
     * output.
     *
     * @param xForm  a {@link ColorSpaceTransform} to transform.
     * @param output the 3x3 matrix to overwrite.
     */
    public static void convertColorspaceTransform(ColorSpaceTransform xForm, /*out*/float[] output) {
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                output[i * 3 + j] = xForm.getElement(j, i).floatValue();
            }
        }
    }

    /**
     * Normalize ForwardMatrix to ensure that sensor whitepoint [1, 1, 1] maps to D50 in CIE XYZ
     * colorspace.
     *
     * @param forwardMatrix a 3x3 matrix containing a DNG ForwardTransform to be normalized.
     */
    public static void normalizeFM(/*inout*/float[] forwardMatrix) {
        float[] tmp = new float[]{1, 1, 1};
        float[] xyz = new float[3];
        map(forwardMatrix, tmp, /*out*/xyz);
        float[] intermediate = new float[9];
        float[] m = new float[]{1.0f / xyz[0], 0, 0, 0, 1.0f / xyz[1], 0, 0, 0, 1.0f / xyz[2]};
        multiply(m, forwardMatrix, /*out*/ intermediate);
        float[] m2 = new float[]{D50_XYZ[0], 0, 0, 0, D50_XYZ[1], 0, 0, 0, D50_XYZ[2]};
        multiply(m2, intermediate, /*out*/forwardMatrix);
    }
}