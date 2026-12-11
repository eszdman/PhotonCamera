package com.particlesdevs.photoncamera.processing.render;

import com.particlesdevs.photoncamera.util.Log;
import android.util.Pair;

import com.particlesdevs.photoncamera.processing.parameters.FrameNumberSelector;

public class NoiseModeler {
    // Match the minimum variance coefficient used by the native merge shader inputs.
    private static final double MIN_NOISE = 1e-10;
    private static String TAG = "NoiseModeler";
    public Pair<Double,Double>[] baseModel;
    public Pair<Double,Double>[] computeModel;
    public int AnalogueISO;
    public int SensivityISO;
    private final double inputVarianceScale;
    double adaptiveMpy = 1.0;
    public NoiseModeler(Pair<Double,Double>[] inModel, Integer analogISO, Integer ISO, int bayer, SpecificSettingSensor specificSettingSensor) {
        this(inModel, analogISO, ISO, bayer, specificSettingSensor, false);
    }

    public NoiseModeler(Pair<Double,Double>[] inModel, Integer analogISO, Integer ISO, int bayer,
                        SpecificSettingSensor specificSettingSensor, boolean binned) {
        // The native binning sums four taps and the black/white levels grow
        // by four. In normalized units this averages four independent pixels:
        // both variance coefficients fall by four (sigma falls by two).
        inputVarianceScale = binned ? 0.25 : 1.0;
        AnalogueISO = analogISO;
        SensivityISO = ISO;
        baseModel = new Pair[3];
        computeModel = new Pair[3];
        boolean hasCalibration = specificSettingSensor != null && specificSettingSensor.ModelerExists;
        if (inModel == null || inModel.length == 0 || inModel[0].first == 0.0 || hasCalibration) {
            Pair<Double, Double> CustomGeneratorS;
            Pair<Double, Double> CustomGeneratorO;
            if (hasCalibration) {
                double[] avrdouble = new double[4];
                int cnt = 0;
                for (double[] ind : specificSettingSensor.NoiseModelerArr) {
                    for (double v : ind) {
                        //Average only bayer models, not cross generators
                        avrdouble[cnt] += v;
                    }
                    avrdouble[cnt]/=ind.length;
                    /*avrdouble[0] += ind[0];
                    avrdouble[1] += ind[1];
                    avrdouble[2] += ind[2];
                    avrdouble[3] += ind[3];*/
                    cnt++;
                }
                CustomGeneratorS = new Pair<>(avrdouble[0], avrdouble[1]);
                CustomGeneratorO = new Pair<>(avrdouble[2], avrdouble[3]);
            } else {
                CustomGeneratorS = new Pair<>(0.0000025720647, 0.000028855721);
                CustomGeneratorO = new Pair<>(0.000000000039798506, 0.000000046578279);
            }
            Pair<Double,Double> computedModel = new Pair<>(computeNoiseModelS(ISO,CustomGeneratorS),computeNoiseModelO(ISO,CustomGeneratorO));
            //Test
            /*
            Pair<Double, Double> TestsGenerator = new Pair<>(1.0798706869238175e-06, -8.618818353621416e-06);
            Pair<Double, Double> TestoGenerator = new Pair<>(5.790989178667454e-12, 3.7009550769043865e-07);
            Pair<Double,Double> computedModel = new Pair<>(computeNoiseModelS(ISO,TestsGenerator),computeNoiseModelO(ISO,TestoGenerator));
             */
            baseModel[0] = new Pair<>(computedModel.first, computedModel.second);
            baseModel[1] = new Pair<>(computedModel.first, computedModel.second);
            baseModel[2] = new Pair<>(computedModel.first, computedModel.second);
        } else {
            if (inModel.length == 1) {
                baseModel[0] = new Pair<>(inModel[0].first, inModel[0].second);
                baseModel[1] = new Pair<>(inModel[0].first, inModel[0].second);
                baseModel[2] = new Pair<>(inModel[0].first, inModel[0].second);
            }
            if (inModel.length == 3) {
                baseModel[0] = new Pair<>(inModel[0].first, inModel[0].second);
                baseModel[1] = new Pair<>(inModel[1].first, inModel[1].second);
                baseModel[2] = new Pair<>(inModel[2].first, inModel[2].second);
            }
            if (inModel.length == 4) {
                baseModel[0] = new Pair<>(inModel[0].first, inModel[0].second);
                baseModel[1] = new Pair<>((inModel[1].first + inModel[2].first) / 2.0, (inModel[1].second + inModel[2].second) / 2.0);
                baseModel[2] = new Pair<>(inModel[3].first, inModel[3].second);
            }
        }

        // Clamp evaluated variance terms, not the signed calibration coefficients.
        for (int c = 0; c < baseModel.length; c++) {
            baseModel[c] = scaledNoise(baseModel[c], inputVarianceScale);
        }
        Log.d(TAG, "NoiseModel0->" + baseModel[0]);
        Log.d(TAG, "NoiseModel1->" + baseModel[1]);
        Log.d(TAG, "NoiseModel2->" + baseModel[2]);
        computeStackingNoiseModel();
        Log.d(TAG, "ComputedNoiseModel0->" + computeModel[0]);
        Log.d(TAG, "ComputedNoiseModel1->" + computeModel[1]);
        Log.d(TAG, "ComputedNoiseModel2->" + computeModel[2]);
    }
    public void setAdaptiveMpy(double mpy){
        adaptiveMpy = mpy;
    }

    public void computeStackingNoiseModel(){
        computeStackingNoiseModel(FrameNumberSelector.frameCount);
    }
    public void computeStackingNoiseModel(int FrameCnt){
        for (int c = 0; c < baseModel.length; c++) {
            computeModel[c] = scaledNoise(baseModel[c], adaptiveMpy / FrameCnt);
        }
    }

    private static Pair<Double, Double> scaledNoise(Pair<Double, Double> model, double scale) {
        return new Pair<>(Math.max(MIN_NOISE, model.first * scale),
                Math.max(MIN_NOISE, model.second * scale));
    }
    private double computeNoiseModelS(double Sensitivity,Pair<Double,Double> sGenerator) {
        double returning = sGenerator.first * Sensitivity + sGenerator.second;
        if(returning < 0.0) {
            Log.d("NoiseModeler","Negative noise model sGenerator at Sensivity:"+ Sensitivity+
                    ",First:"+sGenerator.first+
                    ",Second:"+sGenerator.second);
        }
        return returning;
    }

    public double SPlace(double Sensitivity) {
        return (4.2917797046733595e-07 * Sensitivity + 6.293375122210356e-06)
                * inputVarianceScale;
    }

    public double OPlace(double Sensitivity) {
        double dGain = Math.max(Sensitivity/AnalogueISO,1.0);
        return ((2.18746307756334e-13 * Sensitivity*Sensitivity)
                + (2.1731291715765075e-07*dGain*dGain)) * inputVarianceScale;
    }

    private double computeNoiseModelO(double Sensitivity,Pair<Double,Double> oGenerator) {
        double dGain = Math.max(Sensitivity/AnalogueISO,1.0);
        double returning = (oGenerator.first * Sensitivity*Sensitivity) + (oGenerator.second*dGain*dGain);
        if(returning < 0.0) {
            Log.d("NoiseModeler","Negative noise model oGenerator at Sensivity:"+Sensitivity+
                    ",Dgain:"+dGain+
                    ",First:"+oGenerator.first+
                    ",Second:"+oGenerator.second);
        }
        return returning;
    }

}
