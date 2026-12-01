package com.cloudmusic2ktv.dlna;

import android.content.Context;
import android.media.*;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import java.io.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** Real-time source playback with an independent, continuous H.264/AAC output clock. */
final class LiveTranscoder implements AutoCloseable {
    final LiveStreamBuffer stream=new LiveStreamBuffer();
    private final Context context;
    private final Uri source;
    private final CountDownLatch initialized=new CountDownLatch(1);
    private final AtomicLong seekRequest=new AtomicLong(-1);
    private final Thread thread;
    private volatile boolean closed, paused, ended;
    private volatile String failure;
    private volatile long positionUs, durationUs;
    private volatile long endedAt;
    private MediaExtractor videoInput,audioInput;
    private MediaCodec videoDecoder,audioDecoder,videoEncoder,audioEncoder;
    private Surface encoderSurface;
    private LiveVideoSurface surface;
    private final LiveTsMuxer muxer=new LiveTsMuxer();
    private byte[] videoConfig=new byte[0];
    private int rate=48000,channels=2;
    private boolean videoEof,audioEof,videoFinished,audioFinished;
    private boolean needPicture=true;
    private int heldVideo=-1;
    private final MediaCodec.BufferInfo heldVideoInfo=new MediaCodec.BufferInfo();
    private PcmTimeline pcm;

    LiveTranscoder(Context context,Uri source)throws IOException {
        this.context=context.getApplicationContext();this.source=source;
        thread=new Thread(this::run,"live-transcoder");thread.start();
        try {
            if(!initialized.await(30,TimeUnit.SECONDS)){close();throw new IOException("流式编码初始化超时");}
        }catch(InterruptedException e){Thread.currentThread().interrupt();close();throw new InterruptedIOException();}
        if(failure!=null){close();throw new IOException(failure);}
    }
    void seek(long seconds){seekRequest.set(Math.max(0,Math.min(seconds*1_000_000L,Math.max(0,durationUs-100_000))));}
    void setPaused(boolean value){paused=value;}
    boolean ended(){return ended && (stream.drained() || SystemClock.elapsedRealtime()-endedAt>10000);}
    String failure(){return failure;}
    DlnaRenderer.PlaybackInfo info(){
        String state=ended?"STOPPED":!stream.requested()?"TRANSITIONING":paused?"PAUSED_PLAYBACK":"PLAYING";
        return new DlnaRenderer.PlaybackInfo(state,failure==null?"OK":"ERROR_OCCURRED",positionUs/1_000_000,durationUs/1_000_000);
    }

    private MediaExtractor extractor()throws IOException{
        MediaExtractor result=new MediaExtractor();
        try {result.setDataSource(context,source,null);return result;}
        catch(Exception e){result.release();throw new IOException("无法读取视频源，请确认链接可访问且支持定位",e);}
    }
    private static int track(MediaExtractor extractor,String prefix){
        for(int i=0;i<extractor.getTrackCount();i++)if(extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith(prefix))return i;
        return -1;
    }
    private static String hardwareCodec(MediaFormat format,boolean encoder)throws IOException{
        String mime=format.getString(MediaFormat.KEY_MIME);
        for(MediaCodecInfo info:new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()){
            if(info.isEncoder()!=encoder)continue;
            boolean hardware=Build.VERSION.SDK_INT>=29?info.isHardwareAccelerated():
                    !(info.getName().startsWith("OMX.google.")||info.getName().startsWith("c2.android."));
            if(!hardware)continue;
            for(String type:info.getSupportedTypes()) if(type.equalsIgnoreCase(mime))try{
                if(info.getCapabilitiesForType(type).isFormatSupported(format))return info.getName();
            }catch(IllegalArgumentException ignored){}
        }
        throw new IOException("设备没有可用的硬件视频"+(encoder?"编码器":"解码器"));
    }
    private void initialize()throws IOException{
        videoInput=extractor();int v=track(videoInput,"video/");
        if(v<0)throw new IOException("媒体没有视频轨道");
        videoInput.selectTrack(v);MediaFormat format=videoInput.getTrackFormat(v);
        durationUs=format.containsKey(MediaFormat.KEY_DURATION)?format.getLong(MediaFormat.KEY_DURATION):0;
        if(durationUs<=0)throw new IOException("流式兼容模式需要有明确时长的视频");
        int w=format.getInteger(MediaFormat.KEY_WIDTH),h=format.getInteger(MediaFormat.KEY_HEIGHT);
        int rotation=format.containsKey(MediaFormat.KEY_ROTATION)?format.getInteger(MediaFormat.KEY_ROTATION):0;
        if(rotation%180!=0){int tmp=w;w=h;h=tmp;}
        double scale=Math.min(1,Math.min(1280.0/Math.max(w,h),720.0/Math.min(w,h)));
        w=Math.max(16,((int)(w*scale)/16)*16);h=Math.max(16,((int)(h*scale)/16)*16);
        MediaFormat output=MediaFormat.createVideoFormat("video/avc",w,h);
        output.setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        output.setInteger(MediaFormat.KEY_BIT_RATE,4_000_000);output.setInteger(MediaFormat.KEY_FRAME_RATE,30);
        output.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1);
        output.setInteger(MediaFormat.KEY_PROFILE,MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        if(Build.VERSION.SDK_INT>=29)output.setInteger(MediaFormat.KEY_MAX_B_FRAMES,0);
        String enc=hardwareCodec(output,true),dec=hardwareCodec(format,false);
        videoEncoder=MediaCodec.createByCodecName(enc);videoEncoder.configure(output,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoderSurface=videoEncoder.createInputSurface();videoEncoder.start();
        surface=new LiveVideoSurface(encoderSurface,w,h);
        videoDecoder=MediaCodec.createByCodecName(dec);videoDecoder.configure(format,surface.decoderSurface(),null,0);videoDecoder.start();
        audioInput=extractor();int a=track(audioInput,"audio/");
        if(a>=0){
            audioInput.selectTrack(a);MediaFormat af=audioInput.getTrackFormat(a);
            rate=af.getInteger(MediaFormat.KEY_SAMPLE_RATE);channels=af.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            pcm=new PcmTimeline(rate,channels);
            if(channels<1||channels>2)throw new IOException("流式模式暂支持单声道或双声道音频");
            audioDecoder=MediaCodec.createDecoderByType(af.getString(MediaFormat.KEY_MIME));
            af.setInteger(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_16BIT);
            audioDecoder.configure(af,null,null,0);audioDecoder.start();
            MediaFormat ao=MediaFormat.createAudioFormat("audio/mp4a-latm",rate,channels);
            ao.setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            audioEncoder=MediaCodec.createEncoderByType("audio/mp4a-latm");
            // AAC LC permits up to 6144 bits per channel per 1024-sample frame.
            int targetBitrate = channels * Math.min(128_000, 6 * rate);
            MediaCodecInfo.AudioCapabilities capabilities = audioEncoder.getCodecInfo()
                    .getCapabilitiesForType("audio/mp4a-latm").getAudioCapabilities();
            ao.setInteger(MediaFormat.KEY_BIT_RATE, capabilities.getBitrateRange().clamp(targetBitrate));
            audioEncoder.configure(ao,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);audioEncoder.start();
        }else{audioInput.release();audioInput=null;}
        Log.i("UrlDisplayDlna","Live codecs video="+enc+" decoder="+dec+" size="+w+"x"+h+" audio="+(a>=0));
    }
    private void run(){
        try{
            initialize();initialized.countDown();
            long frame=0,audioFrames=0,sourceFrame=0;
            long due=System.nanoTime(), waitingSince=SystemClock.elapsedRealtime();boolean active=false;
            while(!closed){
                long requested=seekRequest.getAndSet(-1);
                if(requested>=0){resetSource(requested);sourceFrame=PcmTimeline.sampleFrame(requested,rate);positionUs=requested;}
                long sourcePosition=sourceFrame*1_000_000L/rate;
                boolean started=stream.requested();
                if(stream.abandoned())throw new IOException("接收端已断开视频流");
                if(!started&&SystemClock.elapsedRealtime()-waitingSince>60000)throw new IOException("接收端未读取视频流");
                if(started&&!active){active=true;due=System.nanoTime();}
                boolean playing=active&&!paused;
                // Decode once while awaiting the renderer, then hold that picture until GET arrives.
                if(playing||frame==0||requested>=0)decodeVideo(sourcePosition);
                drainVideo();drainAudio();
                long outputUs=frame*1_000_000L/30;
                surface.draw(outputUs);drainVideo();
                long audioTarget=(frame+1)*rate/30;
                long audioStart=audioFrames;
                while(audioEncoder!=null&&audioFrames<audioTarget&&!closed){
                    int count=(int)Math.min(1024,audioTarget-audioFrames);
                    byte[] samples=playing?readPcm(sourceFrame+audioFrames-audioStart,count):new byte[count*channels*2];
                    queueAudio(samples,audioFrames*1_000_000L/rate);audioFrames+=count;
                }
                drainAudio();positionUs=sourcePosition;
                if(playing){sourceFrame+=audioTarget-audioStart;if(sourceFrame*1_000_000L/rate>=durationUs){positionUs=durationUs;break;}}
                audioFrames=audioTarget;
                frame++;due+=1_000_000_000L/30;
                // Never send a burst of old frames to catch up after a stall.
                long now=System.nanoTime();if(due<now-100_000_000L)due=now;
                long wait=due-now;if(wait>0)TimeUnit.NANOSECONDS.sleep(wait);
            }
            if(!closed){
                videoEncoder.signalEndOfInputStream();
                if(audioEncoder!=null){
                    int slot=audioEncoder.dequeueInputBuffer(10000);
                    if(slot>=0)audioEncoder.queueInputBuffer(slot,0,0,audioFrames*1_000_000L/rate,MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
                long until=SystemClock.elapsedRealtime()+1500;
                while(SystemClock.elapsedRealtime()<until&&!closed){drainVideo();drainAudio();Thread.sleep(10);}
                endedAt=SystemClock.elapsedRealtime();ended=true;stream.finish();
            }
        }catch(Exception e){
            if(!closed){failure="流式编码失败："+e.getClass().getSimpleName();Log.w("UrlDisplayDlna",failure,e);stream.close();}
        }finally{
            initialized.countDown();release(videoDecoder);release(audioDecoder);release(videoEncoder);release(audioEncoder);
            if(surface!=null)surface.close();if(encoderSurface!=null)encoderSurface.release();
            if(videoInput!=null)videoInput.release();if(audioInput!=null)audioInput.release();
        }
    }
    private static void release(MediaCodec codec){if(codec!=null)try{codec.release();}catch(RuntimeException ignored){}}
    private void resetSource(long us){
        if(heldVideo>=0){videoDecoder.releaseOutputBuffer(heldVideo,false);heldVideo=-1;}
        videoDecoder.flush();videoInput.seekTo(us,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        videoEof=false;videoFinished=false;needPicture=true;
        if(audioDecoder!=null){audioDecoder.flush();audioInput.seekTo(us,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);audioEof=false;audioFinished=false;pcm.clear();}
        Bundle params=new Bundle();params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME,0);videoEncoder.setParameters(params);
    }
    private boolean feed(MediaCodec decoder,MediaExtractor input,boolean eof){
        if(eof)return true;
        int slot=decoder.dequeueInputBuffer(0);if(slot<0)return false;
        ByteBuffer buffer=decoder.getInputBuffer(slot);buffer.clear();int size=input.readSampleData(buffer,0);
        if(size<0){decoder.queueInputBuffer(slot,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);return true;}
        decoder.queueInputBuffer(slot,0,size,input.getSampleTime(),0);input.advance();return false;
    }
    private void decodeVideo(long target)throws Exception{
        long deadline=SystemClock.elapsedRealtime()+15_000;
        boolean rendered=false;
        while(!closed&&!videoFinished){
            if(heldVideo>=0){
                if(heldVideoInfo.presentationTimeUs>target&&!needPicture)return;
                boolean eos=(heldVideoInfo.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
                boolean draw=heldVideoInfo.size>0 && heldVideoInfo.presentationTimeUs>=target-50_000;
                videoDecoder.releaseOutputBuffer(heldVideo,draw);heldVideo=-1;
                if(draw){surface.awaitFrame();rendered=true;needPicture=false;}
                if(eos){videoFinished=true;return;}
            }
            videoEof=feed(videoDecoder,videoInput,videoEof);
            heldVideo=videoDecoder.dequeueOutputBuffer(heldVideoInfo,1000);
            if(heldVideo<0){heldVideo=-1;if(rendered)return;}
            if(SystemClock.elapsedRealtime()>deadline)throw new IOException("视频源定位超时");
        }
    }
    private byte[] readPcm(long start,int frames)throws Exception{
        long end=start+frames;
        long deadline=SystemClock.elapsedRealtime()+15_000;
        while(!closed&&!audioFinished&&!pcm.coversThrough(end)){
            audioEof=feed(audioDecoder,audioInput,audioEof);
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();int slot=audioDecoder.dequeueOutputBuffer(info,1000);
            if(slot==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                MediaFormat f=audioDecoder.getOutputFormat();
                if(f.getInteger(MediaFormat.KEY_SAMPLE_RATE)!=rate||f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)!=channels||
                        (f.containsKey(MediaFormat.KEY_PCM_ENCODING)&&f.getInteger(MediaFormat.KEY_PCM_ENCODING)!=AudioFormat.ENCODING_PCM_16BIT))
                    throw new IOException("不支持音频解码输出格式变化");
            }else if(slot>=0){
                if(info.size>0){ByteBuffer b=audioDecoder.getOutputBuffer(slot);b.position(info.offset);b.limit(info.offset+info.size);byte[] bytes=new byte[info.size];b.get(bytes);
                    pcm.append(info.presentationTimeUs,bytes);pcm.discardBefore(start);}
                audioFinished=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;audioDecoder.releaseOutputBuffer(slot,false);
            }
            if(pcm.bufferedBytes()>4*1024*1024||SystemClock.elapsedRealtime()>deadline)throw new IOException("音频源定位超时");
        }
        return pcm.read(start,frames);
    }
    private void queueAudio(byte[] pcm,long pts)throws Exception{
        long until=SystemClock.elapsedRealtime()+3000;
        while(!closed){
            drainAudio();int slot=audioEncoder.dequeueInputBuffer(1000);
            if(slot>=0){ByteBuffer buffer=audioEncoder.getInputBuffer(slot);buffer.clear();buffer.put(pcm);audioEncoder.queueInputBuffer(slot,0,pcm.length,pts,0);return;}
            if(SystemClock.elapsedRealtime()>until)throw new IOException("音频编码超时");
        }
    }
    private void drainVideo(){
        MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();int slot;
        while((slot=videoEncoder.dequeueOutputBuffer(info,0))!=MediaCodec.INFO_TRY_AGAIN_LATER){
            if(slot==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                MediaFormat f=videoEncoder.getOutputFormat();ByteArrayOutputStream out=new ByteArrayOutputStream();
                for(String key:new String[]{"csd-0","csd-1"})if(f.containsKey(key)){ByteBuffer b=f.getByteBuffer(key).duplicate();byte[] data=new byte[b.remaining()];b.get(data);out.write(data,0,data.length);}videoConfig=out.toByteArray();
            }else if(slot>=0){
                if(info.size>0&&(info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)==0){
                    ByteBuffer b=videoEncoder.getOutputBuffer(slot);b.position(info.offset);b.limit(info.offset+info.size);byte[] data=new byte[info.size];b.get(data);
                    boolean key=(info.flags&MediaCodec.BUFFER_FLAG_KEY_FRAME)!=0;
                    ByteArrayOutputStream out=new ByteArrayOutputStream();
                    if(key){byte[] tables=muxer.tables(audioEncoder!=null);out.write(tables,0,tables.length);}
                    ByteArrayOutputStream au=new ByteArrayOutputStream();byte[] aud={0,0,0,1,9,(byte)0xf0};au.write(aud,0,aud.length);
                    if(key)au.write(videoConfig,0,videoConfig.length);au.write(data,0,data.length);
                    byte[] ts=muxer.video(au.toByteArray(),info.presentationTimeUs,key);out.write(ts,0,ts.length);stream.append(out.toByteArray(),key);
                }
                videoEncoder.releaseOutputBuffer(slot,false);
            }
        }
    }
    private void drainAudio(){
        if(audioEncoder==null)return;
        MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();int slot;
        while((slot=audioEncoder.dequeueOutputBuffer(info,0))!=MediaCodec.INFO_TRY_AGAIN_LATER){
            if(slot>=0){if(info.size>0&&(info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)==0){ByteBuffer b=audioEncoder.getOutputBuffer(slot);b.position(info.offset);b.limit(info.offset+info.size);byte[] data=new byte[info.size];b.get(data);stream.append(muxer.audio(data,Math.max(0,info.presentationTimeUs),rate,channels),false);}audioEncoder.releaseOutputBuffer(slot,false);}
        }
    }
    @Override public void close(){closed=true;stream.close();thread.interrupt();}
    void awaitClosed() throws IOException {
        try { thread.join(5000); }
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
        if(thread.isAlive())throw new IOException("旧视频仍在关闭，请稍后重试");
    }
}
