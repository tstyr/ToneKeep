package jp.tonekeep.app;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Debug;
import android.os.SystemClock;
import android.provider.MediaStore;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class SongRangeDeviceTest {
    @Test public void estimatesKnownNotesDuringPlaybackAndInheritsForPitchExport() throws Exception {
        Instrumentation instrument=InstrumentationRegistry.getInstrumentation();
        Context app=instrument.getTargetContext();
        var resolver=app.getContentResolver();
        DownloadStore jobs=new DownloadStore(app);
        ContentValues values=new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME,"ToneKeep-range-fixture.wav");
        values.put(MediaStore.Downloads.MIME_TYPE,"audio/wav");
        values.put(MediaStore.Downloads.RELATIVE_PATH,"Download/ToneKeep-range-test");
        values.put(MediaStore.Downloads.IS_PENDING,1);
        Uri uri=resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
        assertNotNull(uri);
        Activity activity=null;
        DownloadStore.Entry source=null,task=null,shifted=null;
        try {
            try(OutputStream out=resolver.openOutputStream(uri)){assertNotNull(out);out.write(fixture());}
            values.clear();values.put(MediaStore.Downloads.IS_PENDING,0);resolver.update(uri,values,null,null);
            var entry=jobs.enqueue(new MediaInfo.Track("range","自作音域サンプル","ToneKeep","https://example.invalid/range",
                    "test",3,false,List.of()),"","テスト");
            jobs.update(entry.id(),"complete","fixture",100,uri.toString(),"ToneKeep-range-fixture.wav");
            source=jobs.find(entry.id());
            activity=instrument.startActivitySync(new Intent(app,MainActivity.class).putExtra("library",true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            final Activity window=activity;
            final DownloadStore.Entry playable=source;
            var open=MainActivity.class.getDeclaredMethod("openFile",DownloadStore.Entry.class);open.setAccessible(true);
            instrument.runOnMainSync(()->{
                try{open.invoke(window,playable);}
                catch(Exception e){throw new AssertionError(e);}
            });
            long playbackDeadline=SystemClock.elapsedRealtime()+4000;
            while(!PlaybackCore.get(app).isPlaying() && SystemClock.elapsedRealtime()<playbackDeadline)Thread.sleep(20);
            assertTrue("Playback started before the analysis",PlaybackCore.get(app).isPlaying());
            Debug.MemoryInfo before=new Debug.MemoryInfo();Debug.getMemoryInfo(before);
            long start=SystemClock.elapsedRealtime(), cpu=android.os.Process.getElapsedCpuTime();
            task=jobs.enqueueRange(uri.toString(),source.title(),false,true,false);
            instrument.runOnMainSync(()->DownloadService.start(window));
            await(jobs,task.id());
            Debug.MemoryInfo after=new Debug.MemoryInfo();Debug.getMemoryInfo(after);
            android.util.Log.i("ToneKeepRangeTest","mixed ms="+(SystemClock.elapsedRealtime()-start)
                    +" appCpuMs="+(android.os.Process.getElapsedCpuTime()-cpu)
                    +" pssBeforeKiB="+before.getTotalPss()+" pssAfterKiB="+after.getTotalPss());
            SongRange.Store store=new SongRange.Store(app);
            var result=store.get(uri.toString());
            assertNotNull(result);
            assertEquals(57,result.pitch("low"));
            assertEquals(75,result.pitch("high"));
            assertEquals("local-mix",result.range().getString("source"));
            assertTrue(result.range().isNull("chestHigh"));
            assertTrue(result.range().isNull("falsettoHigh"));
            long cacheStart=SystemClock.elapsedRealtimeNanos();
            for(int i=0;i<100;i++)assertEquals(57,store.get(uri.toString()).pitch("low"));
            android.util.Log.i("ToneKeepRangeTest","100 cache reads ms="+
                    (SystemClock.elapsedRealtimeNanos()-cacheStart)/1_000_000.0);

            var shared=new org.json.JSONObject(result.range().toString()).put("source","fixture catalogue");
            String hash=shared.getString("audioHash");
            try {
                store.save("",shared,true);
                assertEquals("fixture catalogue",new SongRange.Store(app).shared(hash).getString("source"));
                assertNull(store.shared("0".repeat(64)));
            } finally {
                store.db.delete("range_catalog","audio_hash=?",new String[]{hash});
            }


            shifted=jobs.enqueuePitch(uri.toString(),source.title(),new PitchSettings(-3,true,"flac"));
            instrument.runOnMainSync(()->DownloadService.start(window));
            var output=await(jobs,shifted.id());
            long deadline=SystemClock.elapsedRealtime()+3000;
            SongRange.ViewData inherited=null;
            while(SystemClock.elapsedRealtime()<deadline&&(inherited=store.get(output.contentUri()))==null)Thread.sleep(40);
            assertNotNull(inherited);
            assertEquals(54,inherited.pitch("low"));
            assertEquals(72,inherited.pitch("high"));

            var select=MainActivity.class.getDeclaredMethod("selectPitch",String.class,String.class);select.setAccessible(true);
            instrument.runOnMainSync(()->{
                try{
                    PlaybackCore.get(app).stop();
                    select.invoke(window,uri.toString(),playable.title());
                    ((MainActivity)window).setRangeKey(-3);
                }catch(Exception e){throw new AssertionError(e);}
            });
            instrument.waitForIdleSync();
            Thread.sleep(200);
            var captured=new java.util.concurrent.atomic.AtomicReference<Bitmap>();
            instrument.runOnMainSync(()->{
                android.view.View content=window.findViewById(android.R.id.content);
                var metrics=window.getResources().getDisplayMetrics();
                int width=content.getWidth()>0?content.getWidth():metrics.widthPixels;
                int height=content.getHeight()>0?content.getHeight():metrics.heightPixels;
                content.forceLayout();
                content.measure(android.view.View.MeasureSpec.makeMeasureSpec(width,android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(height,android.view.View.MeasureSpec.EXACTLY));
                content.layout(0,0,width,height);
                Bitmap bitmap=Bitmap.createBitmap(content.getWidth(),content.getHeight(),Bitmap.Config.ARGB_8888);
                content.draw(new android.graphics.Canvas(bitmap));
                captured.set(bitmap);
            });
            Bitmap screenshot=captured.get();
            assertNotNull(screenshot);
            values.clear();
            values.put(MediaStore.Downloads.DISPLAY_NAME,"song-range-studio.png");
            values.put(MediaStore.Downloads.MIME_TYPE,"image/png");
            values.put(MediaStore.Downloads.RELATIVE_PATH,"Download/ToneKeep-verification");
            values.put(MediaStore.Downloads.IS_PENDING,1);
            Uri capture=resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
            assertNotNull(capture);
            try(OutputStream out=resolver.openOutputStream(capture)){assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG,100,out));}
            screenshot.recycle();
            values.clear();values.put(MediaStore.Downloads.IS_PENDING,0);resolver.update(capture,values,null,null);
        } finally {
            if(activity!=null){
                final Activity window=activity;
                instrument.runOnMainSync(()->{PlaybackCore.get(app).stop();window.finish();});
            }
            for(var entry:new DownloadStore.Entry[]{source,task,shifted}){
                if(entry==null)continue;
                var saved=jobs.find(entry.id());
                if(saved!=null&&!saved.contentUri().isEmpty()&&!saved.contentUri().equals(uri.toString()))
                    resolver.delete(Uri.parse(saved.contentUri()),null,null);
                jobs.database().delete("jobs","id=?",new String[]{entry.id()});
            }
            resolver.delete(uri,null,null);
        }
    }

    private static DownloadStore.Entry await(DownloadStore store,String id) throws Exception {
        long deadline=SystemClock.elapsedRealtime()+40_000;
        while(SystemClock.elapsedRealtime()<deadline){
            var task=store.find(id);
            if(task!=null&&!task.active()){
                assertEquals(task.message(),"complete",task.status());
                return task;
            }
            Thread.sleep(40);
        }
        throw new AssertionError("音源処理がタイムアウトしました");
    }
    private static byte[] fixture() {
        int rate=16000, frames=3*rate;
        ByteBuffer wav=ByteBuffer.allocate(44+frames*4).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(36+frames*4).putInt(0x45564157).putInt(0x20746d66).putInt(16)
                .putShort((short)1).putShort((short)2).putInt(rate).putInt(rate*4).putShort((short)4).putShort((short)16)
                .putInt(0x61746164).putInt(frames*4);
        for(int midi:new int[]{57,60,75}){
            double f=440*Math.pow(2,(midi-69)/12.0);
            for(int i=0;i<rate;i++){
                double t=i/(double)rate,phase=2*Math.PI*f*t;
                double env=Math.max(0,Math.min(1,Math.min(t*45,(.88-t)*60)));
                double vocal=env*(8000*Math.sin(phase)+2600*Math.sin(2*phase)+1400*Math.sin(3*phase));
                double side=3100*(Math.sin(2*Math.PI*82.41*t)+.42*Math.sin(2*Math.PI*987.77*t));
                wav.putShort((short)(vocal+side)).putShort((short)(vocal-side));
            }
        }
        return wav.array();
    }
}
