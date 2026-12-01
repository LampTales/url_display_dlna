package com.cloudmusic2ktv.dlna;

import org.junit.Test;
import static org.junit.Assert.*;
import java.util.Arrays;

public class PcmTimelineTest {
    @Test public void differentDecoderAndEncoderBlockSizesPreserveEverySample() {
        for (int rate : new int[]{44100,48000}) for (int channels : new int[]{1,2}) {
            int frames=rate*3, stride=channels*2;
            byte[] reference=new byte[frames*stride];
            for(int i=0;i<reference.length;i++)reference[i]=(byte)(1+i%127);
            PcmTimeline timeline=new PcmTimeline(rate,channels);
            int decoded=0, consumed=0;
            for(int videoFrame=0;videoFrame<90;videoFrame++) {
                int target=(videoFrame+1)*rate/30;
                while(consumed<target) {
                    int count=Math.min(1024,target-consumed);
                    while(!timeline.coversThrough(consumed+count)) {
                        int end=Math.min(frames,decoded+1024);
                        timeline.append(decoded*1_000_000L/rate,Arrays.copyOfRange(reference,decoded*stride,end*stride));
                        decoded=end;
                    }
                    assertArrayEquals("rate="+rate+" frame="+consumed,
                            Arrays.copyOfRange(reference,consumed*stride,(consumed+count)*stride),timeline.read(consumed,count));
                    consumed+=count;
                }
            }
            assertEquals(frames,consumed);assertEquals(0,timeline.bufferedBytes());
        }
    }

    @Test public void pauseAndSeekDoNotReusePreviousTimeline() {
        PcmTimeline timeline=new PcmTimeline(48000,1);
        byte[] data=new byte[4096];Arrays.fill(data,(byte)42);
        timeline.append(0,data);
        assertArrayEquals(Arrays.copyOf(data,2048),timeline.read(0,1024));
        // Pause produces silence elsewhere and does not consume source PCM.
        assertArrayEquals(Arrays.copyOf(data,2048),timeline.read(1024,1024));
        timeline.clear();Arrays.fill(data,(byte)11);timeline.append(20_000_000,data);
        assertArrayEquals(Arrays.copyOf(data,2048),timeline.read(960000,1024));
        timeline.clear();Arrays.fill(data,(byte)77);timeline.append(5_000_000,data);
        assertArrayEquals(Arrays.copyOf(data,2048),timeline.read(240000,1024));
    }

    @Test public void genuineTimestampGapsRemainSilent() {
        PcmTimeline timeline=new PcmTimeline(48000,1);
        timeline.append(0,new byte[]{1,1,2,2});
        timeline.append(1000,new byte[]{3,3});
        byte[] output=timeline.read(0,49);
        assertEquals(1,output[0]);assertEquals(2,output[2]);
        for(int i=4;i<96;i++)assertEquals(0,output[i]);
        assertEquals(3,output[96]);
    }
}
