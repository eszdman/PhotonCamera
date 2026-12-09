package com.particlesdevs.photoncamera.processing.opengl;

import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES30;
import android.opengl.GLUtils;

import com.particlesdevs.photoncamera.util.Log;

import static android.opengl.EGL14.EGL_HEIGHT;
import static android.opengl.EGL14.EGL_NONE;
import static android.opengl.EGL14.EGL_NO_CONTEXT;
import static android.opengl.EGL14.EGL_NO_SURFACE;
import static android.opengl.EGL14.EGL_WIDTH;
import static android.opengl.EGL14.eglChooseConfig;
import static android.opengl.EGL14.eglCreateContext;
import static android.opengl.EGL14.eglCreatePbufferSurface;
import static android.opengl.EGL14.eglDestroyContext;
import static android.opengl.EGL14.eglDestroySurface;
import static android.opengl.EGL14.eglGetDisplay;
import static android.opengl.EGL14.eglInitialize;
import static android.opengl.EGL14.eglMakeCurrent;
import static android.opengl.EGL14.eglTerminate;

public class GLContext implements AutoCloseable {
    private EGLDisplay mDisplay;
    private EGLContext mContext;
    private EGLSurface mSurface;
    public GLProg mProgram;

    public GLContext(int surfaceWidth, int surfaceHeight) {
        createContext(surfaceWidth,surfaceHeight);

    }
    public void createContext(int surfaceWidth, int surfaceHeight){
        int[] major = new int[2];
        int[] minor = new int[2];
        mDisplay = eglGetDisplay(GLDrawParams.EGLDisplay);
        eglInitialize(mDisplay, major, 0, minor, 0);
        int[] numConfig = new int[1];
        if (!eglChooseConfig(mDisplay, GLDrawParams.attribList, 0,
                null, 0, 0, numConfig, 0)
                || numConfig[0] == 0) {
            throw new RuntimeException("OpenGL config count zero");
        }
        int configSize = numConfig[0];
        EGLConfig[] configs = new EGLConfig[configSize];
        if (!eglChooseConfig(mDisplay, GLDrawParams.attribList, 0,
                configs, 0, configSize, numConfig, 0)) {
            throw new RuntimeException("OpenGL config loading failed");
        }
        if (configs[0] == null) {
            throw new RuntimeException("OpenGL config is null");
        }
        mContext = eglCreateContext(mDisplay, configs[0], EGL_NO_CONTEXT, GLDrawParams.contextAttributeList, 0);
        // Use 1x1 pbuffer; FBO holds full frame, avoids EGL max pbuffer limit
        mSurface = eglCreatePbufferSurface(mDisplay, configs[0], new int[]{
                EGL_WIDTH, 1,
                EGL_HEIGHT, 1,
                EGL_NONE
        }, 0);
        eglMakeCurrent(mDisplay, mSurface, mSurface, mContext);
        mProgram = new GLProg();
    }

    static void checkEglError(String operation) {
        int error = GLES30.glGetError();
        if (error != GLES30.GL_NO_ERROR) Log.v("GLContext", operation + ": " + GLUtils.getEGLErrorString(error));
    }

    @Override
    public void close() {
        if (mDisplay == null) return;
        try {
            if (mProgram != null) mProgram.close();
        } catch (Exception ignored) {}
        try {
            eglMakeCurrent(mDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        } catch (Exception ignored) {}
        try {
            if (mContext != null) eglDestroyContext(mDisplay, mContext);
        } catch (Exception ignored) {}
        try {
            if (mSurface != null) eglDestroySurface(mDisplay, mSurface);
        } catch (Exception ignored) {}
        try {
            eglTerminate(mDisplay);
        } catch (Exception ignored) {}
        mDisplay = null;
        mContext = null;
        mSurface = null;
    }
}
