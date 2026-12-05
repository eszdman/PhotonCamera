package com.particlesdevs.photoncamera.processing.opengl.postpipeline;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.processing.opengl.GLTexture;
import com.particlesdevs.photoncamera.processing.opengl.nodes.Node;

public class DemosaicQUAD extends Node {
    public DemosaicQUAD() {
        super("", "Demosaic");
    }

    @Override
    public void Compile() {}
    float gradSize = 1.5f;
    @Override
    public int halo() {
        return 8; // 4x4 quad cells + taps; harness-proven
    }

    public void Run() {
        gradSize = getTuning("GradSize",gradSize);
        GLTexture glTexture;
        glTexture = previousNode.WorkingTexture;
        //Gradients
        glProg.useAssetProgram("demosaic/demosaicp0quad");
        glProg.setTexture("RawBuffer", glTexture);
        glProg.setVar("CfaPattern", basePipeline.mParameters.cfaPattern);
        glProg.drawBlocks(basePipeline.getMain3());
        GLTexture outp;
        //glUtils.convertVec4(basePipeline.getMain3(),"in1");
        //glUtils.SaveProgResult(basePipeline.getMain3().mSize,"deriv");


        //Green channel
        glProg.useAssetProgram("demosaic/demosaicp12quad");
        glProg.setVar("GRADSIZE", gradSize);
        glProg.setVar("NOISES", basePipeline.noiseS);
        glProg.setVar("NOISEO", basePipeline.noiseO);
        glProg.setTexture("RawBuffer",previousNode.WorkingTexture);
        glProg.setTexture("GradBuffer",basePipeline.getMain3());
        glProg.setVar("CfaPattern", basePipeline.mParameters.cfaPattern);
        GLTexture prev = previousNode.WorkingTexture;
        outp = basePipeline.main1;
        if(basePipeline.main1 == previousNode.WorkingTexture){
            outp = basePipeline.main2;
        }
        glProg.drawBlocks(outp);

        //Colour channels

        glProg.useAssetProgram("demosaic/demosaicp2quad");
        glProg.setTexture("RawBuffer", glTexture);
        glProg.setTexture("GreenBuffer", outp);
        glProg.setVar("whitePoint",basePipeline.mParameters.whitePoint);
        glProg.setVar("CfaPattern", basePipeline.mParameters.cfaPattern);
        WorkingTexture = basePipeline.getMain3();
        glProg.drawBlocks(WorkingTexture);
        glProg.close();
    }
}
