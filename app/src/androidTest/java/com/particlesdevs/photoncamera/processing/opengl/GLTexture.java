package com.particlesdevs.photoncamera.processing.opengl;

import android.graphics.Point;
import android.opengl.GLES30;

import java.nio.Buffer;
import java.nio.ByteBuffer;

import static android.opengl.GLES31.*;
import static com.particlesdevs.photoncamera.processing.opengl.GLContext.checkEglError;
import static javax.microedition.khronos.opengles.GL11.GL_TEXTURE_2D;
import static javax.microedition.khronos.opengles.GL11.GL_TEXTURE_MAG_FILTER;
import static javax.microedition.khronos.opengles.GL11.GL_TEXTURE_MIN_FILTER;

public class GLTexture implements AutoCloseable {
    public Point mSize;
    public final int mGLFormat;
    public final int mTextureID;
    public int mBuffer;
    public boolean isBuffered = false;
    private boolean closed;
    public final GLFormat mFormat;

    public GLTexture(Point size, GLFormat format, Buffer pixels) {
        this(size, format, pixels, GL_LINEAR, GL_CLAMP_TO_EDGE);
    }

    public GLTexture(Point size, GLFormat format, Buffer pixels, int filter, int wrap) {
        mSize = new Point(size);
        mFormat = new GLFormat(format);
        mFormat.filter = filter;
        mFormat.wrap = wrap;
        mGLFormat = mFormat.getGLFormatInternal();
        int[] id = new int[1];
        glGenTextures(1, id, 0);
        mTextureID = id[0];
        glActiveTexture(GL_TEXTURE1 + mTextureID);
        glBindTexture(GL_TEXTURE_2D, mTextureID);
        glTexStorage2D(GL_TEXTURE_2D, 1, mGLFormat, size.x, size.y);
        checkEglError("glTexStorage2D");
        if (pixels != null) loadData(pixels);
        checkEglError("glTexSubImage2D");
        reSetParameters();
        checkEglError("Tex glTexParameter");
    }

    public void loadData(Buffer pixels){
        glBindTexture(GL_TEXTURE_2D, mTextureID);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, mSize.x, mSize.y, mFormat.getGLFormatExternal(), mFormat.getGLType(), pixels);
    }
    /** Uploads raw fp16 (half-float) data, e.g. the Allocator.createF16
     * normalized raw frames. loadData() must NOT be used for these: GLFormat
     * maps FLOAT_16 to GL_FLOAT there because its FloatBuffer payloads carry
     * 32-bit floats that the driver converts on upload, while a ByteBuffer of
     * half floats needs the explicit GL_HALF_FLOAT type. */
    public void loadRawHalf(ByteBuffer pixels){
        glBindTexture(GL_TEXTURE_2D, mTextureID);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, mSize.x, mSize.y, mFormat.getGLFormatExternal(), GL_HALF_FLOAT, pixels);
    }

    void reSetParameters(){
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, mFormat.filter);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, mFormat.filter);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, mFormat.wrap);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, mFormat.wrap);
    }
    public void Bufferize(){
        if(!isBuffered) {
            int[] frameBuffer = new int[1];
            glGenFramebuffers(1,frameBuffer,0);
            mBuffer = frameBuffer[0];
            isBuffered = true;
        }
    }

    public void BufferLoad() {
        Bufferize();
        glBindFramebuffer(GL_FRAMEBUFFER, mBuffer);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, mTextureID, 0);
        glViewport(0, 0, mSize.x, mSize.y);
        checkEglError("Tex BufferLoad");
    }

    public void bind(int slot) {
        glActiveTexture(slot);
        glBindTexture(GL_TEXTURE_2D, mTextureID);
        checkEglError("Tex " + mTextureID + " bind");
    }

    public void textureBuffer(GLFormat outputFormat,ByteBuffer output) {
        int need = mSize.x * mSize.y * outputFormat.mFormat.mSize * outputFormat.mChannels;
        if (output.capacity() < need) throw new IllegalArgumentException("textureBuffer under-capacity " + output.capacity() + " < " + need);
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1);
        glReadPixels(0, 0, mSize.x, mSize.y, outputFormat.getGLFormatExternal(), outputFormat.getGLType(), output);
    }

    /**
     * Sub-rect readback into {@code output} at its position (caller sets
     * position/limit for exactly {@code w*h} texels). Used for banded
     * comparisons and snapshot streaming without full-texture copies.
     */
    public void textureBuffer(GLFormat outputFormat, ByteBuffer output, int x, int y, int w, int h) {
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1);
        glReadPixels(x, y, w, h, outputFormat.getGLFormatExternal(), outputFormat.getGLType(), output);
    }

    public ByteBuffer textureBuffer(GLFormat outputFormat,boolean direct) {
        // FLOAT_16 textures are transferred with GL_FLOAT (32-bit), so the CPU
        // buffer must hold 4 bytes/channel, not the 2-byte on-GPU storage size.
        int bytesPerCh = outputFormat.mFormat == GLFormat.DataType.FLOAT_16 ? 4 : outputFormat.mFormat.mSize;
        ByteBuffer buffer;
        if(!direct) buffer = ByteBuffer.allocate(mSize.x * mSize.y * bytesPerCh * outputFormat.mChannels);
        else buffer = ByteBuffer.allocateDirect(mSize.x * mSize.y * bytesPerCh * outputFormat.mChannels);
        glReadPixels(0, 0, mSize.x, mSize.y, outputFormat.getGLFormatExternal(), outputFormat.getGLType(), buffer);
        return buffer;
    }
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (isBuffered) glDeleteFramebuffers(1, new int[]{mBuffer}, 0);
        glDeleteTextures(1, new int[]{mTextureID}, 0);
    }
}
