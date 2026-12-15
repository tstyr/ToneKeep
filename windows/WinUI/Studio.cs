// SPDX-License-Identifier: GPL-3.0-or-later
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using Windows.Foundation;

namespace ToneKeep;

public sealed partial class MainWindow
{
    WaveData? wave;
    PreviewData? preview;
    CancellationTokenSource? waveRequest, previewRequest;
    Canvas? waveform;
    PathGeometry? waveShape;
    RectangleGeometry? playedClip;
    Rectangle? waveHead, previewRange;
    TextBlock? keyText, waveTime;
    Slider? wavePosition;
    Button? compare;
    bool formants=true, pitchBusy, processed, pitchAudition;
    double rangeStart, zoom=1, viewStart;
    int semitones, outputFormat;
    readonly string[] formats=["FLAC · 24 bit","WAV · 24 bit","MP3 · 320 kbps","AAC · 256 kbps","Opus · 192 kbps","Vorbis · 品質 8"];
    readonly string[] extensions=["flac","wav","mp3","m4a","opus","ogg"];

    void CancelPitch()
    {
        waveRequest?.Cancel();previewRequest?.Cancel();
        pitchAudition=false;
    }
    async Task ChoosePitch()
    {
        if(await Picker(".wav",".flac",".mp3",".m4a",".aac",".opus",".ogg",".aiff",".webm",".mp4").PickSingleFileAsync() is {} file)
            await LoadWave(file.Path);
    }
    async Task LoadWave(string path,long id=0)
    {
        CancelPitch();
        if(playback?.Studio==true)Command("studioEnd");
        using var request=new CancellationTokenSource();
        waveRequest=request;wave=null;preview=null;rangeStart=0;viewStart=0;zoom=1;pitchBusy=true;Render(false);
        try
        {
            var data=await Work<WaveData>("wave",new(){{"path",path},{"id",id}},request);
            if(waveRequest==request && page=="Pitch"){wave=data;outputFormat=int.TryParse(settings.Format,out var f)?Math.Clamp(f,0,5):0;}
        }
        finally
        {
            if(waveRequest==request){waveRequest=null;pitchBusy=false;if(page=="Pitch")Render(false);}
        }
    }
    FrameworkElement PitchPage()
    {
        var choose=ButtonFor("音源を選ぶ",()=>GuardAsync(ChoosePitch),primary:wave==null);
        var header=WithActions(Heading("キー変更スタジオ"),choose);
        if(wave is not {} data)
            return PageGrid(Heading("キー変更スタジオ"),pitchBusy?new ProgressRing{IsActive=true,Width=34,Height=34,VerticalAlignment=VerticalAlignment.Center}:
                Empty("\uE9D9","キーを変える音源を選択","曲をドラッグ＆ドロップして開けます。",ButtonFor("音源を選ぶ",()=>GuardAsync(ChoosePitch),primary:true)));

        var root=Stack(8);
        var identity=Columns(Auto,Star);SetColumn(identity,Cover(data.Track.Art,52),0);
        var copy=Stack(2);copy.VerticalAlignment=VerticalAlignment.Center;
        var name=Text(data.Track.Title,17,true);name.TextTrimming=TextTrimming.CharacterEllipsis;copy.Children.Add(name);
        copy.Children.Add(Quiet(string.Join("  ·  ",new[]{data.Track.Artist,AudioFormat(data.Track)}.Where(s=>s.Length>0))));
        SetColumn(identity,copy,1);root.Children.Add(identity);

        var canvas=new Canvas{Height=108,Background=new SolidColorBrush(Microsoft.UI.Colors.Transparent)};
        waveform=canvas; AutomationProperties.SetName(canvas,"音声波形");
        canvas.SizeChanged+=(_,_)=>Guard(DrawWave);
        canvas.PointerPressed+=(_,e)=>
        {
            if(waveform==null||waveform.ActualWidth==0)return;
            double percent=Math.Clamp(e.GetCurrentPoint(canvas).Position.X/canvas.ActualWidth,0,1);
            SetRange(viewStart+percent*WindowDuration);
        };
        canvas.PointerWheelChanged+=(_,e)=>
        {
            int delta=e.GetCurrentPoint(canvas).Properties.MouseWheelDelta;
            viewStart=Math.Clamp(viewStart-delta/120.0*WindowDuration*.12,0,Math.Max(0,data.Track.Duration-WindowDuration));
            DrawWave();e.Handled=true;
        };
        var timeline=Stack(0);timeline.Children.Add(canvas);
        var position=new Slider{Minimum=0,Maximum=Math.Max(1,data.Track.Duration),Value=rangeStart,StepFrequency=.1,Height=22,
            IsThumbToolTipEnabled=false,Margin=new Thickness(12,0,12,5)};
        AutomationProperties.SetName(position,"試聴の開始位置");
        ToolTipService.SetToolTip(position,Time(rangeStart));
        position.ValueChanged+=(_,e)=>{if(!updating)SetRange(e.NewValue);};
        wavePosition=position;timeline.Children.Add(position);
        var wavePanel=Panel(timeline,13);wavePanel.Background=Brush("Stage");root.Children.Add(wavePanel);
        var zoomBar=Columns(Star,Auto);
        waveTime=Quiet(Time(rangeStart)+" / "+Time(data.Track.Duration));SetColumn(zoomBar,waveTime,0);
        var zoomTools=Inline(3);
        zoomTools.Children.Add(IconOnly("\uE71F","縮小",()=>ZoomWave(.5)));
        zoomTools.Children.Add(IconOnly("\uE8A3","拡大",()=>ZoomWave(2)));
        SetColumn(zoomBar,zoomTools,1);root.Children.Add(zoomBar);

        var tuning=Inline(20);
        tuning.HorizontalAlignment=HorizontalAlignment.Center;
        var dial=Inline(15);
        dial.HorizontalAlignment=HorizontalAlignment.Center;
        var minus=IconOnly("\uE738","半音下げる",()=>SetKey(semitones-1));
        var plus=IconOnly("\uE710","半音上げる",()=>SetKey(semitones+1));
        foreach(var button in new[]{minus,plus})
        {
            button.Width=40;button.Height=40;
            button.CornerRadius=new CornerRadius(20);
            button.Background=Brush("Card");
            button.VerticalAlignment=VerticalAlignment.Center;
        }
        dial.Children.Add(minus);
        keyText=Text(KeyLabel(),40,true);
        keyText.MinWidth=76;
        keyText.TextAlignment=TextAlignment.Center;
        dial.Children.Add(keyText);
        dial.Children.Add(plus);
        tuning.Children.Add(dial);
        var audition=Inline(8);
        audition.VerticalAlignment=VerticalAlignment.Center;
        audition.Children.Add(ButtonFor("原キーに戻す",()=>SetKey(0),"\uE7A7"));
        audition.Children.Add(ButtonFor("試聴",()=>GuardAsync(PreviewPitch),primary:true));
        compare=ButtonFor(processed?"原音 A":"加工音 B",()=>GuardAsync(ToggleCompare));
        audition.Children.Add(compare);
        tuning.Children.Add(audition);
        root.Children.Add(tuning);


        var output=Columns(Star,Auto);
        output.Margin=new Thickness(0,2,0,0);
        var keep=new ToggleSwitch{IsOn=formants,OnContent="フォルマント保持",OffContent="フォルマント保持"};
        keep.Toggled+=(_,_)=>{formants=keep.IsOn;InvalidatePreview();};
        SetColumn(output,keep,0);
        var operations=Inline(9);
        var combo=new ComboBox{ItemsSource=formats,SelectedIndex=outputFormat,MinWidth=129};
        AutomationProperties.SetName(combo,"出力形式");
        combo.SelectionChanged+=(_,_)=>outputFormat=Math.Max(0,combo.SelectedIndex);
        operations.Children.Add(combo);
        operations.Children.Add(ButtonFor("書き出し",ExportPitch,primary:true));
        SetColumn(output,operations,1);
        var layout=Rows(Star,Auto);
        layout.RowSpacing=6;
        SetRow(layout,Scroller(root),0);
        var tools=Stack(6);
        tools.Children.Add(PitchRangePanel(data.Track));
        tools.Children.Add(output);
        SetRow(layout,new Border{Child=tools,BorderThickness=new Thickness(0,1,0,0),
            Padding=new Thickness(0,7,0,0),BorderBrush=Brush("Line")},1);
        return PageGrid(header,layout);
    }
    string KeyLabel()=>semitones>0?$"+{semitones}":semitones.ToString();
    void SetKey(int value)
    {
        semitones=Math.Clamp(value,-12,12);
        if(keyText!=null)keyText.Text=KeyLabel();
        PaintRange();
        InvalidatePreview();
    }
    void InvalidatePreview()
    {
        preview=null;previewRequest?.Cancel();
        if(pitchAudition && processed)GuardAsync(async()=>{
            int key=semitones;bool preserve=formants;
            await Task.Delay(200);
            if(page=="Pitch"&&pitchAudition&&processed&&key==semitones&&preserve==formants)await PreviewPitch();
        });
    }
    double WindowDuration => (wave?.Track.Duration??0)/zoom;
    void ZoomWave(double factor)
    {
        zoom=Math.Clamp(zoom*factor,1,16);
        viewStart=Math.Clamp(rangeStart-WindowDuration*.35,0,Math.Max(0,(wave?.Track.Duration??0)-WindowDuration));
        DrawWave();
    }
    void SetRange(double position)
    {
        if(wave==null)return;
        var wasUpdating=updating;updating=true;
        rangeStart=Math.Clamp(position,0,Math.Max(0,wave.Track.Duration-.1));
        if(wavePosition!=null){wavePosition.Value=rangeStart;ToolTipService.SetToolTip(wavePosition,Time(rangeStart));}
        updating=wasUpdating;
        if(rangeStart<viewStart||rangeStart>viewStart+WindowDuration)
            viewStart=Math.Clamp(rangeStart-WindowDuration*.15,0,Math.Max(0,wave.Track.Duration-WindowDuration));
        if(playback?.Studio==true && !processed)Command("seek",new{position=rangeStart});
        InvalidatePreview();DrawWave();
    }
    void DrawWave()
    {
        if(page!="Pitch"||waveform is not {} canvas||wave is not {} data||canvas.ActualWidth<=0||data.Peaks.Length==0)return;
        double width=canvas.ActualWidth, height=canvas.Height, visible=Math.Max(.01,WindowDuration);
        canvas.Children.Clear();
        previewRange=new Rectangle{Width=Math.Max(0,Math.Min(width,(rangeStart+20-viewStart)/visible*width)-Math.Max(0,(rangeStart-viewStart)/visible*width)),Height=height,
            Fill=Brush("Accent"),Opacity=.08,IsHitTestVisible=false};
        Canvas.SetLeft(previewRange,Math.Clamp((rangeStart-viewStart)/visible*width,0,width));canvas.Children.Add(previewRange);
        var figure=new PathFigure{StartPoint=new Point(0,height/2),IsClosed=true,IsFilled=true,Segments=new PathSegmentCollection()};
        int count=(int)Math.Clamp(width/3,48,520);
        double Peak(int i)
        {
            int bin=(int)((viewStart+i*visible/count)/Math.Max(.01,data.Track.Duration)*data.Peaks.Length);
            return Math.Clamp(data.Peaks[Math.Clamp(bin,0,data.Peaks.Length-1)]*height*.62,1.5,height*.48);
        }
        for(int i=0;i<=count;i++)figure.Segments.Add(new LineSegment{Point=new Point(i*width/count,height/2-Peak(i))});
        for(int i=count;i>=0;i--)figure.Segments.Add(new LineSegment{Point=new Point(i*width/count,height/2+Peak(i))});
        waveShape=new PathGeometry{Figures = new PathFigureCollection{figure}};
        var playedFigure=new PathFigure{StartPoint=figure.StartPoint,IsClosed=true,IsFilled=true,Segments=new PathSegmentCollection()};
        foreach (var segment in figure.Segments.OfType<LineSegment>())
            playedFigure.Segments.Add(new LineSegment{Point=segment.Point});
        var playedShape=new PathGeometry{Figures=new PathFigureCollection{playedFigure}};
        canvas.Children.Add(new Microsoft.UI.Xaml.Shapes.Path{Data=waveShape,Fill=Brush("Quiet"),Opacity=.53,IsHitTestVisible=false});
        playedClip=new RectangleGeometry();
        canvas.Children.Add(new Microsoft.UI.Xaml.Shapes.Path{Data=playedShape,Fill=Brush("Accent"),Clip=playedClip,IsHitTestVisible=false});
        waveHead=new Rectangle{Width=2,Height=height,Fill=Brush("Accent"),IsHitTestVisible=false};
        canvas.Children.Add(waveHead);UpdateWave();
    }
    void UpdateWave()
    {
        if(page!="Pitch"||waveform==null||waveHead==null||wave==null||playedClip==null)return;
        double position=playback?.Studio==true?playback.StudioPosition:rangeStart;
        if(playback?.Studio==true&&zoom>1&&position>viewStart+WindowDuration*.93f && viewStart<Math.Max(0,wave.Track.Duration-WindowDuration)){
            viewStart=Math.Clamp(position-WindowDuration*.16,0,Math.Max(0,wave.Track.Duration-WindowDuration));DrawWave();return;
        }
        var width=waveform.ActualWidth;
        double x=Math.Clamp((position-viewStart)/Math.Max(.01,WindowDuration)*width,0,width);
        Canvas.SetLeft(waveHead,x);
        playedClip.Rect=new Rect(0,0,x,waveform.Height);
        if(waveTime!=null)waveTime.Text=Time(position)+" / "+Time(wave.Track.Duration);
    }
    async Task PreviewPitch()
    {
        if(wave is not {} data)return;
        previewRequest?.Cancel();
        using var request=new CancellationTokenSource();previewRequest=request;
        var start=rangeStart;
        Message("試聴音源を準備しています。");
        try
        {
            var result=await Work<PreviewData>("preview",new(){{"path",data.Track.Path},{"id",data.Track.Id},
                {"start",start},{"key",semitones},{"formants",formants}},request);
            if(page!="Pitch"||previewRequest!=request)return;
            preview=result;
            PlayStudio(result,true);
            Message("");
        }
        finally {if(previewRequest==request)previewRequest=null;}
    }
    void PlayStudio(PreviewData result,bool altered)
    {
        if(wave==null)return;
        double time=playback?.Studio==true?playback.StudioPosition:rangeStart;
        if(time<rangeStart||time>rangeStart+20)time=rangeStart;
        Command("studioPlay",new{source=wave.Track.Path,id=wave.Track.Id,path=altered?result.Path:wave.Track.Path,
            start=result.Start,duration=altered?result.Duration:wave.Track.Duration,
            position=altered?Math.Max(0,time-result.Start):time});
        pitchAudition=true;processed=altered;
        if(compare!=null)compare.Content=processed?"原音 A":"加工音 B";
    }
    async Task ToggleCompare()
    {
        if(wave==null)return;
        if(processed&&playback?.Studio==true)PlayStudio(preview??new PreviewData(wave.Track.Path,wave.Track.Duration,rangeStart),false);
        else if(preview!=null)PlayStudio(preview,true);
        else await PreviewPitch();
    }
    void ExportPitch()
    {
        if(wave is not {} data)return;
        engine.Do("setting",new{key="format",value=outputFormat.ToString()});
        settings=engine.Get<Settings>("settings");
        Command("pitch",new{path=data.Track.Path,title=$"{data.Track.Title} [{KeyLabel()}]",
            options=new{semitones,formants,format=extensions[outputFormat]}});
        Message("処理一覧に追加しました。");
    }
}
