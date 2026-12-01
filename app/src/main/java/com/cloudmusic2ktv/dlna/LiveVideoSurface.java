package com.cloudmusic2ktv.dlna;

import android.graphics.SurfaceTexture;
import android.opengl.*;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.nio.*;
import java.io.IOException;

/** Decoder SurfaceTexture -> encoder Surface, without CPU readback. Owned by the codec thread. */
final class LiveVideoSurface implements AutoCloseable {
    private EGLDisplay display=EGL14.EGL_NO_DISPLAY;
    private EGLContext context=EGL14.EGL_NO_CONTEXT;
    private EGLSurface window=EGL14.EGL_NO_SURFACE;
    private SurfaceTexture texture;
    private Surface decoderSurface;
    private HandlerThread callbacks;
    private int program, textureId;
    private final Object frameLock=new Object();
    private boolean available, hasFrame;
    private final float[] transform=new float[16];
    private final FloatBuffer vertices=ByteBuffer.allocateDirect(16*4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    Surface decoderSurface(){return decoderSurface;}

    LiveVideoSurface(Surface encoder, int width,int height) throws IOException {
        try {
            display=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version=new int[2];
            if(!EGL14.eglInitialize(display,version,0,version,1))throw new IOException("无法初始化 EGL");
            int[] attributes={EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,
                    EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,0x3142,1,EGL14.EGL_NONE};
            EGLConfig[] configs=new EGLConfig[1];int[] count=new int[1];
            if(!EGL14.eglChooseConfig(display,attributes,0,configs,0,1,count,0)||count[0]==0)throw new IOException("没有可编码的 EGL 配置");
            context=EGL14.eglCreateContext(display,configs[0],EGL14.EGL_NO_CONTEXT,new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE},0);
            window=EGL14.eglCreateWindowSurface(display,configs[0],encoder,new int[]{EGL14.EGL_NONE},0);
            if(!EGL14.eglMakeCurrent(display,window,window,context))throw new IOException("无法建立编码画面");
            int[] ids=new int[1];GLES20.glGenTextures(1,ids,0);textureId=ids[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,textureId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
            texture=new SurfaceTexture(textureId);
            callbacks=new HandlerThread("live-frame-events");callbacks.start();
            texture.setOnFrameAvailableListener(t->{synchronized(frameLock){available=true;frameLock.notifyAll();}},new Handler(callbacks.getLooper()));
            decoderSurface=new Surface(texture);
            String vs="attribute vec4 aPosition; attribute vec2 aTex; uniform mat4 uTransform; varying vec2 vTex; void main(){gl_Position=aPosition;vTex=(uTransform*vec4(aTex,0.0,1.0)).xy;}";
            String fs="#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES uTexture; varying vec2 vTex; void main(){gl_FragColor=texture2D(uTexture,vTex);}";
            int v=shader(GLES20.GL_VERTEX_SHADER,vs),f=shader(GLES20.GL_FRAGMENT_SHADER,fs);
            program=GLES20.glCreateProgram();GLES20.glAttachShader(program,v);GLES20.glAttachShader(program,f);GLES20.glLinkProgram(program);
            GLES20.glDeleteShader(v);GLES20.glDeleteShader(f);
            int[] ok=new int[1];GLES20.glGetProgramiv(program,GLES20.GL_LINK_STATUS,ok,0);
            if(ok[0]==0)throw new IOException("画面合成程序链接失败");
            vertices.put(new float[]{-1,-1,0,0, 1,-1,1,0, -1,1,0,1, 1,1,1,1}).position(0);
            GLES20.glViewport(0,0,width,height);GLES20.glClearColor(0,0,0,1);
        }catch(Exception e){close();if(e instanceof IOException)throw (IOException)e;throw new IOException("画面编码初始化失败",e);}
    }
    private static int shader(int type,String source)throws IOException{
        int id=GLES20.glCreateShader(type);GLES20.glShaderSource(id,source);GLES20.glCompileShader(id);
        int[] ok=new int[1];GLES20.glGetShaderiv(id,GLES20.GL_COMPILE_STATUS,ok,0);
        if(ok[0]==0){GLES20.glDeleteShader(id);throw new IOException("画面着色器编译失败");}return id;
    }
    void awaitFrame()throws IOException,InterruptedException{
        synchronized(frameLock){long until=android.os.SystemClock.elapsedRealtime()+2000;
            while(!available){long left=until-android.os.SystemClock.elapsedRealtime();if(left<=0)throw new IOException("视频解码画面超时");frameLock.wait(left);}
            available=false;
        }
        texture.updateTexImage();texture.getTransformMatrix(transform);hasFrame=true;
    }
    void draw(long ptsUs)throws IOException{
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if(hasFrame){
            GLES20.glUseProgram(program);GLES20.glActiveTexture(GLES20.GL_TEXTURE0);GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,textureId);
            int pos=GLES20.glGetAttribLocation(program,"aPosition"),uv=GLES20.glGetAttribLocation(program,"aTex");
            vertices.position(0);GLES20.glVertexAttribPointer(pos,2,GLES20.GL_FLOAT,false,16,vertices);GLES20.glEnableVertexAttribArray(pos);
            vertices.position(2);GLES20.glVertexAttribPointer(uv,2,GLES20.GL_FLOAT,false,16,vertices);GLES20.glEnableVertexAttribArray(uv);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program,"uTransform"),1,false,transform,0);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program,"uTexture"),0);GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
        }
        EGLExt.eglPresentationTimeANDROID(display,window,ptsUs*1000);
        if(!EGL14.eglSwapBuffers(display,window))throw new IOException("视频编码画面提交失败");
    }
    @Override public void close(){
        if(decoderSurface!=null)decoderSurface.release();if(texture!=null)texture.release();
        if(callbacks!=null)callbacks.quitSafely();
        if(display!=EGL14.EGL_NO_DISPLAY){
            if(program!=0)GLES20.glDeleteProgram(program);
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT);
            if(window!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(display,window);
            if(context!=EGL14.EGL_NO_CONTEXT)EGL14.eglDestroyContext(display,context);
            EGL14.eglReleaseThread();EGL14.eglTerminate(display);
        }
    }
}
