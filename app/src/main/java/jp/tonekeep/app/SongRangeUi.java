package jp.tonekeep.app;

import static jp.tonekeep.app.ToneTheme.*;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.view.View;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class SongRangeUi {
    static final int IMPORT=1141,EXPORT=1142;
    private final MainActivity activity;
    private final DownloadStore jobs;
    final SongRange.Store store;
    private SongRange.ViewData export;
    private String exportUri;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private String uri="";
    private SongRange.ViewData data;
    private int key,octave;
    private TextView comparison;
    private RangeBar bar;

    SongRangeUi(MainActivity activity,DownloadStore jobs){
        this.activity=activity;this.jobs=jobs;store=new SongRange.Store(jobs.database());
    }
    private int dp(int value){return Math.round(activity.getResources().getDisplayMetrics().density*value);}
    private LinearLayout column(){LinearLayout view=new LinearLayout(activity);view.setOrientation(LinearLayout.VERTICAL);view.setPadding(dp(18),dp(8),dp(18),dp(10));return view;}
    private TextView label(String value){TextView text=new TextView(activity);text.setText(value);text.setTextColor(TEXT);text.setTextSize(14);return text;}
    private Button action(String title,Runnable run){
        Button button=new Button(activity);button.setText(title);button.setAllCaps(false);
        button.setOnClickListener(v->safe(()->run.run()));return button;
    }
    private interface Operation {void run() throws Exception;}
    private void safe(Operation run){try{run.run();}catch(Exception error){activity.runOnUiThread(()->Toast.makeText(activity,error.getMessage(),Toast.LENGTH_LONG).show());}}
    private JSONObject voice(){
        try{return new JSONObject(jobs.prefs.getString("my_range",""));}catch(Exception ignored){return null;}
    }
    private String noteLine(SongRange.ViewData range,String name,String key) {
        return range.range().isNull(key) ? name+" 未判定" : name+" "+SongRange.label(range.pitch(key));
    }
    private String description(SongRange.ViewData range){
        if(range==null)return "音域情報がありません";
        JSONObject document=range.range();
        String source=switch(document.optString("source")){
            case "manual"->"手動入力";
            case "local-vocal"->"ボーカル音源から推定";
            case "local-mix"->"伴奏を含む音源から推定";
            default->document.optString("source","JSONデータ");
        };
        return "最低音 "+SongRange.label(range.pitch("low"))+"　最高音 "+SongRange.label(range.pitch("high"))
                +"\n幅 "+(range.pitch("high")-range.pitch("low"))+" 半音"
                +(document.has("mainLow")?"\n主要音域 "+SongRange.label(range.pitch("mainLow"))+"〜"+SongRange.label(range.pitch("mainHigh")):"")
                +"\n"+noteLine(range,"地声最高音","chestHigh")+"　"+noteLine(range,"裏声最高音","falsettoHigh")
                +"\n"+source+(document.has("confidence")?" · 音程の安定度 "+Math.round(document.optDouble("confidence")*100)+"%":"");
    }
    void open(String source,String title,java.util.function.IntConsumer choose) {
        var range=store.get(source);
        LinearLayout controls=column();
        controls.addView(label(description(range)));
        controls.addView(action("音域データを照合",()->queue(source,title,false,false,true)));
        controls.addView(action(range==null?"音源から解析":"再解析",()->new AlertDialog.Builder(activity).setTitle("解析する音源")
                .setItems(new String[]{"伴奏入り（参考値）","ボーカルのみ"},(d,i)->safe(()->queue(source,title,i==1,range!=null,false)))
                .setNegativeButton("キャンセル",null).show()));
        controls.addView(action("音域情報を編集",()->edit(source)));
        controls.addView(action("自分に合うキー",()->recommendations(source,choose)));
        if(range!=null)controls.addView(action("音域JSONを書き出す",()->{
            export=range;
            exportUri=source;
            activity.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json")
                    .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,"tonekeep-range.json"),EXPORT);
        }));
        controls.addView(action("共通音域JSONを読み込む",this::importCatalog));
        ScrollView scroll=new ScrollView(activity);scroll.addView(controls);
        new AlertDialog.Builder(activity).setTitle("音域情報").setView(scroll).setPositiveButton("閉じる",null).show();
    }
    private void queue(String uri,String title,boolean isolated,boolean force,boolean lookup){
        jobs.enqueueRange(uri,title,isolated,force,lookup);
        DownloadService.start(activity);
        activity.rangeChanged();
    }
    void batch(){
        for(var item:jobs.all())if(!item.rangeJob()&&item.status().equals("complete")&&!item.contentUri().isBlank()&&store.get(item.contentUri())==null)
            jobs.enqueueRange(item.contentUri(),item.title(),false,false,true);
        if(jobs.active())DownloadService.start(activity);
        activity.rangeChanged();
    }
    private EditText input(LinearLayout form,String label,int value) {
        form.addView(label(label));
        EditText edit=new EditText(activity);edit.setSingleLine(true);edit.setHint("C4 / mid2C");
        if(SongRange.inRange(value))edit.setText(SongRange.iso(value));form.addView(edit);return edit;
    }
    void profile(){
        JSONObject current=voice();
        LinearLayout form=column();
        String[] keys={"low","stable","high","mainLow","mainHigh"};
        String[] names={"最低音","安定して歌える最高音","発声可能な最高音","得意な音域の下端","得意な音域の上端"};
        EditText[] edits=new EditText[keys.length];
        for(int i=0;i<keys.length;i++)edits[i]=input(form,names[i],current==null?-1:current.optInt(keys[i],-1));
        editor("マイ音域",form,()->{
            JSONObject data=new JSONObject();
            for(int i=0;i<keys.length;i++)data.put(keys[i],SongRange.note(edits[i].getText().toString()));
            if(data.getInt("low")>data.getInt("mainLow")||data.getInt("mainLow")>data.getInt("mainHigh")
                    ||data.getInt("mainHigh")>data.getInt("stable")||data.getInt("stable")>data.getInt("high"))
                throw new IOException("最低音・得意な音域・安定最高音・発声可能音の順で入力してください。");
            jobs.prefs.edit().putString("my_range",data.toString()).apply();
        });
    }
    private void edit(String uri){
        var range=store.get(uri);
        LinearLayout form=column();
        String[] keys={"low","high","mainLow","mainHigh","chestHigh","falsettoHigh"};
        String[] names={"最低音","最高音","主要音域の下端","主要音域の上端","地声最高音","裏声最高音"};
        EditText[] edits=new EditText[keys.length];
        for(int i=0;i<keys.length;i++)edits[i]=input(form,names[i],range==null?-1:range.pitch(keys[i]));
        editor("音域情報を編集",form,()->{
            var origin=store.origin(uri);
            JSONObject document=new JSONObject().put("schema",1).put("source","manual")
                    .put("algorithm","manual").put("userEdited",true).put("analyzedAt",System.currentTimeMillis()/1000);
            for(int i=0;i<keys.length;i++){
                String value=edits[i].getText().toString().trim();
                if(i<2||!value.isEmpty())document.put(keys[i],SongRange.note(value)-origin.shift());
            }
            if(document.has("mainLow")!=document.has("mainHigh"))throw new IOException("主要音域は上下とも入力してください。");
            store.save(origin.uri(),document,false);
            activity.rangeChanged();
        });
    }
    private void editor(String title,LinearLayout form,Operation save){
        ScrollView scroll=new ScrollView(activity);scroll.addView(form);
        AlertDialog dialog=new AlertDialog.Builder(activity).setTitle(title).setView(scroll)
                .setPositiveButton("保存",null).setNegativeButton("キャンセル",null).create();
        dialog.setOnShowListener(d->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->safe(()->{save.run();dialog.dismiss();})));
        dialog.show();
    }
    void recommendations(String uri,java.util.function.IntConsumer choose){
        var results=SongRange.recommend(store.get(uri),voice(),octave);
        if(results.isEmpty()){new AlertDialog.Builder(activity).setMessage("楽曲の音域とマイ音域を登録してください。")
                .setPositiveButton("マイ音域",(d,w)->profile()).setNegativeButton("閉じる",null).show();return;}
        String[] options=results.stream().map(r->String.format(java.util.Locale.ROOT,"%+d  ·  %s",r.key(),r.label())).toArray(String[]::new);
        new AlertDialog.Builder(activity).setTitle("おすすめのキー").setItems(options,(d,i)->choose.accept(results.get(i).key()))
                .setNegativeButton("閉じる",null).show();
    }
    View studio(String source,String title) {
        uri=source;data=store.get(source);
        LinearLayout section=column();
        comparison=label("");
        section.addView(comparison);
        bar=new RangeBar(activity);bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        section.addView(bar,new LinearLayout.LayoutParams(-1,dp(31)));
        LinearLayout controls=new LinearLayout(activity);
        controls.addView(action("音域情報",()->open(source,title,activity::setRangeKey)));
        Spinner octavePicker=new Spinner(activity);
        octavePicker.setAdapter(new ArrayAdapter<>(activity,android.R.layout.simple_spinner_dropdown_item,new String[]{"オク下","原オクターブ","オク上"}));
        octavePicker.setSelection(octave/12+1);
        octavePicker.setContentDescription("歌唱音域表示のオクターブ");
        octavePicker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            public void onNothingSelected(AdapterView<?> p){}
            public void onItemSelected(AdapterView<?> p,View v,int index,long id){octave=(index-1)*12;update(key);}
        });
        controls.addView(octavePicker,new LinearLayout.LayoutParams(0,dp(48),1));
        section.addView(controls);
        return section;
    }
    void refresh(){if(comparison!=null){data=store.get(uri);update(key);}}
    void update(int semitones){
        key=semitones;
        if(comparison==null)return;
        comparison.setText(data==null?"音域未取得":"原音 "+data.span(0)+"\n変更後の歌唱 "+data.span(key+octave)
                +(data.range().optString("source").startsWith("local-")?"（推定）":""));
        bar.setVisibility(data==null?View.GONE:View.VISIBLE);bar.invalidate();
    }
    private final class RangeBar extends View{
        RangeBar(Context context){super(context);}
        @Override protected void onDraw(Canvas canvas){
            if(data==null)return;
            int low=data.pitch("low"),high=data.pitch("high"),delta=key+octave;
            int left=Math.min(low,low+delta)-2,right=Math.max(high,high+delta)+2;
            float scale=(getWidth()-dp(12))/(float)(right-left);
            paint.setStrokeWidth(dp(4));paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(MUTED);
            canvas.drawLine(dp(6)+(low-left)*scale,dp(9),dp(6)+(high-left)*scale,dp(9),paint);
            paint.setColor(ACCENT);
            canvas.drawLine(dp(6)+(low+delta-left)*scale,dp(22),dp(6)+(high+delta-left)*scale,dp(22),paint);
        }
    }
    void importCatalog(){
        activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json")
                .addCategory(Intent.CATEGORY_OPENABLE),IMPORT);
    }
    void file(int request,Uri file){
        activity.rangeFiles.execute(()->safe(()->{
            if(request==EXPORT && export!=null){
                JSONObject document=new JSONObject(export.range().toString());
                if(export.shift()!=0){
                    for(String k:new String[]{"low","high","mainLow","mainHigh","chestHigh","falsettoHigh"})
                        if(!document.isNull(k))document.put(k,export.pitch(k));
                    document.remove("histogramMs");document.remove("audioHash");
                }
                if(!document.optString("audioHash").matches("[a-f0-9]{64}")){
                    try(var in=activity.getContentResolver().openInputStream(Uri.parse(exportUri))){
                        if(in==null)throw new IOException("音源を開けません。");
                        document.put("audioHash",SongRange.hash(in,null,()->!Thread.currentThread().isInterrupted()));
                    }
                }
                try(var out=activity.getContentResolver().openOutputStream(file,"wt")){
                    if(out==null)throw new IOException("保存先を開けません。");
                    out.write(document.toString(2).getBytes(StandardCharsets.UTF_8));
                }
            }else if(request==IMPORT){
                try(var in=activity.getContentResolver().openInputStream(file)){
                    if(in==null)throw new IOException("ファイルを開けません。");
                    var buffer=new java.io.ByteArrayOutputStream();
                    byte[] chunk=new byte[8192];
                    for(int n;(n=in.read(chunk))!=-1;){
                        if(buffer.size()+n>1024*1024)throw new IOException("音域データは1MBまでです。");
                        buffer.write(chunk,0,n);
                    }
                    byte[] bytes=buffer.toByteArray();
                    if(bytes.length>1024*1024)throw new IOException("音域データは1MBまでです。");
                    String json=new String(bytes,StandardCharsets.UTF_8).trim();
                    JSONArray rows=json.startsWith("[")?new JSONArray(json):new JSONArray().put(new JSONObject(json));
                    store.db.beginTransaction();
                    try{
                        for(int i=0;i<rows.length();i++)store.save("",rows.getJSONObject(i),true);
                        store.db.setTransactionSuccessful();
                    } finally {store.db.endTransaction();}
                }
            }
            activity.runOnUiThread(()->Toast.makeText(activity,"音域データを保存しました",Toast.LENGTH_SHORT).show());
        }));
    }
}
