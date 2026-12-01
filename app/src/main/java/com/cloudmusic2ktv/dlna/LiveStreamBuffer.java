package com.cloudmusic2ktv.dlna;

import java.io.*;
import java.util.*;

/** Bounded fan-out. A slow reader is disconnected instead of building unbounded latency. */
final class LiveStreamBuffer implements HttpRelay.Source, AutoCloseable {
    private static final int LIMIT=2*1024*1024;
    private final Set<Reader> readers=new HashSet<>();
    private final List<byte[]> gop=new ArrayList<>();
    private int gopSize;
    private boolean closed, ended, ready;
    private volatile boolean requested;
    private long lastReaderAt=System.nanoTime();
    boolean requested() { return requested; }
    synchronized boolean abandoned() { return requested && readers.isEmpty() && System.nanoTime()-lastReaderAt>45_000_000_000L; }
    synchronized boolean drained() { return ended && readers.isEmpty(); }

    synchronized void append(byte[] bytes, boolean keyframe) {
        if(closed||ended) return;
        if(keyframe) {gop.clear();gopSize=0;ready=true;}
        if(ready) {
            gop.add(bytes);gopSize+=bytes.length;
            if(gopSize>LIMIT) {gop.clear();gopSize=0;ready=false;}
        }
        for(Reader reader:new ArrayList<>(readers)) {
            if(reader.waiting) {
                if(!keyframe) continue;
                reader.waiting=false;
            }
            if(reader.queued+bytes.length>LIMIT) {reader.done=true;reader.queue.clear();reader.queued=0;readers.remove(reader);lastReaderAt=System.nanoTime();}
            else {reader.queue.add(bytes);reader.queued+=bytes.length;}
        }
        notifyAll();
    }

    @Override public synchronized HttpRelay.Response open(String method, Map<String,String> headers) throws IOException {
        if(closed) throw new IOException("流式播放已停止");
        Map<String,String> response=new LinkedHashMap<>();
        response.put("Content-Type","video/MP2T"); response.put("Accept-Ranges","none");
        response.put("Cache-Control","no-store"); response.put("transferMode.dlna.org","Streaming");
        response.put("contentFeatures.dlna.org","DLNA.ORG_OP=00;DLNA.ORG_CI=1");
        if(method.equals("HEAD")) return new HttpRelay.Response(200,response,null,null);
        if(readers.size()>=4) throw new IOException("流连接数已达上限");
        Reader reader=new Reader(); reader.waiting=!ready;
        if(ready) {reader.queue.addAll(gop);reader.queued=gopSize;}
        readers.add(reader);requested=true;lastReaderAt=System.nanoTime();
        return new HttpRelay.Response(200,response,reader,reader);
    }

    synchronized void finish() {ended=true;notifyAll();}
    @Override public synchronized void close() {
        closed=true;gop.clear();gopSize=0;
        for(Reader r:readers) {r.done=true;r.queue.clear();r.queued=0;}
        readers.clear();notifyAll();
    }
    private final class Reader extends InputStream {
        final Deque<byte[]> queue=new ArrayDeque<>();
        int queued, offset; boolean done,waiting;
        @Override public int read() throws IOException {byte[] b=new byte[1];return read(b,0,1)<0?-1:b[0]&255;}
        @Override public int read(byte[] b,int off,int len)throws IOException {
            if(len==0)return 0;
            synchronized(LiveStreamBuffer.this) {
                while(queue.isEmpty()&&!done&&!closed&&!ended) try{LiveStreamBuffer.this.wait();}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
                if(done||closed||queue.isEmpty())return -1;
                byte[] head=queue.peek();int n=Math.min(len,head.length-offset);
                System.arraycopy(head,offset,b,off,n);offset+=n;queued-=n;
                if(offset==head.length){queue.remove();offset=0;}
                return n;
            }
        }
        @Override public void close(){synchronized(LiveStreamBuffer.this){done=true;queue.clear();readers.remove(this);lastReaderAt=System.nanoTime();LiveStreamBuffer.this.notifyAll();}}
    }
}
