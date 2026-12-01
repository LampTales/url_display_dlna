package com.cloudmusic2ktv.dlna;

import android.app.Instrumentation;
import android.os.Bundle;
import android.net.Uri;
import java.io.*;
import java.net.*;

/** Explicit adb-only hardware smoke: source must be a disposable fixture in the target files directory. */
public final class LiveSmokeInstrumentation extends Instrumentation {
    private Bundle arguments;
    @Override public void onCreate(Bundle args){super.onCreate(args);arguments=args;start();}
    @Override public void onStart(){
        Bundle result=new Bundle();LiveTranscoder live=null;HttpRelay relay=null, sourceRelay=null;
        try {
            File file=new File(getTargetContext().getFilesDir(),"live-fixture.mp4");
            String source=arguments.getString("source",Uri.fromFile(file).toString());
            if ("true".equals(arguments.getString("httpSource"))) {
                sourceRelay=new HttpRelay(InetAddress.getByName("127.0.0.1"),".mp4",
                        new LocalMediaSource(getTargetContext().getContentResolver(),Uri.fromFile(file),"video/mp4"),null);
                source=sourceRelay.url();
            }
            live=new LiveTranscoder(getTargetContext(),Uri.parse(source));
            relay=new HttpRelay(InetAddress.getByName("127.0.0.1"),".ts",live.stream,null);
            HttpURLConnection http=(HttpURLConnection)new URL(relay.url()).openConnection();
            http.setReadTimeout(20000);http.connect();
            final HttpURLConnection connection=http;
            Thread reader=new Thread(()->{
                try(InputStream in=connection.getInputStream();OutputStream out=new FileOutputStream(new File(getTargetContext().getFilesDir(),"live-smoke.ts"))){
                    byte[] bytes=new byte[65536];int n;while((n=in.read(bytes))>=0)out.write(bytes,0,n);
                }catch(IOException ignored){}finally{connection.disconnect();}
            });reader.start();
            Thread.sleep(4000);check(live);long before=live.info().position;
            if(before<2)throw new AssertionError("source did not advance: "+before);
            live.setPaused(true);Thread.sleep(500);long pause=live.info().position;
            Thread.sleep(2000);check(live);if(live.info().position!=pause)throw new AssertionError("pause advanced");
            live.seek(20);Thread.sleep(2000);check(live);
            if(Math.abs(live.info().position-20)>1)throw new AssertionError("paused seek failed: "+live.info().position);
            live.setPaused(false);Thread.sleep(4000);check(live);
            if(live.info().position<22)throw new AssertionError("resume failed");
            live.seek(5);Thread.sleep(3000);check(live);
            if(live.info().position<6||live.info().position>10)throw new AssertionError("backward seek failed: "+live.info().position);
            live.seek(live.info().duration-2);
            // EOF includes encoder draining and the bounded HTTP tail, not just source time.
            long deadline=android.os.SystemClock.elapsedRealtime()+15000;
            while(!live.ended()&&android.os.SystemClock.elapsedRealtime()<deadline){Thread.sleep(100);check(live);}
            if(!live.ended())throw new AssertionError("EOF not reached: "+live.info().state+" "+live.info().position+"/"+live.info().duration);
            reader.join(3000);if(reader.isAlive())throw new AssertionError("HTTP did not finish");
            result.putString("result","PASS: hardware encode/decode, HTTP, pause, forward/back seek, resume, EOF");
            finish(-1,result);
        }catch(Throwable e){result.putString("result","FAIL: "+e);finish(0,result);}
        finally{if(relay!=null)relay.close();if(live!=null)live.close();if(sourceRelay!=null)sourceRelay.close();}
    }
    private static void check(LiveTranscoder live){if(live.failure()!=null)throw new AssertionError(live.failure());}
}
