package com.particlesdevs.photoncamera.processing.render;

import org.junit.Test;

import java.util.Scanner;

import static org.junit.Assert.*;

public class ColorCorrectionTransformTest {
    public static String testInputMatrix = "MATRIX\n\n1.0,1.1,1.2\n1.3,1.4,1.5\n1.6,1.7,1.8\n";
    public static String testInputMatrixes = "MATRIXES\n\n0.0,0.1,0.2\n\n1.0,1.1,1.2\n1.3,1.4,1.5\n1.6,1.7,1.8\n\n2.0,2.1,2.2\n\n3.0,3.1,3.2\n3.3,3.4,3.5\n3.6,3.7,3.8\n";
    public static float[] assertMatrix = {1.0F,1.1F,1.2F,1.3F,1.4F,1.5F,1.6F,1.7F,1.8F};
    public static float[] assertMatrix2 = {3.0F,3.1F,3.2F,3.3F,3.4F,3.5F,3.6F,3.7F,3.8F};
    public static float[] assertPoint = {0.0F,0.1F,0.2F};
    public static float[] assertPoint2 = {2.0F,2.1F,2.2F};

    public static float[] assertCombine = {1.7333333F, 1.8333333F, 1.9333334F, 2.0333333F, 2.1333332F, 2.2333333F, 2.3333335F, 2.4333334F, 2.5333333F};

    ColorCorrectionTransform testColorCorrectionTransform = new ColorCorrectionTransform();

    /**
     * Purpose: Read String to Matrix
     * Input : String
     * Expected
     *  assertMatrix = testColorCorrectionTransform.matrix
     */
    @Test
    public void FillCCTTestMatrix() {
        assertTrue(testColorCorrectionTransform.readMatrixProfile(new Scanner(testInputMatrix)));
        assertArrayEquals(assertMatrix, testColorCorrectionTransform.matrix,0);
    }

    /**
     * Purpose: Read String to Matrixes
     * Input : String
     * Expected
     *  assertMatrix = testColorCorrectionTransform.matrix
     *  assertMatrix2 = testColorCorrectionTransform.matrix2
     *  assertPoint = testColorCorrectionTransform.point1
     *  assertPoint2 = testColorCorrectionTransform.point2
     */
    @Test
    public void FillCCTTestMatrixes() {
        assertTrue(testColorCorrectionTransform.readMatrixProfile(new Scanner(testInputMatrixes)));
        assertArrayEquals(assertMatrix, testColorCorrectionTransform.matrix,0);
        assertArrayEquals(assertMatrix2, testColorCorrectionTransform.matrix2,0);
        assertArrayEquals(assertPoint, testColorCorrectionTransform.point1,0);
        assertArrayEquals(assertPoint2, testColorCorrectionTransform.point2,0);
    }

    @Test
    public void legacyCubeProfilesLeaveCameraMatrixInUse() {
        for (String type : new String[]{"CUBE", "CUBES"}) {
            ColorCorrectionTransform transform = new ColorCorrectionTransform();
            transform.matrix = assertMatrix.clone();
            assertFalse(transform.readMatrixProfile(new Scanner(type + "\n")));
            assertArrayEquals(assertMatrix, transform.matrixFor(new float[]{1, 1, 1}), 0);
        }
    }

    /**
     * Purpose: combine value of matrix
     * Input : float[]
     * Expected
     *  assertCombine = interpolated display matrix
     */
    @Test
    public void interpolatesMatrixForWhitePoint() {
        assertTrue(testColorCorrectionTransform.readMatrixProfile(new Scanner(testInputMatrixes)));
        float[] output = testColorCorrectionTransform.matrixFor(new float[]{0.1F, 0.2F, 0.3F});
        assertArrayEquals(assertCombine, output,0.0000001F);
    }
}
