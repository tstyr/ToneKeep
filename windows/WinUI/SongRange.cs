// SPDX-License-Identifier: GPL-3.0-or-later
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Shapes;
using Windows.Storage.Pickers;

namespace ToneKeep;

internal static class NoteNames
{
    static readonly string[] Names=["C","C♯","D","D♯","E","F","F♯","G","G♯","A","A♯","B"];
    static readonly string[] Registers=["lowlow","low","mid1","mid2","hi","hihi","hihihi","hihihihi"];
    internal static string Iso(int note)=>note is >=0 and <=127 ? Names[note%12]+(note/12-1) : "範囲外";
    internal static string Japanese(int note)=>note is >=21 and <=116 ? Registers[(note-21)/12]+Names[note%12] : Iso(note);
    internal static string Both(int note)=>Iso(note)+" / "+Japanese(note);
    internal static int Parse(string text)
    {
        text=text.Trim().Replace('♯','#').Replace('♭','b');
        for(int i=21;i<=116;i++)
            if(Japanese(i).Replace('♯','#').Equals(text,StringComparison.OrdinalIgnoreCase))return i;
        var match=Regex.Match(text,@"^([A-G])([#B]?)(-?\d{1,2})$",RegexOptions.IgnoreCase|RegexOptions.CultureInvariant);
        if(!match.Success)throw new ArgumentException("音名は C4 または mid2C の形式で入力してください。");
        int note=(int.Parse(match.Groups[3].Value)+1)*12+"C D EF G A B".IndexOf(char.ToUpperInvariant(match.Groups[1].Value[0]));
        note+=match.Groups[2].Value.ToUpperInvariant() switch {"#"=>1,"B"=>-1,_=>0};
        return note is >=0 and <=127 ? note : throw new ArgumentException("MIDIの音域外です。");
    }
}
internal record RangeResult(JsonElement Range,int Shift,long Original)
{
    public int? Note(string name)=>Range.TryGetProperty(name,out var value)&&value.TryGetInt32(out int note)?note+Shift:null;
    public int Low=>Note("low")!.Value;
    public int High=>Note("high")!.Value;
    public string Source=>Range.TryGetProperty("source",out var value)&&value.ValueKind==JsonValueKind.String
        ? value.GetString()??"JSON" : "JSON";
    public string Span(int delta=0)=>NoteNames.Iso(Low+delta)+"〜"+NoteNames.Iso(High+delta);
    public string Describe()
    {
        var source=Source switch {"local-mix"=>"伴奏入り音源からの推定","local-vocal"=>"ボーカル音源からの推定","manual"=>"手動入力",_=>Source};
        string Label(string key)=>Note(key) is int n?NoteNames.Both(n):"未判定";
        var confidence=Range.TryGetProperty("confidence",out var score)&&score.TryGetDouble(out double p)?$" · 音程の安定度 {p:P0}":"";
        return $"最低音 {Label("low")}　最高音 {Label("high")}\n幅 {High-Low} 半音"
               +(Note("mainLow")!=null?$"\n主要音域 {Label("mainLow")}〜{Label("mainHigh")}":"")
               +$"\n地声最高音 {Label("chestHigh")}　裏声最高音 {Label("falsettoHigh")}\n{source}{confidence}";
    }
}
internal record VoiceRange(int Low,int Stable,int High,int MainLow,int MainHigh)
{
    internal (int Key,string Label)[] Recommendations(RangeResult range,int octave)
    {
        var histogram=range.Range.TryGetProperty("histogramMs",out var h)&&h.ValueKind==JsonValueKind.Array
            ? h.EnumerateArray().Select(x=>x.TryGetInt32(out int ms)?Math.Max(0,ms):0).Take(128).ToArray() : [];
        return Enumerable.Range(-12,25).Select(key=>{
            int shift=key+octave;
            int low=range.Low+shift, high=range.High+shift;
            int lower=Math.Max(0,Low-low), upper=Math.Max(0,high-Stable), beyond=Math.Max(0,high-High);
            int mainLow=(range.Note("mainLow")??range.Low)+shift,mainHigh=(range.Note("mainHigh")??range.High)+shift;
            double score=lower*8+upper*3+beyond*10+Math.Abs(key)*.18+
                Math.Max(0,MainLow-mainLow)*1.2+Math.Max(0,mainHigh-MainHigh)*1.6;
            for(int i=0;i<histogram.Length;i++)
                if(i+range.Shift+shift>Stable)score+=histogram[i]*.0015;
            string label=beyond>0||lower>2?"登録音域外":lower>0?"低音がやや厳しい":upper>0?"高音がやや厳しい":
                low-Low>=2&&Stable-high>=2?"余裕を持って歌える":"歌いやすい";
            return (key,score,label);
        }).OrderBy(item=>item.score).Take(3).Select(item=>(item.key,item.label)).ToArray();
    }
}

public sealed partial class MainWindow
{
    bool showRanges;
    int singingOctave;
    Track? comparedTrack;
    RangeResult? comparedRange;
    TextBlock? rangeComparison;
    Canvas? rangeCanvas;

    RangeResult? ReadRange(Track track)=>track.Id>0?engine.Get<RangeResult?>("range",new{id=track.Id}):null;
    void RangeJob(Track track,bool lookup,bool force,bool isolated)
    {
        int count=engine.Get<int>("rangeEnqueue",new{ids=new[]{track.Id},lookup,force,isolated});
        Message(count==0?"保存済みの音域を使用しています。":"処理一覧に追加しました。");
        Tick();
    }
    FrameworkElement PitchRangePanel(Track track)
    {
        comparedTrack=track;
        comparedRange=ReadRange(track);
        var root=Stack(5);
        var options=Inline(8);
        var octavePicker=new ComboBox{ItemsSource=new[]{"オク下","原オクターブ","オク上"},SelectedIndex=singingOctave/12+1};
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(octavePicker,"歌唱音域表示のオクターブ");
        octavePicker.SelectionChanged+=(_,_)=>{singingOctave=(octavePicker.SelectedIndex-1)*12;PaintRange();};
        if(track.Id>0)
        {
            options.Children.Add(ButtonFor("音域情報",()=>GuardAsync(()=>OpenRange(track))));
            options.Children.Add(octavePicker);
        }
        else
        {
            options.Children.Add(ButtonFor("ライブラリに登録",()=>Import([track.Path])));
        }
        rangeComparison=Quiet("");
        rangeComparison.TextWrapping=TextWrapping.Wrap;
        rangeComparison.VerticalAlignment=VerticalAlignment.Center;
        var header=WithActions(rangeComparison,options);
        header.SizeChanged+=(_,e)=>{
            if(e.NewSize.Width<480)
            {
                header.ColumnDefinitions[0].Width=Star;
                header.ColumnDefinitions[1].Width=new GridLength(0);
                if(header.RowDefinitions.Count==0){header.RowDefinitions.Add(new RowDefinition{Height=Auto});header.RowDefinitions.Add(new RowDefinition{Height=Auto});}
                Grid.SetColumn(options,0);Grid.SetRow(options,1);
            }
            else
            {
                Grid.SetColumn(options,1);Grid.SetRow(options,0);
                header.ColumnDefinitions[1].Width=Auto;
            }
        };
        root.Children.Add(header);
        rangeCanvas=new Canvas{Height=28};
        rangeCanvas.SizeChanged+=(_,_)=>PaintRange();
        root.Children.Add(rangeCanvas);
        PaintRange();
        return root;
    }
    void PaintRange()
    {
        if(page!="Pitch"||rangeComparison==null||rangeCanvas==null)return;
        var canvas=rangeCanvas;
        canvas.Children.Clear();
        var r=comparedRange;
        canvas.Visibility=r==null?Visibility.Collapsed:Visibility.Visible;
        if(r==null){rangeComparison.Text="音域未取得";return;}
        int shift=semitones+singingOctave;
        rangeComparison.Text=$"原音 {r.Span()}　変更後の歌唱 {r.Span(shift)}"+(r.Source.StartsWith("local-")?"（推定）":"");
        int left=Math.Min(r.Low,r.Low+shift)-2,right=Math.Max(r.High,r.High+shift)+2;
        if(canvas.ActualWidth<=10)return;
        double scale=(canvas.ActualWidth-10)/(right-left);
        void Bar(double y,int delta,string color)
        {
            var line=new Rectangle{Width=Math.Max(3,(r.High-r.Low)*scale),Height=4,RadiusX=2,RadiusY=2,Fill=Brush(color)};
            Canvas.SetLeft(line,5+(r.Low+delta-left)*scale);
            Canvas.SetTop(line,y);
            canvas.Children.Add(line);
        }
        Bar(6,0,"Quiet");Bar(19,shift,"Accent");
    }
    async Task OpenRange(Track track)
    {
        var range=ReadRange(track);
        var menu=Stack(6);
        var info=Text(range?.Describe()??"音域情報がありません");
        info.TextWrapping=TextWrapping.Wrap;
        menu.Children.Add(info);
        int action=0;
        void Add(string label,int code)=>menu.Children.Add(ButtonFor(label,()=>{action=code;dialog?.Hide();}));
        Add("音域データを照合",1);
        Add(range==null?"音源から解析":"再解析",2);
        Add("音域情報を編集",3);
        Add("自分に合うキーを確認",4);
        if(range!=null)Add("音域JSONを書き出す",5);
        Add("共通音域JSONを読み込む",6);
        await Dialog("音域情報",menu,null);
        switch(action)
        {
            case 1: RangeJob(track,true,false,false);break;
            case 2:
                var isolated=new CheckBox{Content="ボーカルのみの音源"};
                var form=Stack();
                form.Children.Add(isolated);
                form.Children.Add(Quiet("伴奏入り音源の結果には楽器の音程が含まれる場合があります。"));
                if(await Dialog("音源から解析",form,"解析")==ContentDialogResult.Primary)
                    RangeJob(track,false,range!=null,isolated.IsChecked==true);
                break;
            case 3: await EditRange(track,range);break;
            case 4: await ShowRecommendations(track,range);break;
            case 5: if(range!=null)await ExportRange(track,range);break;
            case 6: await ImportRanges();break;
        }
    }
    static TextBox NoteField(string label,int? value)=>new(){Header=label,PlaceholderText="C4 / mid2C",Text=value is int v?NoteNames.Iso(v):"",MaxLength=16};
    async Task EditRange(Track track,RangeResult? range)
    {
        string[] fields=["low","high","mainLow","mainHigh","chestHigh","falsettoHigh"];
        string[] labels=["最低音","最高音","主要音域の下端","主要音域の上端","地声最高音","裏声最高音"];
        var form=Stack(6);
        var inputs=fields.Select((field,i)=>NoteField(labels[i],range?.Note(field))).ToArray();
        foreach(var input in inputs)form.Children.Add(input);
        if(await Dialog("音域情報を編集",Scroller(form), "保存")!=ContentDialogResult.Primary)return;
        var data=new Dictionary<string,object>{{"schema",1},{"source","manual"},{"algorithm","manual"},{"userEdited",true},{"analyzedAt",DateTimeOffset.UtcNow.ToUnixTimeSeconds()}};
        for(int i=0;i<fields.Length;i++)if(i<2||inputs[i].Text.Trim().Length>0)data[fields[i]]=NoteNames.Parse(inputs[i].Text);
        if(data.ContainsKey("mainLow")!=data.ContainsKey("mainHigh"))throw new ArgumentException("主要音域は上下とも入力してください。");
        if(!engine.Get<bool>("rangeSave",new{id=track.Id,range=data}))throw new InvalidOperationException("音域を保存できませんでした。");
        Render(false);
    }
    VoiceRange? ReadVoice()
    {
        var saved=engine.Get<string>("settingValue",new{key="my-range"});
        return saved.Length>0?JsonSerializer.Deserialize<VoiceRange>(saved):null;
    }
    async Task EditVoice()
    {
        var current=ReadVoice();
        var form=Stack(6);
        var inputs=new[]{NoteField("最低音",current?.Low),NoteField("安定して歌える最高音",current?.Stable),
            NoteField("発声可能な最高音",current?.High),NoteField("得意な音域の下端",current?.MainLow),NoteField("得意な音域の上端",current?.MainHigh)};
        foreach(var input in inputs)form.Children.Add(input);
        if(await Dialog("マイ音域",Scroller(form),"保存")!=ContentDialogResult.Primary)return;
        var n=inputs.Select(x=>NoteNames.Parse(x.Text)).ToArray();
        if(n[0]>n[3]||n[3]>n[4]||n[4]>n[1]||n[1]>n[2])
            throw new ArgumentException("最低音・得意な音域・安定最高音・発声可能音の順で入力してください。");
        engine.Do("setting",new{key="my-range",value=JsonSerializer.Serialize(new VoiceRange(n[0],n[1],n[2],n[3],n[4]))});
    }
    async Task ShowRecommendations(Track track,RangeResult? range)
    {
        var voice=ReadVoice();
        if(range==null||voice==null){
            await Dialog("おすすめのキー",Text("楽曲の音域とマイ音域を登録してください。"),null);
            return;
        }
        var buttons=Stack(6);
        int? key=null;
        foreach(var result in voice.Recommendations(range,singingOctave))
            buttons.Children.Add(ButtonFor($"{result.Key:+0;-0;0}  ·  {result.Label}",()=>{key=result.Key;dialog?.Hide();}));
        await Dialog("おすすめのキー",buttons,null);
        if(key==null)return;
        if(page!="Pitch"||wave?.Track.Id!=track.Id){Navigate("Pitch");await LoadWave(track.Path,track.Id);}
        if(wave?.Track.Id==track.Id)SetKey(key.Value);
    }
    async Task ImportRanges()
    {
        if(await Picker(".json").PickSingleFileAsync() is not {} file)return;
        await Task.Run(()=>engine.Do("rangeImport",new{path=file.Path}));
        Message("共通音域データを登録しました。");
    }
    async Task ExportRange(Track track,RangeResult range)
    {
        var picker=new FileSavePicker{SuggestedFileName="tonekeep-range"};
        picker.FileTypeChoices.Add("JSON",new[]{".json"});
        WinRT.Interop.InitializeWithWindow.Initialize(picker,hwnd);
        if(await picker.PickSaveFileAsync() is not {} file)return;
        var copy=JsonNode.Parse(range.Range.GetRawText())!.AsObject();
        if(range.Shift!=0)
        {
            foreach(var key in new[]{"low","high","mainLow","mainHigh","chestHigh","falsettoHigh"})
                if(range.Note(key) is int note)copy[key]=note;
            copy.Remove("audioHash");
            copy.Remove("histogramMs");
        }
        if(copy["audioHash"]?.GetValue<string>() is not {Length:64})
        {
            var hash=await Task.Run(()=>
            {
                using var stream=File.OpenRead(track.Path);
                return Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(stream)).ToLowerInvariant();
            });
            copy["audioHash"]=hash;
        }
        await Windows.Storage.FileIO.WriteTextAsync(file,copy.ToJsonString());
    }
}
