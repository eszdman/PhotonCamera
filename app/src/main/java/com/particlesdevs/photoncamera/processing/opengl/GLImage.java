package com.particlesdevs.photoncamera.processing.opengl;

import android.graphics.Point;

import java.nio.ByteBuffer;

public final class GLImage implements AutoCloseable {
    public final Point size;
    final GLFormat glFormat;
    public ByteBuffer byteBuffer;

    public GLImage(Point size, GLFormat format, ByteBuffer pixels) {
        this.size = size;
        this.glFormat = format;
        this.byteBuffer = pixels;
    }

    @Override public void close() {
        byteBuffer = null;
    }
}
