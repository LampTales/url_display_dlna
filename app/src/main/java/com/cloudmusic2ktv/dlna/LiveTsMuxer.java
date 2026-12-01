package com.cloudmusic2ktv.dlna;

import java.io.ByteArrayOutputStream;

/** Single-program H.264/AAC transport stream. All timestamps belong to the output clock. */
final class LiveTsMuxer {
    private final int[] continuity = new int[8192];

    byte[] tables(boolean audio) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        section(out, 0, new byte[]{0, (byte)0xb0, 13, 0, 1, (byte)0xc1, 0, 0, 0, 1, (byte)0xf0, 0});
        ByteArrayOutputStream pmt = new ByteArrayOutputStream();
        int length = audio ? 23 : 18;
        byte[] header = {2, (byte)0xb0, (byte)length, 0, 1, (byte)0xc1, 0, 0,
                (byte)0xe1, 0, (byte)0xf0, 0, 0x1b, (byte)0xe1, 0, (byte)0xf0, 0};
        pmt.write(header, 0, header.length);
        if (audio) { byte[] entry = {0x0f, (byte)0xe1, 1, (byte)0xf0, 0}; pmt.write(entry, 0, entry.length); }
        section(out, 4096, pmt.toByteArray());
        return out.toByteArray();
    }

    byte[] video(byte[] annexB, long ptsUs, boolean key) { return pes(256, 0xe0, annexB, ptsUs, true, key); }
    byte[] audio(byte[] rawAac, long ptsUs, int rate, int channels) {
        int[] rates = {96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000,7350};
        int index = -1;
        for (int i=0;i<rates.length;i++) if(rates[i]==rate) index=i;
        if(index<0 || channels<1 || channels>7 || rawAac.length+7>8191) throw new IllegalArgumentException("Unsupported AAC format");
        int n=rawAac.length+7;
        byte[] adts=new byte[n];
        adts[0]=(byte)0xff; adts[1]=(byte)0xf1;
        adts[2]=(byte)(0x40 | index<<2 | channels>>2);
        adts[3]=(byte)((channels&3)<<6 | n>>11); adts[4]=(byte)(n>>3);
        adts[5]=(byte)((n&7)<<5 | 0x1f); adts[6]=(byte)0xfc;
        System.arraycopy(rawAac,0,adts,7,rawAac.length);
        return pes(257,0xc0,adts,ptsUs,false,false);
    }

    private void section(ByteArrayOutputStream out, int pid, byte[] data) {
        int crc=0xffffffff;
        for(byte b:data) { crc^=(b&255)<<24; for(int i=0;i<8;i++) crc=(crc<<1)^((crc<0)?0x04c11db7:0); }
        byte[] payload=new byte[data.length+5];
        System.arraycopy(data,0,payload,1,data.length);
        for(int i=0;i<4;i++) payload[data.length+1+i]=(byte)(crc >>> (24-i*8));
        packetize(out,pid,payload,-1,false);
    }

    private byte[] pes(int pid,int stream,byte[] data,long us,boolean pcr,boolean key) {
        long pts=(us*90/1000)&0x1ffffffffL;
        byte[] payload=new byte[data.length+14];
        payload[2]=1; payload[3]=(byte)stream;
        int length=stream==0xe0?0:data.length+8;
        payload[4]=(byte)(length>>8); payload[5]=(byte)length;
        payload[6]=(byte)0x80; payload[7]=(byte)0x80; payload[8]=5;
        payload[9]=(byte)(0x21 | ((pts>>30)&7)<<1); payload[10]=(byte)(pts>>22);
        payload[11]=(byte)(((pts>>15)&127)<<1|1); payload[12]=(byte)(pts>>7);
        payload[13]=(byte)((pts&127)<<1|1);
        System.arraycopy(data,0,payload,14,data.length);
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        packetize(out,pid,payload,pcr?pts:-1,key);
        return out.toByteArray();
    }

    private void packetize(ByteArrayOutputStream out,int pid,byte[] payload,long pcr,boolean key) {
        int offset=0;
        while(offset<payload.length) {
            boolean first=offset==0, clock=first&&pcr>=0;
            int count=Math.min(payload.length-offset,clock?176:184);
            int adaptation=184-count;
            byte[] packet=new byte[188]; java.util.Arrays.fill(packet,(byte)0xff);
            packet[0]=0x47; packet[1]=(byte)((first?0x40:0)|(pid>>8)); packet[2]=(byte)pid;
            packet[3]=(byte)((adaptation>0?0x30:0x10)|(continuity[pid]++&15));
            if(adaptation>0) {
                packet[4]=(byte)(adaptation-1);
                if(adaptation>1) packet[5]=(byte)((clock?0x10:0)|(first&&key?0x40:0));
                if(clock) {
                    packet[6]=(byte)(pcr>>25); packet[7]=(byte)(pcr>>17); packet[8]=(byte)(pcr>>9);
                    packet[9]=(byte)(pcr>>1); packet[10]=(byte)((pcr&1)<<7|0x7e); packet[11]=0;
                }
            }
            System.arraycopy(payload,offset,packet,4+adaptation,count); offset+=count;
            out.write(packet,0,188);
        }
    }
}
