// SPDX-License-Identifier: GPL-3.0-or-later
using System.ComponentModel;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Windows.Graphics.Imaging;
using Windows.Storage;
using Windows.System;
using Windows.UI;

namespace ToneKeep;

public sealed partial class MainWindow
{
    Grid? nowStage;
    FrameworkElement? nowArt, nowLyrics;
    Border? stageCover;
    ListView? lyricList;
    LyricItem[] lines=[];
    readonly Dictionary<string,Color> nowColors=new();
    sealed class LyricItem(Lyric line,double fontSize) : INotifyPropertyChanged
    {
        public Lyric Line {get;}=line;
        public string Text=>Line.Text;
        public double FontSize=>fontSize;
        public double Opacity {get;private set;}=line.Seconds<0?1:.52;
        public event PropertyChangedEventHandler? PropertyChanged;
        public void Highlight(bool active)
        {
            Opacity=active?1:.52;
            PropertyChanged?.Invoke(this,new PropertyChangedEventArgs(nameof(Opacity)));
        }
    }
    int lineIndex=-1;
    bool lyricsSplit;
    CancellationTokenSource? searchRequest;
    ListView? searchList, jobList;
    TextBlock? searchStatus;
    Button? batchSave;
    Download[] downloads=[];
    readonly Dictionary<(string Query,bool SoundCloud),(Download[] Results,DateTimeOffset Expires)> searchCache=new();
    string searchQuery="";
    bool soundcloud, searching, searched;
    string[] cachedJobs=[];

    FrameworkElement NowPage()
    {
        lyricList=null;lines=[];lineIndex=-1;
        if(playback?.Track is not {} t)
            return PageGrid(Heading("再生中"),Empty(MusicGlyph,"再生中の曲はありません"));
        if(t.Id>0)lines=engine.Get<Lyric[]>("lyrics",new{id=t.Id,plain=plainLyrics}).Select(line=>new LyricItem(line,lyricFont)).ToArray();

        var artist=Stack(7);
        artist.Margin=new Thickness(2,4,2,7);
        stageCover=Cover(t.Art,386);
        stageCover.Margin=new Thickness(0,0,0,10);
        stageCover.HorizontalAlignment=HorizontalAlignment.Center;
        artist.Children.Add(stageCover);
        var song=Text(t.Title,30,true);
        song.TextAlignment=TextAlignment.Center;
        song.TextWrapping=TextWrapping.Wrap;
        song.MaxWidth=540;
        artist.Children.Add(song);
        if(t.Artist.Length>0)
        {
            var by=Quiet(t.Artist,17);
            by.TextAlignment=TextAlignment.Center;
            by.TextWrapping=TextWrapping.Wrap;
            artist.Children.Add(by);
        }
        var format=Quiet(AudioFormat(t),12);
        format.TextAlignment=TextAlignment.Center;
        if(format.Text.Length>0)artist.Children.Add(format);
        var row=Inline(6);
        row.Margin=new Thickness(0,1,0,0);
        row.HorizontalAlignment=HorizontalAlignment.Center;
        if(t.Id>0)row.Children.Add(IconOnly(t.Favorite?"\uEB52":"\uEB51","お気に入り",()=>Favorite(t)));
        row.Children.Add(IconOnly("\uE8FD","再生キュー",()=>Navigate("Queue")));
        if(lines.Length>0)row.Children.Add(IconOnly("\uE8BD",showLyric?"歌詞を閉じる":"歌詞を開く",()=>{showLyric=!showLyric;Render(true);}));
        artist.Children.Add(row);
        nowArt=Scroller(artist);
        nowArt.VerticalAlignment=VerticalAlignment.Center;
        nowLyrics=null;
        if(t.Id>0 && showLyric)
        {
            lyricList=new ListView{ItemsSource=lines,SelectionMode=ListViewSelectionMode.None,IsItemClickEnabled=true,
                ItemTemplate=(DataTemplate)Shell.Resources["LyricTemplate"],ItemContainerStyle=StretchItems,
                Padding=new Thickness(0,2,9,14)};
            AutomationProperties.SetName(lyricList,"歌詞");
            lyricList.ItemClick+=(_,e)=>
            {
                if(e.ClickedItem is LyricItem { Line.Seconds: >=0 } item)
                    Command("seek",new{position=item.Line.Seconds});
            };
            var lyricPanel=Rows(Auto,Star);
            lyricPanel.RowSpacing=10;
            lyricPanel.Margin=new Thickness(0,1,0,0);
            var options=Inline(3);
            if(lines.Length>0)
            {
                options.Children.Add(IconOnly("\uE8FD",plainLyrics?"同期歌詞に切り替え":"通常歌詞に切り替え",()=>{plainLyrics=!plainLyrics;Render(false);}));
                options.Children.Add(IconOnly(fullLyrics?"\uE73F":"\uE740",fullLyrics?"全画面を終了":"歌詞を全画面で表示",ToggleLyricsFull));
            }
            options.Children.Add(IconOnly("\uE713","歌詞の取得・設定",()=>GuardAsync(()=>OpenLyricsSettings(t))));
            SetRow(lyricPanel,WithActions(Quiet("歌詞",13),options),0);
            SetRow(lyricPanel,lines.Length>0?lyricList:ButtonFor("歌詞を追加",()=>GuardAsync(()=>OpenLyricsSettings(t))),1);
            nowLyrics=lyricPanel;
            lyricList.Loaded+=(_,_)=>{lineIndex=-1;UpdateLyrics();};
        }

        var head=Quiet("再生中",13);
        head.Margin=new Thickness(30,18,0,0);
        nowStage=new Grid{Padding=new Thickness(27,5,27,12),ColumnSpacing=29,RowSpacing=13};
        var scene=Rows(Auto,Star);
        scene.RowSpacing=5;
        SetRow(scene,head,0);
        SetRow(scene,nowStage,1);
        if(!accessibility.HighContrast) _=PaintNowPlaying(scene,t.Art);
        LayoutNow(Shell.ActualWidth,true);
        UpdateLyrics();
        return scene;
    }
    async Task PaintNowPlaying(Grid scene,string path)
    {
        var neutral=Brush("Frame").Color;
        if(!nowColors.TryGetValue(path,out var tone))
        {
            if(path.Length==0 || !File.Exists(path))return;
            try
            {
                var file=await StorageFile.GetFileFromPathAsync(path);
                using var stream=await file.OpenReadAsync();
                if(stream.Size>24*1024*1024)return;
                var decoder=await BitmapDecoder.CreateAsync(stream);
                if((long)decoder.PixelWidth*decoder.PixelHeight>50_000_000)return;
                var pixels=(await decoder.GetPixelDataAsync(BitmapPixelFormat.Bgra8,BitmapAlphaMode.Straight,
                    new BitmapTransform{ScaledWidth=18,ScaledHeight=18,InterpolationMode=BitmapInterpolationMode.Fant},
                    ExifOrientationMode.IgnoreExifOrientation,ColorManagementMode.ColorManageToSRgb)).DetachPixelData();
                double red=0,green=0,blue=0,weight=0;
                for(int i=0;i+3<pixels.Length;i+=4)
                {
                    var high=Math.Max(pixels[i],Math.Max(pixels[i+1],pixels[i+2]));
                    var low=Math.Min(pixels[i],Math.Min(pixels[i+1],pixels[i+2]));
                    double w=(.18+(high-low)/255.0)*(pixels[i+3]/255.0);
                    blue+=pixels[i]*w;green+=pixels[i+1]*w;red+=pixels[i+2]*w;weight+=w;
                }
                if(weight<1)return;
                tone=Color.FromArgb(255,(byte)(red/weight),(byte)(green/weight),(byte)(blue/weight));
                if(nowColors.Count>=42)nowColors.Clear();
                nowColors[path]=tone;
            }
            catch(Exception ex) when(ex is System.Runtime.InteropServices.COMException or IOException or UnauthorizedAccessException or ArgumentException)
            {
                return;
            }
        }

        Color Blend(double mix) => Color.FromArgb(255,(byte)(neutral.R*(1-mix)+tone.R*mix),
            (byte)(neutral.G*(1-mix)+tone.G*mix),(byte)(neutral.B*(1-mix)+tone.B*mix));
        var tint=new LinearGradientBrush{StartPoint=new Windows.Foundation.Point(.05,0),EndPoint=new Windows.Foundation.Point(.85,1)};
        tint.GradientStops.Add(new GradientStop{Offset=0,Color=Blend(Shell.ActualTheme==ElementTheme.Dark?.26:.23)});
        tint.GradientStops.Add(new GradientStop{Offset=.63,Color=Blend(.09)});
        tint.GradientStops.Add(new GradientStop{Offset=1,Color=neutral});
        scene.Background=tint;
    }
    void LayoutNow(double width,bool force=false)
    {
        if(nowStage==null||nowArt==null||stageCover==null)return;
        double usable=width-Nav.Width-54;
        bool split=nowLyrics!=null&&usable>=625;
        bool stacked=nowLyrics!=null&&!split;
        double height=Shell.ActualHeight;
        var edge=Math.Clamp(Math.Min(usable*(split?.43:.78),height*(stacked?.28:.45)),118,386);
        stageCover.Width=edge;
        stageCover.Height=edge;
        if(!force&&split==lyricsSplit)return;

        lyricsSplit=split;
        nowStage.Children.Clear();
        nowStage.RowDefinitions.Clear();
        nowStage.ColumnDefinitions.Clear();
        nowStage.RowDefinitions.Add(new RowDefinition{Height=stacked?new GridLength(1.25,GridUnitType.Star):Star});
        nowStage.ColumnDefinitions.Add(new ColumnDefinition{Width=Star});
        if(fullLyrics && nowLyrics!=null){Grid.SetRow(nowLyrics,0);SetColumn(nowStage,nowLyrics,0);return;}
        SetColumn(nowStage,nowArt,0);
        if(nowLyrics==null)return;
        if(split)
        {
            nowStage.ColumnDefinitions.Add(new ColumnDefinition{Width=new GridLength(1.10,GridUnitType.Star)});
            Grid.SetRow(nowLyrics,0);
            SetColumn(nowStage,nowLyrics,1);
        }
        else
        {
            nowStage.RowDefinitions.Add(new RowDefinition{Height=Star});
            Grid.SetColumn(nowLyrics,0);
            SetRow(nowStage,nowLyrics,1);
        }
    }
    void UpdateLyrics()
    {
        if(page!="Now"||lyricList==null||lines.Length==0||playback==null)return;
        var index=Array.FindLastIndex(lines,l=>l.Line.Seconds>=0&&l.Line.Seconds<=playback.Position);
        if(index==lineIndex)return;
        if(lineIndex>=0)lines[lineIndex].Highlight(false);
        lineIndex=index;
        if(index<0)return;
        var item=lines[index];
        item.Highlight(true);
        var scroll=FindScroll(lyricList);
        if(scroll!=null && lyricList.ContainerFromItem(item) is FrameworkElement row)
        {
            double top=row.TransformToVisual(scroll).TransformPoint(new Windows.Foundation.Point()).Y;
            if(top<0 || top>scroll.ViewportHeight*.52)
                scroll.ChangeView(null,Math.Clamp(scroll.VerticalOffset+top-scroll.ViewportHeight*.21,0,scroll.ScrollableHeight),
                    null,!uiSettings.AnimationsEnabled);
        }
        else lyricList.ScrollIntoView(item,ScrollIntoViewAlignment.Leading);
    }
    static ScrollViewer? FindScroll(DependencyObject visual)
    {
        if(visual is ScrollViewer viewer)return viewer;
        for(int i=0;i<VisualTreeHelper.GetChildrenCount(visual);i++)
            if(FindScroll(VisualTreeHelper.GetChild(visual,i)) is {} child)return child;
        return null;
    }

    FrameworkElement SearchPage()
    {
        var panel=Stack(12);panel.Children.Add(Heading("音源取得"));
        var controls=Columns(Auto,Star,Auto);
        var source=new ComboBox{ItemsSource=new[]{"YouTube","SoundCloud"},SelectedIndex=soundcloud?1:0};
        AutomationProperties.SetName(source,"配信元");source.SelectionChanged+=(_,_)=>soundcloud=source.SelectedIndex==1;
        var query=new TextBox{PlaceholderText="曲名、アーティスト名、または URL",Text=searchQuery,MaxLength=4096,
            Style=(Style)Application.Current.Resources["RoundedInput"]};
        AutomationProperties.SetName(query,"音源検索の入力");searchFocus=query;
        query.TextChanged+=(_,_)=>searchQuery=query.Text;
        query.KeyDown+=(_,e)=>{if(e.Key==VirtualKey.Enter){e.Handled=true;GuardAsync(SearchOnline);}};
        SetColumn(controls,source,0);SetColumn(controls,query,1);
        SetColumn(controls,ButtonFor("検索",()=>GuardAsync(SearchOnline),primary:true),2);
        panel.Children.Add(controls);
        var actions=Inline();
        searchStatus=Quiet("");searchStatus.VerticalAlignment=VerticalAlignment.Center;actions.Children.Add(searchStatus);
        batchSave=ButtonFor("選択した曲を保存",()=>
        {
            var items=searchList?.SelectedItems.OfType<Row>().Select(r=>r.Download).OfType<Download>().ToArray()??[];
            if(items.Length>1)SaveDownloads(items);
        },primary:true);batchSave.Visibility=Visibility.Collapsed;actions.Children.Add(batchSave);
        if(searching)actions.Children.Add(ButtonFor("中止",()=>{CancelSearch();Render(false);}));
        if(searching || downloads.Length>0)panel.Children.Add(actions);
        searchList=MusicList([],true);
        searchList.SelectionChanged+=(_,_)=>{if(batchSave!=null)batchSave.Visibility=searchList.SelectedItems.Count>1?Visibility.Visible:Visibility.Collapsed;};
        var body=new Grid();body.Children.Add(searchList);
        if(searched && downloads.Length==0)body.Children.Add(Empty("\uE721","見つかりませんでした"));
        if(searching)body.Children.Add(new ProgressRing{IsActive=true,Width=34,Height=34});
        RefreshSearch();
        return PageGrid(panel,body);
    }
    async Task SearchOnline()
    {
        var query=searchQuery.Trim();
        if(query.Length==0 || page!="Search")return;
        CancelSearch();
        var key=(query,soundcloud);
        if(searchCache.TryGetValue(key,out var cached) && cached.Expires>DateTimeOffset.UtcNow)
        {
            downloads=cached.Results;
            searched=true;
            Render(false);
            return;
        }
        using var request=new CancellationTokenSource();
        searchRequest=request;
        searching=true;searched=false;downloads=[];Message("");Render(false);
        try {
            var found=await Work<Download[]>("search",new(){{"query",key.query},{"soundcloud",key.soundcloud}},request);
            if(searchRequest==request && page=="Search")
            {
                downloads=found;
                searched=true;
                if(found.Length>0)
                {
                    if(searchCache.Count>=24)searchCache.Clear();
                    searchCache[key]=(found,DateTimeOffset.UtcNow.AddMinutes(3));
                }
            }
        } finally {if(searchRequest==request){searchRequest=null;searching=false;if(page=="Search")Render(false);}}
    }
    void CancelSearch(){searchRequest?.Cancel();searchRequest=null;searching=false;}
    void RefreshSearch()
    {
        if(page!="Search"||searchList==null)return;
        var existing=engine.Get<Job[]>("jobs").Where(j=>j.Kind=="download")
            .Where(j=>j.State is "queued" or "running" or "publishing" || j.State=="complete"&&File.Exists(j.Output))
            .GroupBy(j=>j.Input).ToDictionary(g=>g.Key,g=>g.First().State);
        var selection=searchList.SelectedItems.OfType<Row>().Select(r=>r.Download?.Url).ToHashSet();
        var pending=new List<Row>();
        foreach(var t in downloads)
        {
            var found=existing.GetValueOrDefault(t.Url);
            var label=found=="complete"?"保存済み":found!=null?"保存中":"保存";
            var glyph=found=="complete"?"\uE73E":found!=null?"\uE916":"\uE896";
            Action? save=found==null?()=>SaveDownloads([t]):null;
            pending.Add(new Row(t.Title,t.Artist,t.Thumbnail,Time(t.Duration),glyph,label,save,()=>SearchMenu(t),save!=null?t:null));
        }
        searchList.ItemsSource=pending;
        foreach(var row in pending.Where(r=>r.Download!=null&&selection.Contains(r.Download.Url)))searchList.SelectedItems.Add(row);
        if(searchStatus!=null)searchStatus.Text=searching?"検索中…":downloads.Length>0?$"{downloads.Length} 件":"";
    }
    MenuFlyout SearchMenu(Download item)
    {
        var menu=new MenuFlyout();menu.Items.Add(MenuItem("URLをコピー",()=>{
            var package=new Windows.ApplicationModel.DataTransfer.DataPackage();package.SetText(item.Url);
            Windows.ApplicationModel.DataTransfer.Clipboard.SetContent(package);
        }));return menu;
    }
    void SaveDownloads(Download[] items)
    {
        Command("download",new{items});
        Message(items.Length==1?"処理一覧に追加しました。":$"{items.Length} 曲を処理一覧に追加しました。");
        RefreshSearch();
    }

    FrameworkElement JobsPage()
    {
        var list=MusicList([]);jobList=list;
        var cancel=ButtonFor("すべて中止",()=>Command("cancelAll"));
        UpdateJobRows();
        return PageGrid(WithActions(Heading("処理一覧"),cancel),list);
    }
    void UpdateJobRows()
    {
        if(closing)return;
        if(page=="Search"){RefreshSearch();return;}
        if(page!="Jobs"||jobList==null)
        {
            var jobs=engine.Get<Job[]>("jobs");
            var completed=jobs.Where(j=>j.State=="complete").Select(j=>j.Id.ToString()).ToArray();
            bool changed=!completed.SequenceEqual(cachedJobs);
            cachedJobs=completed;
            if(changed && page is "Home" or "Albums" or "Artists" or "Songs" or "Find")Render(false);
            return;
        }
        var rows=engine.Get<Job[]>("jobs").Select(j=>
        {
            var status=j.State switch {"queued"=>"待機中","running"=>j.Message.Length==0?"処理中":j.Message,"publishing"=>"保存中",
                "complete"=>"完了","failed"=>"失敗","cancelled"=>"中止",_=>j.State};
            var kind=j.Kind switch {"pitch"=>"キー変更","import"=>"ライブラリ登録","range"=>"音域","lyrics-search"=>"歌詞検索",_=>"音源保存"};
            bool active=j.State is "queued" or "running";
            Action? action=active?()=>Command("cancel",new{id=j.Id}):
                j.State is "failed" or "cancelled"?()=>Command("retry",new{id=j.Id}):
                j.Output.Length>0?()=>Reveal(j.Output):null;
            return new Row(j.Title,kind+"  ·  "+status,"",j.Progress>=0?$"{j.Progress:P0}":"",
                active?"\uE711":j.State is "failed" or "cancelled"?"\uE72C":"\uE838",
                active?"中止":j.State is "failed" or "cancelled"?"再試行":"保存先を表示",action,()=>JobMenu(j));
        }).ToArray();
        jobList.ItemsSource=rows;
    }
    MenuFlyout JobMenu(Job j)
    {
        var menu=new MenuFlyout();
        if(j.State=="queued"){
            menu.Items.Add(MenuItem("先に処理",()=>Command("moveJob",new{id=j.Id,direction=-1})));
            menu.Items.Add(MenuItem("後に処理",()=>Command("moveJob",new{id=j.Id,direction=1})));
        }
        if(j.Message.Length>0)menu.Items.Add(MenuItem("詳細",()=>GuardAsync(async()=>{
            var label=Text(j.Message);label.TextWrapping=TextWrapping.Wrap;await Dialog(j.Title,label,null);
        })));
        if(menu.Items.Count==0)menu.Items.Add(MenuItem("状態を確認",()=>GuardAsync(async()=>await Dialog(j.Title,Text(j.State=="complete"?"完了しました":"処理中です"),null))));
        return menu;
    }
    FrameworkElement SettingRow(string label,FrameworkElement action,string? detail=null)
    {
        var column=Stack(3);column.Children.Add(Text(label,14,true));
        if(detail!=null){var note=Quiet(detail);note.TextTrimming=TextTrimming.CharacterEllipsis;note.MaxLines=1;ToolTipService.SetToolTip(note,detail);column.Children.Add(note);}
        var layout=WithActions(column,action);
        layout.Padding=new Thickness(0,8,0,11);
        return new Border{Child=layout,BorderThickness=new Thickness(0,0,0,1),BorderBrush=Brush("Line")};
    }
    FrameworkElement SettingsPage()
    {
        var root=Stack(12);
        root.Children.Add(Text("外観",19,true));
        var theme=new ComboBox{ItemsSource=new[]{"システム","ダーク","ライト"},
            SelectedIndex=settings.Theme=="dark"?1:settings.Theme=="light"?2:0,MinWidth=125};
        theme.SelectionChanged+=(_,_)=>{
            var value=theme.SelectedIndex switch{1=>"dark",2=>"light",_=>"system"};
            Command("setting",new{key="theme",value});settings=engine.Get<Settings>("settings");ApplyTheme(value);
        };
        root.Children.Add(SettingRow("テーマ",theme));
        root.Children.Add(Text("ライブラリ",19,true));
        root.Children.Add(SettingRow("出力先",ButtonFor("変更",()=>GuardAsync(()=>PickFolder(true))),settings.Destination));
        root.Children.Add(SettingRow("登録済みフォルダー",ButtonFor("再スキャン",()=>{Command("rescan");Message("フォルダーを確認しています。");})));
        root.Children.Add(Text("音域",19,true));
        root.Children.Add(SettingRow("マイ音域",ButtonFor("編集",()=>GuardAsync(EditVoice))));
        var rangeVisibility=new ToggleSwitch{IsOn=showRanges,OnContent="表示",OffContent="非表示"};
        rangeVisibility.Toggled+=(_,_)=>{showRanges=rangeVisibility.IsOn;engine.Do("setting",new{key="show-range",value=showRanges?"1":"0"});};
        root.Children.Add(SettingRow("楽曲一覧に音域を表示",rangeVisibility));
        root.Children.Add(SettingRow("共通音域JSON",ButtonFor("読み込む",()=>GuardAsync(ImportRanges))));
        root.Children.Add(SettingRow("未取得曲の音域データ",ButtonFor("一括照合",()=>{
            int count=engine.Get<int>("rangeEnqueue",new{lookup=true});
            Message($"{count} 曲を処理一覧に追加しました。");
        })));
        root.Children.Add(Text("情報",19,true));
        root.Children.Add(SettingRow("ToneKeepについて",ButtonFor("開く",()=>GuardAsync(About))));
        return PageGrid(Heading("設定"),Scroller(root));
    }
    async Task About()
    {
        var items=Stack(12);
        items.Children.Add(Text("ToneKeep Windows 0.4.0",20,true));
        items.Children.Add(Quiet("GPL-3.0-or-later  ·  Windows App SDK / WinUI 3"));
        items.Children.Add(Quiet("WASAPI  ·  FFmpeg / Rubber Band  ·  SQLite  ·  yt-dlp"));
        items.Children.Add(ButtonFor("yt-dlpを更新",()=>GuardAsync(async()=>{
            using var request=new CancellationTokenSource();
            Message("更新を確認しています。");
            var version=await Work<string>("update",new(),request);Message("yt-dlp "+version);
            if(dialog!=null)dialog.Hide();
        })));
        var link=new HyperlinkButton{Content="ソースコードとライセンス",NavigateUri=new Uri("https://github.com/tstyr/ToneKeep")};
        items.Children.Add(link);await Dialog("ToneKeepについて",items,null);
    }
}
