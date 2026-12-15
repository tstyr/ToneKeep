package jp.tonekeep.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;

final class SongRange {
    private static final String[] NAMES={"C","C♯","D","D♯","E","F","F♯","G","G♯","A","A♯","B"};
    private static final String[] JAPANESE={"lowlow","low","mid1","mid2","hi","hihi","hihihi","hihihihi"};
    private static final Pattern ISO=Pattern.compile("([A-G])([#B]?)(-?\\d{1,2})");

    static int note(String input) {
        String normalized=input.trim().replace('♯','#').replace('♭','b');
        for(int i=0;i<128;i++) if(japanese(i).equalsIgnoreCase(normalized.replace("#","♯")))return i;
        var m=ISO.matcher(normalized.toUpperCase(Locale.ROOT));
        if(!m.matches())throw new IllegalArgumentException("音名は C4 または mid2C の形式で入力してください。");
        int pitch="C D EF G A B".indexOf(m.group(1));
        int note=(Integer.parseInt(m.group(3))+1)*12+pitch+(m.group(2).equals("#")?1:m.group(2).equals("B")?-1:0);
        if(note<0||note>127)throw new IllegalArgumentException("MIDIの音域外です。");
        return note;
    }
    static String iso(int midi) { return inRange(midi)?NAMES[midi%12]+(midi/12-1):"範囲外"; }
    static String japanese(int midi) {
        if(!inRange(midi))return "範囲外";
        int octave=(midi-21)/12;
        return midi>=21&&octave<JAPANESE.length?JAPANESE[octave]+NAMES[midi%12]:iso(midi);
    }
    static boolean inRange(int value){return 0<=value&&value<=127;}
    static String label(int midi){return iso(midi)+" / "+japanese(midi);}
    record ViewData(JSONObject range,int shift,String original) {
        int pitch(String field){return range.optInt(field,-1000)+shift;}
        String span(int key){return iso(pitch("low")+key)+"〜"+iso(pitch("high")+key);}
    }
    record Recommendation(int key,double score,String label){}
    static List<Recommendation> recommend(ViewData data, JSONObject voice,int octave) {
        if(data==null || voice==null)return List.of();
        List<Recommendation> scores=new ArrayList<>();
        for(int key=-12;key<=12;key++){
            int delta=key+octave;
            int low=data.pitch("low")+delta,high=data.pitch("high")+delta;
            int floor=voice.optInt("low"),easy=voice.optInt("stable"),top=voice.optInt("high");
            int lower=Math.max(0,floor-low), upper=Math.max(0,high-easy), outside=Math.max(0, high-top);
            int mainLow=data.range.optInt("mainLow",data.range.optInt("low"))+data.shift+delta;
            int mainHigh=data.range.optInt("mainHigh",data.range.optInt("high"))+data.shift+delta;
            double score=lower*8+upper*3+outside*10+Math.abs(key)*.18
                    +Math.max(0,voice.optInt("mainLow")-mainLow)*1.2+Math.max(0,mainHigh-voice.optInt("mainHigh"))*1.6;
            JSONArray histogram=data.range.optJSONArray("histogramMs");
            if(histogram!=null)for(int i=0;i<128;i++)if(i+data.shift+delta>easy)score+=histogram.optInt(i)*.0015;
            String label=outside>0||lower>2?"登録音域外":lower>0?"低音がやや厳しい":upper>0?"高音がやや厳しい":
                    low-floor>=2&&easy-high>=2?"余裕を持って歌える":"歌いやすい";
            scores.add(new Recommendation(key,score,label));
        }
        scores.sort(Comparator.comparingDouble(Recommendation::score));
        return scores.subList(0,3);
    }
    static void validate(JSONObject data) throws Exception {
        if(data.getInt("schema")!=1)throw new IOException("未対応の音域JSONです。");
        int low=data.getInt("low"), high=data.getInt("high");
        if(!inRange(low)||!inRange(high)||low>high)throw new IOException("最低音と最高音を確認してください。");
        int a=data.optInt("mainLow",low), b=data.optInt("mainHigh",high);
        if(a<low||b>high||a>b)throw new IOException("主要音域を確認してください。");
        for(String field:List.of("chestHigh","falsettoHigh"))
            if(!data.isNull(field) && (data.getInt(field)<low||data.getInt(field)>high))
                throw new IOException("地声・裏声の最高音は音域内で指定してください。");
    }
    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS song_range (uri TEXT PRIMARY KEY, audio_hash TEXT NOT NULL, data TEXT NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS song_range_hash ON song_range(audio_hash)");
        db.execSQL("CREATE TABLE IF NOT EXISTS pitch_lineage (child TEXT PRIMARY KEY, child_id TEXT NOT NULL, parent TEXT NOT NULL, parent_id TEXT NOT NULL, semitones INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS range_catalog (audio_hash TEXT PRIMARY KEY, data TEXT NOT NULL)");
    }
    static final class Store {
        final SQLiteDatabase db;
        Store(Context context){this(new DownloadStore(context).database());}
        Store(SQLiteDatabase db){this.db=db;}
        record Origin(String uri,int shift) {}
        Origin origin(String uri){
            int shift=0;
            for(int i=0;i<64;i++) {
                try(Cursor c=db.rawQuery("SELECT parent,semitones FROM pitch_lineage WHERE child=?",new String[]{uri})){
                    if(!c.moveToFirst())return new Origin(uri,shift);
                    uri=c.getString(0);shift+=c.getInt(1);
                }
            }
            throw new IllegalStateException("原曲との関連付けを読み込めません。");
        }
        ViewData get(String uri){
            var original=origin(uri);
            JSONObject data=read("SELECT data FROM song_range WHERE uri=?",original.uri());
            return data==null?null:new ViewData(data,original.shift(),original.uri());
        }
        JSONObject shared(String hash){return read("SELECT data FROM range_catalog WHERE audio_hash=?",hash);}
        JSONObject byHash(String hash){return read("SELECT data FROM song_range WHERE audio_hash=? ORDER BY uri LIMIT 1",hash);}
        private JSONObject read(String query,String key){
            try(Cursor c=db.rawQuery(query,new String[]{key})){
                if(c.moveToFirst())return new JSONObject(c.getString(0));
            } catch(org.json.JSONException ignored) { }
            return null;
        }
        void save(String uri,JSONObject data,boolean catalog) throws Exception{
            validate(data);
            ContentValues values=new ContentValues();
            values.put("data",data.toString());
            String hash=data.optString("audioHash","");
            if(!hash.isEmpty()&&!hash.matches("[a-f0-9]{64}"))throw new IOException("SHA-256の形式が正しくありません。");
            if(catalog&&hash.isEmpty())throw new IOException("共通データベースへの登録には音源のSHA-256が必要です。");
            values.put("audio_hash",hash);
            if(!catalog)values.put("uri",uri);
            db.insertWithOnConflict(catalog?"range_catalog":"song_range",null,values,SQLiteDatabase.CONFLICT_REPLACE);
        }
        void link(DownloadStore.Entry original,DownloadStore.Entry derived){
            ContentValues v=new ContentValues();
            v.put("child",derived.contentUri());v.put("child_id",derived.id());v.put("parent",derived.url());
            v.put("parent_id",original==null?"":original.id());v.put("semitones",derived.semitones());
            db.insertWithOnConflict("pitch_lineage",null,v,SQLiteDatabase.CONFLICT_REPLACE);
        }
    }
    static JSONObject analyze(Context context,DownloadStore.Entry job,File work,BooleanSupplier active,
                              PitchEngine.Progress progress) throws Exception {
        if(!work.isDirectory()&&!work.mkdirs())throw new IOException("作業フォルダーを作成できません。");
        File input=new File(work,"range.input"),pcm=new File(work,"range.pcm");
        progress.update(0,"キャッシュを確認中");
        String hash;
        try(InputStream stream=context.getContentResolver().openInputStream(Uri.parse(job.url()));
            OutputStream output=job.outputFormat().equals("lookup")?null:Files.newOutputStream(input.toPath())){
            if(stream==null)throw new IOException("音源を開けません。");
            hash=hash(stream,output,active);
        }
        Store store=new Store(context);
        boolean isolated=job.formatId().equals("vocal");
        JSONObject cached=store.byHash(hash);
        if(!job.preserveFormants() && cached!=null && (isolated || !cached.optString("source").equals("local-vocal")))return cached;
        JSONObject shared=store.shared(hash);
        if(!job.preserveFormants() && shared!=null)return shared;
        if(job.outputFormat().equals("lookup"))throw new IOException("一致する音域データがありません。音源からの解析か手動入力を選べます。");
        var power=context.getSystemService(android.os.PowerManager.class);
        if(power.getCurrentThermalStatus()>=android.os.PowerManager.THERMAL_STATUS_SEVERE)throw new IOException("端末の温度が下がってから再試行してください。");
        progress.update(0,"音声を読み込み中");
        PitchEngine.execute(context,"libffmpeg.so",List.of("-nostdin","-v","error","-protocol_whitelist","file,pipe",
                "-threads","1","-i",input.getAbsolutePath(),"-map","0:a:0","-vn","-t","1801","-ar","8000","-ac","2",
                "-f","s16le",pcm.getAbsolutePath()),job.id(),new File(work,"decode.log"),active,null);
        if(pcm.length()>1800L*32000)throw new IOException("30分以下の音源を選んでください。");
        System.loadLibrary("tonekeep_lyrics");
        double frames=Math.max(1,pcm.length()/800.0);
        int[] values=measure(pcm.getAbsolutePath(),isolated,frame->{
            if((frame-1)%80==0)progress.update(Math.min(99,(int)(frame*100/frames)),"安定した音程を集計中");
            return active.getAsBoolean()&&power.getCurrentThermalStatus()<android.os.PowerManager.THERMAL_STATUS_SEVERE;
        });
        JSONArray histogram=new JSONArray();
        for(int i=5;i<values.length;i++)histogram.put(values[i]);
        return new JSONObject().put("schema",1).put("low",values[0]).put("high",values[1]).put("mainLow",values[2])
                .put("mainHigh",values[3]).put("confidence",values[4]/1000.0).put("source",isolated?"local-vocal":"local-mix")
                .put("algorithm","tk-periodicity-1").put("audioHash",hash).put("histogramMs",histogram)
                .put("analyzedAt",System.currentTimeMillis()/1000);
    }
    static String hash(InputStream stream,OutputStream copy,BooleanSupplier active) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        byte[] buffer=new byte[65536];
        for(int n;(n=stream.read(buffer))!=-1;){
            if(!active.getAsBoolean())throw new IOException("中止しました。");
            digest.update(buffer,0,n);
            if(copy!=null)copy.write(buffer,0,n);
        }
        StringBuilder hex=new StringBuilder(64);
        for(byte b:digest.digest())hex.append(String.format(Locale.ROOT,"%02x",b&255));
        return hex.toString();
    }
    private static native int[] measure(String file,boolean isolated,IntPredicate progress);
    private SongRange(){}
}
