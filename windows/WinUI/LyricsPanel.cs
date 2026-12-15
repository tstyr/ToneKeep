// SPDX-License-Identifier: GPL-3.0-or-later
using System.Text.RegularExpressions;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace ToneKeep;

internal record LyricDocument(string Synced,string Plain,int OffsetMs,string Source);
internal record LyricCandidate(long Id,string Title,string Artist,string Album,double Duration,string Plain,string Synced);

public sealed partial class MainWindow
{
    bool plainLyrics,fullLyrics;
    double lyricFont=23;

    static string SearchTitle(string title)=>Regex.Replace(title,
        @"\s*[\[（(【][^\]）)】]*(?:official|music\s+video|\bMV\b|オリジナル|キー)[^\]）)】]*[\]）)】]|\s*[-–・]\s*(?:Official(?:\s+Music\s+Video)?|Music\s+Video|MV|オリジナル)\s*$",
        "",RegexOptions.IgnoreCase|RegexOptions.CultureInvariant).Trim();

    void ToggleLyricsFull()
    {
        fullLyrics=!fullLyrics;
        AppWindow.SetPresenter(fullLyrics?AppWindowPresenterKind.FullScreen:AppWindowPresenterKind.Default);
        Caption.Visibility=Nav.Visibility=fullLyrics?Visibility.Collapsed:Visibility.Visible;
        CaptionRow.Height=new GridLength(fullLyrics?0:48);
        Render(false);
    }
    void CloseLyricsFull()
    {
        if(!fullLyrics)return;
        fullLyrics=false;
        AppWindow.SetPresenter(AppWindowPresenterKind.Default);
        Caption.Visibility=Nav.Visibility=Visibility.Visible;
        CaptionRow.Height=new GridLength(48);
    }
    async Task OpenLyricsSettings(Track track)
    {
        var doc=engine.Get<LyricDocument>("lyricDocument",new{id=track.Id});
        var form=Stack(7);
        if(doc.Source.Length>0)form.Children.Add(Quiet(doc.Source));
        var offset=new NumberBox{Header="表示の時間調整 (ms)",Value=doc.OffsetMs,Minimum=-30000,Maximum=30000,
            SmallChange=100,LargeChange=500,SpinButtonPlacementMode=NumberBoxSpinButtonPlacementMode.Inline};
        var size=new NumberBox{Header="文字サイズ",Value=lyricFont,Minimum=14,Maximum=44,
            SmallChange=1,LargeChange=5,SpinButtonPlacementMode=NumberBoxSpinButtonPlacementMode.Inline};
        form.Children.Add(offset);form.Children.Add(size);
        int action=0;
        void Add(string title,int index)=>form.Children.Add(ButtonFor(title,()=>{action=index;dialog?.Hide();}));
        Add("ネットで歌詞を探す",1);
        Add("ローカルファイルを開く",2);
        Add("歌詞を入力・編集",3);
        if(await Dialog("歌詞",Scroller(form),"設定を保存")==ContentDialogResult.Primary)
        {
            var ms=double.IsFinite(offset.Value)?(int)Math.Clamp(offset.Value,-30000,30000):0;
            lyricFont=double.IsFinite(size.Value)?Math.Clamp(size.Value,14,44):23;
            if(doc.Synced.Length+doc.Plain.Length>0)SaveLyrics(track,doc with {OffsetMs=ms});
            engine.Do("setting",new{key="lyric-font",value=lyricFont.ToString(System.Globalization.CultureInfo.InvariantCulture)});
            Render(false);
            return;
        }
        switch(action)
        {
            case 1: await FindLyrics(track);break;
            case 2: if(await PickLyrics(track))Render(false);break;
            case 3: await EditLyricsText(track,doc);break;
        }
    }
    void SaveLyrics(Track track,LyricDocument doc)=>
        engine.Do("lyricSave",new{id=track.Id,document=new{synced=doc.Synced,plain=doc.Plain,offsetMs=doc.OffsetMs,source=doc.Source}});
    async Task EditLyricsText(Track track,LyricDocument previous)
    {
        var box=new TextBox{Header="テキストまたはLRC",Text=previous.Synced.Length>0?previous.Synced:previous.Plain,
            AcceptsReturn=true,TextWrapping=TextWrapping.Wrap,Height=230,MaxLength=128*1024};
        if(await Dialog("歌詞を入力・編集",box,"保存")!=ContentDialogResult.Primary)return;
        SaveLyrics(track,new LyricDocument(box.Text,"",previous.OffsetMs,"手動入力"));
        Render(false);
    }
    async Task FindLyrics(Track track)
    {
        var title=new TextBox{Header="曲名",Text=SearchTitle(track.Title),MaxLength=160};
        var artist=new TextBox{Header="アーティスト",Text=track.Artist,MaxLength=160};
        var album=new TextBox{Header="アルバム",Text=track.Album,MaxLength=160};
        var feedback=Quiet("LRCLIBには曲名、アーティスト、アルバムの検索条件を送信します。");
        feedback.TextWrapping=TextWrapping.Wrap;
        var choices=new ListView{MaxHeight=260,SelectionMode=ListViewSelectionMode.Single};
        var form=Stack(7);
        form.Children.Add(title);form.Children.Add(artist);form.Children.Add(album);
        long jobId=0;
        var search=ButtonFor("検索",()=>{
            if(title.Text.Trim().Length==0){feedback.Text="曲名を入力してください。";return;}
            if(jobId!=0)engine.Do("cancel",new{id=jobId});
            jobId=engine.Get<long>("lyricsEnqueue",new{id=track.Id,query=new{track_name=title.Text.Trim(),
                artist_name=artist.Text.Trim(),album_name=album.Text.Trim()}});
            choices.Items.Clear();
            candidates=[];
            feedback.Text="検索中…";
        });
        form.Children.Add(search);form.Children.Add(feedback);form.Children.Add(choices);
        var timer=DispatcherQueue.CreateTimer();
        timer.Interval=TimeSpan.FromMilliseconds(450);
        timer.IsRepeating=true;
        candidates=[];
        timer.Tick+=(_,_)=>Guard(()=>{
            if(jobId==0)return;
            var job=engine.Get<Job[]>("jobs").FirstOrDefault(j=>j.Id==jobId);
            if(job==null || job.State=="running"||job.State=="queued")return;
            feedback.Text=job.Message;
            var completed=jobId;
            jobId=0;
            if(job.State!="complete")return;
            candidates=engine.Get<LyricCandidate[]>("lyricsResults",new{job=completed});
            foreach(var candidate in candidates)
            {
                var name=Text($"{candidate.Title} · {candidate.Artist}",14,true);
                name.TextWrapping=TextWrapping.Wrap;
                var info=Quiet($"{candidate.Album}  {Time(candidate.Duration)}"
                    +(candidate.Synced.Length>0?" · 同期歌詞":" · 通常歌詞")
                    +(Math.Abs(candidate.Duration-track.Duration)>2.5?" · 曲長が異なります":""));
                var row=Stack(2);
                row.Children.Add(name);row.Children.Add(info);
                choices.Items.Add(row);
            }
        });
        ContentDialogResult result;
        try {timer.Start();result=await Dialog("歌詞を探す",Scroller(form),"選択した歌詞を保存");}
        finally {timer.Stop();if(jobId!=0)engine.Do("cancel",new{id=jobId});}
        if(result!=ContentDialogResult.Primary || choices.SelectedIndex<0 || choices.SelectedIndex>=candidates.Length)return;
        var picked=candidates[choices.SelectedIndex];
        bool durationMatch=Math.Abs(picked.Duration-track.Duration)<=2.5;
        if(!durationMatch && (picked.Plain.Length==0 || !await Confirm("曲長が異なります",
            "この候補の通常歌詞を保存しますか？","通常歌詞を保存")))return;
        SaveLyrics(track,new LyricDocument(durationMatch?picked.Synced:"",picked.Plain,0,$"LRCLIB #{picked.Id}"));
        Render(false);
    }
    LyricCandidate[] candidates=[];
}
