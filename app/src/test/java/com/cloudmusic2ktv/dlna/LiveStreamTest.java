package com.cloudmusic2ktv.dlna;

import org.junit.Test;
import static org.junit.Assert.*;
import java.io.*;
import java.util.*;

public class LiveStreamTest {
    private static int payload(byte[] ts,int at){return at+4+((ts[at+3]&0x20)!=0?1+(ts[at+4]&255):0);}
    @Test public void tablesHaveValidCrcAndAudioMapping(){
        byte[] ts=new LiveTsMuxer().tables(true);assertEquals(376,ts.length);
        for(int offset:new int[]{0,188}){
            assertEquals(0x47,ts[offset]&255);int start=payload(ts,offset)+1;
            int length=((ts[start+1]&15)<<8)|(ts[start+2]&255);int crc=0xffffffff;
            for(int i=start;i<start+length+3;i++){crc^=(ts[i]&255)<<24;for(int b=0;b<8;b++)crc=(crc<<1)^(crc<0?0x04c11db7:0);}
            assertEquals(0,crc);
        }
        int pmt=payload(ts,188)+1;assertEquals(0x1b,ts[pmt+12]);assertEquals(0x0f,ts[pmt+17]);
    }
    @Test public void packetizationPreservesPayloadClockAndContinuity(){
        LiveTsMuxer mux=new LiveTsMuxer();byte[] input=new byte[10000];new Random(9).nextBytes(input);
        byte[] ts=mux.video(input,1234567,true);ByteArrayOutputStream pes=new ByteArrayOutputStream();int cc=0;
        for(int at=0;at<ts.length;at+=188){assertEquals(0x47,ts[at]&255);assertEquals(cc++&15,ts[at+3]&15);int p=payload(ts,at);pes.write(ts,p,at+188-p);}
        byte[] data=pes.toByteArray();assertArrayEquals(input,Arrays.copyOfRange(data,14,data.length));
        long pts=((long)(data[9]&14)<<29)|((long)(data[10]&255)<<22)|((long)(data[11]&254)<<14)|((long)(data[12]&255)<<7)|((data[13]&254)>>1);
        assertEquals(1234567L*90/1000,pts);assertEquals(0x50,ts[5]&0x50);
    }
    @Test public void lateReadersStartAtLatestKeyframeAndFinishDrains()throws Exception{
        LiveStreamBuffer stream=new LiveStreamBuffer();stream.append(new byte[]{1},true);stream.append(new byte[]{2},false);
        stream.append(new byte[]{3},true);stream.append(new byte[]{4},false);
        try(HttpRelay.Response response=stream.open("GET",Collections.emptyMap())){
            assertEquals("none",response.headers.get("Accept-Ranges"));stream.finish();
            assertEquals(3,response.body.read());assertEquals(4,response.body.read());assertEquals(-1,response.body.read());
        }finally{stream.close();}
    }
    @Test public void slowReaderDisconnectsWithoutUnboundedQueue()throws Exception{
        LiveStreamBuffer stream=new LiveStreamBuffer();
        try(HttpRelay.Response response=stream.open("GET",Collections.emptyMap())){
            stream.append(new byte[1024*1024],true);stream.append(new byte[1024*1024+1],false);
            assertEquals(-1,response.body.read());
        }finally{stream.close();}
    }
}
