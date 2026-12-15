// SPDX-License-Identifier: GPL-3.0-or-later
using System.Collections.ObjectModel;
using System.Runtime.InteropServices;
using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;
using Microsoft.UI.Xaml.Media.Imaging;
using Microsoft.UI.Xaml.Shapes;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage;
using Windows.Storage.Pickers;
using Windows.System;
using Windows.UI.ViewManagement;

namespace ToneKeep;

public sealed partial class MainWindow : Window
{
    const string PlayGlyph = "\uE768", PauseGlyph = "\uE769", MusicGlyph = "\uEC4F";
    readonly NativeEngine engine;
    readonly DispatcherTimer timer = new() { Interval = TimeSpan.FromMilliseconds(225) };
    readonly DispatcherTimer scrubTimer = new() { Interval = TimeSpan.FromMilliseconds(110) };
    readonly DispatcherTimer saveTimer = new() { Interval = TimeSpan.FromSeconds(5) };
    readonly Dictionary<string, Button> navigation = new();
    readonly List<(string Page, Group? Group)> history = [];
    readonly List<FrameworkElement> railLabels = [];
    int historyIndex = -1;
    bool? railExpanded;
    Button? newPlaylistButton;
    readonly List<Task> pending = [];
    readonly List<CancellationTokenSource> activeOperations = [];
    readonly Dictionary<(string,int), WeakReference<BitmapImage>> images = new();
    static MainWindow? active;
    readonly UISettings uiSettings = new();
    readonly AccessibilitySettings accessibility = new();
    Settings settings;
    Playback? playback;
    string page = "Home";
    bool updating, ready, sidebar = true, closing, closeApproved, showLyric = true, mini;
    string artPath = "";
    long jobsRevision = -1;
    long previousTrack, previousSerial=-1;
    Windows.Graphics.SizeInt32 fullSize;
    ContentDialog? dialog;
    readonly nint hwnd;
    double lastScrub = -1;
    bool lastPlaying, scrubbing;
    int lastRepeat=-1;
    bool lastShuffle, lastFavorite;
    string lastError = "";
    const string UriHttp = "https";

    [DllImport("shell32.dll", CharSet=CharSet.Unicode)]
    static extern int SetCurrentProcessExplicitAppUserModelID(string appId);

    [DllImport("user32.dll")]
    static extern uint GetDpiForWindow(nint window);

    public MainWindow()
    {
        SetCurrentProcessExplicitAppUserModelID("ToneKeep.Windows");
        InitializeComponent();
        active = this;
        Title = "ToneKeep";
        hwnd = WinRT.Interop.WindowNative.GetWindowHandle(this);
        AppWindow.SetIcon(System.IO.Path.Combine(AppContext.BaseDirectory,"ToneKeep.ico"));
        ExtendsContentIntoTitleBar = true;
        SetTitleBar(TitleStrip);
        double dpiScale = Math.Max(96, GetDpiForWindow(hwnd)) / 96.0;
        AppWindow.Resize(new Windows.Graphics.SizeInt32((int)(1072 * dpiScale), (int)(708 * dpiScale)));
        try { SystemBackdrop = new MicaBackdrop(); }
        catch (Exception) { /* The window background is already themed. */ }
        if (AppWindow.Presenter is OverlappedPresenter presenter)
        {
            presenter.PreferredMinimumWidth = (int)(570 * dpiScale);
            presenter.PreferredMinimumHeight = (int)(470 * dpiScale);
        }
        engine = new NativeEngine(hwnd);
        settings = engine.Get<Settings>("settings");
        showRanges=engine.Get<string>("settingValue",new{key="show-range"})=="1";
        if(double.TryParse(engine.Get<string>("settingValue",new{key="lyric-font"}),System.Globalization.CultureInfo.InvariantCulture,out var savedFont))
            lyricFont=Math.Clamp(savedFont,14,44);
        ApplyTheme(settings.Theme);
        BuildPlaylistNav();
        ready = true;
        Shell.Loaded += (_,_) => { Adapt(Shell.ActualWidth); Guard(Tick); };
        Shell.ActualThemeChanged += (_,_) =>
        {
            ApplyCaption();
            UpdateRailSelection();
            SetGlyph(FavoriteButton,lastFavorite?"\uEB52":"\uEB51",lastFavorite);
            SetGlyph(ShuffleButton,"\uE8B1",lastShuffle);
            SetGlyph(RepeatButton,lastRepeat==2?"\uE8ED":"\uE8EE",lastRepeat>0);
            if(ready)Render(false);
        };
        AppWindow.Closing += OnClosing;
        timer.Tick += (_,_) => Guard(Tick);
        Seek.PointerEntered+=(_,_)=>scrubbing=true; Seek.PointerExited+=(_,_)=>scrubbing=false;
        scrubTimer.Tick += (_,_) =>
        {
            scrubTimer.Stop();
            if (lastScrub >= 0) { var position = lastScrub; lastScrub = -1; Guard(() => engine.Do("seek",new { position })); }
        };
        saveTimer.Tick += (_,_) => { if (playback?.Playing == true) Guard(() => engine.Do("remember")); };
        timer.Start();
        saveTimer.Start();
        playback=engine.Get<Playback>("state");
        Navigate(navigation.ContainsKey(settings.Screen) ? settings.Screen : "Home");
        var paths = Environment.GetCommandLineArgs().Skip(1).Where(p => File.Exists(p) || Directory.Exists(p)).ToArray();
        if (paths.Length > 0) Import(paths);
        Tick();
        AddShortcut(VirtualKey.Escape,VirtualKeyModifiers.None,()=>{if(fullLyrics){CloseLyricsFull();Render(false);}});
        AddShortcut(VirtualKey.Space, VirtualKeyModifiers.Control, () => Command("toggle"));
        AddShortcut(VirtualKey.M, VirtualKeyModifiers.Control, () => MiniClicked(this,new RoutedEventArgs()));
        AddShortcut(VirtualKey.Left, VirtualKeyModifiers.Control, () => Command("next",new{direction=-1}));
        AddShortcut(VirtualKey.Right, VirtualKeyModifiers.Control, () => Command("next",new{direction=1}));
        AddShortcut(VirtualKey.F, VirtualKeyModifiers.Control, () => FocusSearch(this, new RoutedEventArgs()));
        AddShortcut(VirtualKey.Left, VirtualKeyModifiers.Menu, () => MoveHistory(-1));
        AddShortcut(VirtualKey.Right, VirtualKeyModifiers.Menu, () => MoveHistory(1));
    }
    void AddShortcut(VirtualKey key,VirtualKeyModifiers modifiers,Action action)
    {
        var shortcut=new KeyboardAccelerator{Key=key,Modifiers=modifiers};
        shortcut.Invoked+=(_,e)=>{action();e.Handled=true;};
        Shell.KeyboardAccelerators.Add(shortcut);
    }
    async void OnClosing(AppWindow sender,AppWindowClosingEventArgs e)
    {
        if (closeApproved) return;
        e.Cancel=true;
        if (closing) return;
        closing=true;
        timer.Stop(); scrubTimer.Stop(); saveTimer.Stop();
        foreach (var operation in activeOperations.ToArray()) operation.Cancel();
        try { await Task.WhenAll(pending.ToArray()); } catch { /* Reported by the action while the window is open. */ }
        engine.Dispose();
        closeApproved=true;
        Close();
    }
    async Task<T> Work<T>(string action, Dictionary<string,object> args, CancellationTokenSource source)
    {
        activeOperations.Add(source);
        var task = engine.Work<T>(action,args,source.Token);
        pending.Add(task);
        try { return await task; }
        finally { activeOperations.Remove(source); pending.Remove(task); }
    }
    void Guard(Action action) { try { if (!closing) action(); } catch (Exception error) { Message(error.Message,InfoBarSeverity.Error); } }
    async void GuardAsync(Func<Task> action)
    {
        try { if(!closing) await action(); }
        catch(OperationCanceledException) {}
        catch(Exception error) { if(!closing)Message(error.Message,InfoBarSeverity.Error); }
    }
    void Message(string text,InfoBarSeverity severity=InfoBarSeverity.Informational)
    {
        Notice.Message=text; Notice.Severity=severity; Notice.IsOpen=!string.IsNullOrWhiteSpace(text);
    }
    void Command(string action,object? args=null) => Guard(()=>{engine.Do(action,args);Tick();});
    static string Time(double time) => $"{(int)Math.Max(0,time)/60}:{(int)Math.Max(0,time)%60:00}";
    static string AudioFormat(Track t)
    {
        var codec=t.Codec switch
        {
            "flac"=>"FLAC","mp3"=>"MP3","vorbis"=>"Ogg Vorbis","opus"=>"Opus","aac"=>"AAC",
            "alac"=>"Apple Lossless","wmav1" or "wmav2" or "wmapro"=>"Windows Media Audio",
            "ac3" or "eac3"=>"Dolby Digital",var c when c.StartsWith("pcm")=>"PCM",_=>""
        };
        return string.Join("  ·  ",new[]{codec,t.Rate>0?$"{t.Rate/1000.0:0.##} kHz":"",t.Channels switch {1=>"モノラル",2=>"ステレオ",>2=>$"{t.Channels} ch",_=>""}}.Where(s=>s.Length>0));
    }
    internal static FontIcon Icon(string glyph,double size=18) => new(){Glyph=glyph,FontSize=size};
    static TextBlock Text(string text,double size=14,bool bold=false) =>
        new(){Text=text,FontSize=size,FontWeight=bold?Microsoft.UI.Text.FontWeights.SemiBold:Microsoft.UI.Text.FontWeights.Normal};
    TextBlock Quiet(string text,double size=13)
    {
        var label=Text(text,size);label.Foreground=Brush("Quiet");return label;
    }
    SolidColorBrush Brush(string name)
    {
        var palette = Application.Current.Resources.MergedDictionaries.Last().ThemeDictionaries;
        var key = accessibility.HighContrast ? "HighContrast" : Shell.ActualTheme == ElementTheme.Dark ? "Dark" : "Light";
        return (SolidColorBrush)((ResourceDictionary)palette[key])[name + "Brush"];
    }
    void Fade(FrameworkElement element, float from = .58f, float to = 1, int milliseconds = 155)
    {
        if (!uiSettings.AnimationsEnabled) { element.Opacity = to; return; }
        element.Opacity = 1;
        var visual = ElementCompositionPreview.GetElementVisual(element);
        var animation = visual.Compositor.CreateScalarKeyFrameAnimation();
        animation.InsertKeyFrame(0, from);
        animation.InsertKeyFrame(1, to);
        animation.Duration = TimeSpan.FromMilliseconds(milliseconds);
        visual.StartAnimation("Opacity", animation);
    }
    Button ButtonFor(string label,Action action,string? glyph=null,bool primary=false)
    {
        var button=new Button{CornerRadius=new CornerRadius(8),MinHeight=35,Content=glyph==null?label:Icon(glyph,16)};
        if(glyph!=null){button.Style=(Style)Application.Current.Resources["IconButton"];ToolTipService.SetToolTip(button,label);}
        if(primary)button.Style=(Style)Application.Current.Resources["PrimaryAction"];
        AutomationProperties.SetName(button,label);
        button.Click+=(_,_)=>Guard(action);
        return button;
    }
    Button IconOnly(string glyph,string label,Action action)=>ButtonFor(label,action,glyph);
    static StackPanel Stack(double gap=10) => new(){Spacing=gap};
    static StackPanel Inline(double gap=8) => new(){Orientation=Orientation.Horizontal,Spacing=gap};
    static Border Panel(UIElement element,double radius=12) => new(){CornerRadius=new CornerRadius(radius),Child=element};
    static void SetColumn(Grid grid,FrameworkElement element,int column){Grid.SetColumn(element,column);grid.Children.Add(element);}
    static void SetRow(Grid grid,FrameworkElement element,int row){Grid.SetRow(element,row);grid.Children.Add(element);}
    static Grid Columns(params GridLength[] lengths)
    {
        var grid=new Grid{ColumnSpacing=14};
        foreach(var length in lengths)grid.ColumnDefinitions.Add(new ColumnDefinition{Width=length});
        return grid;
    }
    static Grid Rows(params GridLength[] lengths)
    {
        var grid=new Grid{RowSpacing=12};
        foreach(var length in lengths)grid.RowDefinitions.Add(new RowDefinition{Height=length});
        return grid;
    }
    static GridLength Star => new(1,GridUnitType.Star);
    static GridLength Auto => GridLength.Auto;
    StackPanel Heading(string title,string? subtitle=null)
    {
        var group=Stack(4);
        group.Children.Add(Text(title,32,true));
        if(subtitle!=null)group.Children.Add(Quiet(subtitle));
        return group;
    }
    FrameworkElement Scroller(UIElement content) => new ScrollViewer {Content=content,HorizontalScrollBarVisibility=ScrollBarVisibility.Disabled};
    internal static BitmapImage? Artwork(string? path,int size)
    {
        if(string.IsNullOrWhiteSpace(path))return null;
        Uri uri;
        if (Uri.TryCreate(path,UriKind.Absolute,out var remote) && remote.Scheme==UriHttp)
        {
            var host=remote.IdnHost;
            if(!(host=="i.ytimg.com"||host.EndsWith(".ytimg.com",StringComparison.Ordinal)||host.EndsWith(".sndcdn.com",StringComparison.Ordinal)))return null;
            uri=remote;
        }
        else { if(!File.Exists(path))return null;uri=new Uri(path); }
        var key=(path,size);
        var cache=active?.images;
        if(cache!=null && cache.TryGetValue(key,out var entry) && entry.TryGetTarget(out var existing))return existing;
        var bitmap=new BitmapImage{DecodePixelWidth=size,UriSource=uri};
        if(cache!=null){if(cache.Count>=256)cache.Clear();cache[key]=new(bitmap);}
        return bitmap;
    }
    Border Cover(string? source,double size)
    {
        var grid=new Grid();
        var artwork=Artwork(source,(int)(size*1.6));
        var fallback=Icon(MusicGlyph,Math.Min(48,size*.23));
        fallback.Foreground=Brush("Quiet");grid.Children.Add(fallback);
        if(artwork!=null)
        {
            fallback.Visibility=Visibility.Collapsed;
            var image=new Image{Source=artwork,Stretch=Stretch.UniformToFill};
            image.ImageFailed+=(_,_)=>fallback.Visibility=Visibility.Visible;
            grid.Children.Add(image);
        }
        var cover=Panel(grid,Math.Min(12,size/5));cover.Width=size;cover.Height=size;cover.Background=Brush("Card");
        return cover;
    }
    void ApplyTheme(string theme)
    {
        Shell.RequestedTheme=theme switch{"light"=>ElementTheme.Light,"dark"=>ElementTheme.Dark,_=>ElementTheme.Default};
        ApplyCaption();
    }
    void ApplyCaption()
    {
        var title=AppWindow.TitleBar;
        if(!AppWindowTitleBar.IsCustomizationSupported())return;
        title.ButtonBackgroundColor=Colors.Transparent;title.ButtonInactiveBackgroundColor=Colors.Transparent;
        title.ButtonForegroundColor=Shell.ActualTheme==ElementTheme.Dark?Colors.White:Colors.Black;
    }
    void ToggleSidebar(object sender,RoutedEventArgs e)
    {
        sidebar=!sidebar;
        Adapt(Shell.ActualWidth);
        if (page=="Now")LayoutNow(Shell.ActualWidth);
    }
    void OnResize(object sender,SizeChangedEventArgs e)
    {
        if(!ready)return;
        Adapt(e.NewSize.Width);
        if(page=="Now" && nowStage!=null)LayoutNow(e.NewSize.Width);
    }
    void Adapt(double width)
    {
        bool expanded=sidebar && width>=816;
        if (railExpanded != expanded)
        {
            railExpanded = expanded;
            Nav.Width = expanded ? 184 : 54;
            foreach (var (destination, button) in navigation)
                button.Height=destination.StartsWith("Playlist:")?27:expanded?32:28;
            foreach (var label in railLabels) label.Visibility = expanded ? Visibility.Visible : Visibility.Collapsed;
            if (newPlaylistButton != null) newPlaylistButton.Visibility = expanded ? Visibility.Visible : Visibility.Collapsed;
            if (Nav.IsLoaded) Fade(Nav, .79f, 1, 150);
        }
        bool condensed=width<840 || mini;
        bool compact=width<700 || mini;
        MorePlayer.Visibility=condensed?Visibility.Visible:Visibility.Collapsed;
        MiniButton.Visibility=condensed?Visibility.Collapsed:Visibility.Visible;
        foreach(var button in new[]{VolumeButton,LyricButton,QueueButton,NowButton})
            button.Visibility=compact?Visibility.Collapsed:Visibility.Visible;
        foreach(var item in new[]{OverflowVolume,OverflowLyrics,OverflowQueue,OverflowNow})
            item.Visibility=compact?Visibility.Visible:Visibility.Collapsed;
        FavoriteButton.Visibility=width>=650&&!mini?Visibility.Visible:Visibility.Collapsed;
        PlayerLayout.ColumnDefinitions[2].Width=compact?Auto:Star;
        if(mini){PlayerIdentity.Visibility=Visibility.Collapsed;PlayerLayout.ColumnDefinitions[0].Width=new GridLength(0);PlayerLayout.ColumnDefinitions[1].Width=Star;ShuffleButton.Visibility=RepeatButton.Visibility=Visibility.Collapsed;}
        else{PlayerIdentity.Visibility=ShuffleButton.Visibility=RepeatButton.Visibility=Visibility.Visible;PlayerLayout.ColumnDefinitions[0].Width=Star;PlayerLayout.ColumnDefinitions[1].Width=new GridLength(1.45,GridUnitType.Star);}
    }
    void BuildPlaylistNav()
    {
        navigation.Clear();
        railLabels.Clear();
        RailItems.Children.Clear();
        RailFooter.Children.Clear();

        Button Item(string label, string destination, string glyph)
        {
            var row=Inline(11);
            row.Children.Add(new Viewbox{Width=18,Height=17,Stretch=Stretch.None,Child=Icon(glyph,15)});
            var name=Text(label,13);
            name.VerticalAlignment=VerticalAlignment.Center;
            name.TextTrimming=TextTrimming.CharacterEllipsis;
            row.Children.Add(name);
            railLabels.Add(name);
            var button=ButtonFor(label,()=>Navigate(destination));
            button.ClearValue(Button.MinHeightProperty);
            button.Style=(Style)Application.Current.Resources["RailButton"];
            button.Content=row;
            ToolTipService.SetToolTip(button,label);
            navigation[destination]=button;
            return button;
        }
        void Add(string label,string destination,string glyph) => RailItems.Children.Add(Item(label,destination,glyph));
        void Section(string title)
        {
            var text=Quiet(title,11);
            text.Margin=new Thickness(10,12,0,3);
            railLabels.Add(text);
            RailItems.Children.Add(text);
        }

        Add("ホーム","Home","\uE80F");
        Add("検索","Find","\uE721");
        Section("ライブラリ");
        Add("曲","Songs",MusicGlyph);
        Add("アルバム","Albums","\uE93C");
        Add("アーティスト","Artists","\uE77B");
        Add("お気に入り","Favorites","\uEB51");
        Add("最近再生","Recent","\uE81C");
        var playlists=Columns(Star,Auto);
        playlists.ColumnSpacing=2;
        SetColumn(playlists,Item("プレイリスト","Playlists","\uE8FD"),0);
        newPlaylistButton=IconOnly("\uE710","プレイリストを作成",()=>GuardAsync(()=>NewPlaylist()));
        newPlaylistButton.Width=27;
        newPlaylistButton.Height=32;
        newPlaylistButton.ClearValue(Button.MinHeightProperty);
        SetColumn(playlists,newPlaylistButton,1);
        RailItems.Children.Add(playlists);
        foreach(var entry in engine.Get<System.Text.Json.JsonElement[][]>("playlists").Take(4))
        {
            var item=Item(entry[1].GetString()!,"Playlist:"+entry[0].GetInt64(),"\uE142");
            item.Height=27;
            railLabels.Add(item);
            RailItems.Children.Add(item);
        }
        Section("ツール");
        Add("音源取得","Search","\uE896");
        Add("キー変更","Pitch","\uE9D9");
        Add("処理一覧","Jobs","\uE9F5");
        RailFooter.Children.Add(Item("設定","Settings","\uE713"));
        railExpanded=null;
        Adapt(Shell.ActualWidth);
        UpdateRailSelection();
    }
    void UpdateRailSelection()
    {
        var selected=page switch { "AlbumDetail"=>"Albums","ArtistDetail"=>"Artists",_=>page };
        if(selected.StartsWith("Playlist:") && !navigation.ContainsKey(selected))selected="Playlists";
        foreach(var (key,item) in navigation)
        {
            bool current=key==selected;
            if(current)
            {
                item.Background=Brush("Selection");
                if(accessibility.HighContrast) item.Foreground=Brush("AccentInk");
                AutomationProperties.SetItemStatus(item,"選択中");
            }
            else
            {
                item.ClearValue(Button.BackgroundProperty);
                item.ClearValue(Button.ForegroundProperty);
                AutomationProperties.SetItemStatus(item,"");
            }
        }
    }
    void GoBack(object sender,RoutedEventArgs e)=>MoveHistory(-1);
    void GoForward(object sender,RoutedEventArgs e)=>MoveHistory(1);
    void FocusSearch(object sender,RoutedEventArgs e)
    {
        Guard(() =>
        {
            if(page!="Find")Navigate("Find");
            searchFocus?.Focus(FocusState.Keyboard);
        });
    }
    void MoveHistory(int step)
    {
        var target=historyIndex+step;
        if(target<0 || target>=history.Count)return;
        Guard(()=>
        {
            historyIndex=target;
            var entry=history[target];
            detailGroup=entry.Group;
            Navigate(entry.Page,false);
        });
    }
    void Navigate(string destination,bool remember=true)
    {
        if(!ready)return;
        if(destination!=page)
        {
            CloseLyricsFull();
            Notice.IsOpen=false;
            if(page=="Pitch"){ CancelPitch(); if(playback?.Studio==true)Command("studioEnd"); }
            if(page=="Search")CancelSearch();
        }
        var entry=(destination,destination is "AlbumDetail" or "ArtistDetail"?detailGroup:null);
        if(remember && (historyIndex<0 || history[historyIndex]!=entry))
        {
            history.RemoveRange(historyIndex+1,history.Count-historyIndex-1);
            history.Add(entry);
            if(history.Count>60)history.RemoveAt(0);
            historyIndex=history.Count-1;
        }
        page=destination;
        BackButton.IsEnabled=historyIndex>0;
        ForwardButton.IsEnabled=historyIndex<history.Count-1;
        UpdateRailSelection();
        if(navigation.ContainsKey(page) && !page.StartsWith("Playlist:"))
            engine.Do("setting",new{key="winui-screen",value=page});
        Render(true);
    }
    TextBox? searchFocus;
    void Render(bool animate)
    {
        if(closing || updating)return;
        searchFocus=null;
        currentLibraryList=null;
        nowStage=null;
        PageHost.Content=page switch
        {
            "Home"=>Home(),"Find" or "Songs" or "Favorites" or "Recent"=>Library(),
            "Albums"=>Groups(false),"Artists"=>Groups(true),"Playlists"=>Playlists(),
            "Search"=>SearchPage(),"Pitch"=>PitchPage(),"Jobs"=>JobsPage(),
            "Settings"=>SettingsPage(),"Now"=>NowPage(),"Queue"=>QueuePage(),
            _ when page.StartsWith("Playlist:")=>PlaylistPage(),
            _ when page is "AlbumDetail" or "ArtistDetail"=>GroupDetail(),
            _=>Home()
        };
        if(animate && PageHost.Content is FrameworkElement element)Fade(element);
    }
    void Tick()
    {
        var state=engine.Get<Playback>("state");
        playback=state;
        updating=true;
        try
        {
            bool present=state.Track!=null;
            if (present!=(Player.Visibility==Visibility.Visible))
            {
                Player.Visibility=present?Visibility.Visible:Visibility.Collapsed;
                if(present)Fade(Player,0,1,180);
            }
            if(state.Track is {} track)
            {
                var artist=string.IsNullOrWhiteSpace(track.Artist)?"アーティスト不明":track.Artist;
                if(PlayingTitle.Text!=track.Title)PlayingTitle.Text=track.Title;
                if(PlayingArtist.Text!=artist)PlayingArtist.Text=artist;
                if(CompactTitle.Text!=track.Title)CompactTitle.Text=track.Title;
                if(CompactArtist.Text!=artist)CompactArtist.Text=artist;
                if(artPath!=track.Art)
                {
                    artPath=track.Art;
                    PlayingArt.Source=CompactArt.Source=Artwork(track.Art,112);
                    Fade(PlayingArt,.45f,1,160);
                    Fade(CompactArt,.45f,1,160);
                }
                PlayingPlaceholder.Visibility=PlayingArt.Source!=null?Visibility.Collapsed:Visibility.Visible;
                Seek.Maximum=Math.Max(1,track.Duration);
                if(lastScrub<0 && !scrubbing)Seek.Value=Math.Clamp(state.Position,0,Seek.Maximum);
                Elapsed.Text=Time(lastScrub>=0?lastScrub:state.Position);
                Duration.Text=Time(track.Duration);
                if(lastFavorite!=track.Favorite){lastFavorite=track.Favorite;SetGlyph(FavoriteButton,track.Favorite?"\uEB52":"\uEB51",track.Favorite);}
                FavoriteButton.IsEnabled=LyricButton.IsEnabled=OverflowLyrics.IsEnabled=track.Id>0;
                bool changedSong=previousTrack!=track.Id;
                bool changedQueueEntry=previousSerial!=state.Serial;
                previousTrack=track.Id;
                previousSerial=state.Serial;
                if((page=="Now" && changedSong) || (page=="Queue" && changedQueueEntry))
                {
                    if(page=="Queue" && queueDragging)queueRefreshPending=true;
                    else
                    {
                        string target=page;
                        DispatcherQueue.TryEnqueue(()=>Guard(()=>{if(page==target)Render(false);}));
                    }
                }
            }
            if(lastPlaying!=state.Playing || PlayPause.Content is not FontIcon)
            {
                lastPlaying=state.Playing;
                AutomationProperties.SetName(PlayPause,state.Playing?"一時停止":"再生");
                ((FontIcon)PlayPause.Content).Glyph=state.Playing?PauseGlyph:PlayGlyph;
                Fade((FontIcon)PlayPause.Content,.6f,1,120);
            }
            if(lastShuffle!=state.Shuffle){lastShuffle=state.Shuffle;SetGlyph(ShuffleButton,"\uE8B1",state.Shuffle);}
            if(lastRepeat!=state.Repeat){lastRepeat=state.Repeat;SetGlyph(RepeatButton,state.Repeat==2?"\uE8ED":"\uE8EE",state.Repeat>0);}
            if(Math.Abs(Volume.Value-state.Volume*100)>.5)Volume.Value=state.Volume*100;
            if(state.Error.Length>0 && state.Error!=lastError)Message(state.Error,InfoBarSeverity.Error);
            lastError=state.Error;
        }
        finally { updating=false; }
        UpdateLyrics();
        UpdateWave();
        if(jobsRevision!=state.JobsRevision) {
            jobsRevision=state.JobsRevision;
            if(page=="Pitch"&&comparedTrack!=null){comparedRange=ReadRange(comparedTrack);PaintRange();}
            UpdateJobRows();
        }
    }
    void SetGlyph(Button target,string glyph,bool accent)
    {
        if(target.Content is not FontIcon icon || icon.Glyph!=glyph)target.Content=icon=Icon(glyph,16);
        if(accent)icon.Foreground=Brush("Accent");else icon.ClearValue(FontIcon.ForegroundProperty);
    }
    void SeekChanged(object sender,Microsoft.UI.Xaml.Controls.Primitives.RangeBaseValueChangedEventArgs e)
    {
        if(!ready || updating || playback?.Track==null)return;
        lastScrub=e.NewValue; Elapsed.Text=Time(e.NewValue);
        ToolTipService.SetToolTip(Seek,Time(e.NewValue));
        scrubTimer.Stop();scrubTimer.Start();
    }
    void VolumeChanged(object sender,Microsoft.UI.Xaml.Controls.Primitives.RangeBaseValueChangedEventArgs e)
    { if(ready&&!updating)Command("volume",new{value=e.NewValue/100}); }
    void PlayClicked(object sender,RoutedEventArgs e)=>Command("toggle");
    void PreviousClicked(object sender,RoutedEventArgs e)=>Command("next",new{direction=-1});
    void NextClicked(object sender,RoutedEventArgs e)=>Command("next",new{direction=1});
    void ShuffleClicked(object sender,RoutedEventArgs e)=>Command("shuffle");
    void RepeatClicked(object sender,RoutedEventArgs e)=>Command("repeat");
    void FavoriteCurrent(object sender,RoutedEventArgs e){if(playback?.Track is {Id:>0} t)Favorite(t);}
    void QueueClicked(object sender,RoutedEventArgs e)=>Navigate(page=="Queue"?"Home":"Queue");
    void NowClicked(object sender,RoutedEventArgs e)=>Navigate(page=="Now"?"Home":"Now");
    void LyricsClicked(object sender,RoutedEventArgs e)
    {
        if(playback?.Track is not {Id:>0})return;
        if(fullLyrics)CloseLyricsFull();
        showLyric=true;
        Navigate("Now");
    }
    void VolumeMenuClicked(object sender,RoutedEventArgs e)
    {
        var flyout=new Flyout();
        var slider=new Slider{Width=150,Maximum=100,Value=Volume.Value};
        AutomationProperties.SetName(slider,"音量");
        slider.ValueChanged+=(_,args)=>Command("volume",new{value=args.NewValue/100});
        flyout.Content=slider;flyout.ShowAt(MorePlayer);
    }
    void MiniClicked(object sender,RoutedEventArgs e)
    {
        CloseLyricsFull();
        if(!mini)
        {
            fullSize=AppWindow.Size;
            mini=true;CaptionRow.Height=new GridLength(0);CompactHeader.Visibility=Visibility.Visible;
            Caption.Visibility=Visibility.Collapsed;BodyGrid.Visibility=Visibility.Collapsed;
            var presenter=CompactOverlayPresenter.Create();
            presenter.InitialSize=CompactOverlaySize.Medium;
            AppWindow.SetPresenter(presenter);
        }
        else
        {
            mini=false;CaptionRow.Height=new GridLength(48);CompactHeader.Visibility=Visibility.Collapsed;
            Caption.Visibility=Visibility.Visible;BodyGrid.Visibility=Visibility.Visible;
            AppWindow.SetPresenter(AppWindowPresenterKind.Default);AppWindow.Resize(fullSize);
        }
        Adapt(Shell.ActualWidth);
    }
    void OnDragOver(object sender,DragEventArgs e)
    {
        if(e.DataView.Contains(StandardDataFormats.StorageItems))e.AcceptedOperation=DataPackageOperation.Copy;
    }
    async void OnDrop(object sender,DragEventArgs e)
    {
        try
        {
            var items=await e.DataView.GetStorageItemsAsync();
            if(page=="Pitch" && items.FirstOrDefault() is StorageFile file) await LoadWave(file.Path);
            else Import(items.Select(i=>i.Path).Where(p=>p.Length>0).ToArray());
        }catch(Exception error){Message(error.Message,InfoBarSeverity.Error);}
    }
    void Import(string[] paths)
    {
        if(paths.Length==0)return;
        Command("import",new{paths});Message("ライブラリに追加しています。");
    }
    FileOpenPicker Picker(params string[] extensions)
    {
        var picker=new FileOpenPicker();
        foreach(var extension in extensions)picker.FileTypeFilter.Add(extension);
        WinRT.Interop.InitializeWithWindow.Initialize(picker,hwnd);
        return picker;
    }
    async Task PickTracks()
    {
        var files=await Picker(".wav",".flac",".mp3",".m4a",".aac",".opus",".ogg",".wma",".aiff",".webm",".mp4").PickMultipleFilesAsync();
        Import(files.Select(file=>file.Path).ToArray());
    }
    async Task PickFolder(bool destination=false)
    {
        var picker=new FolderPicker();picker.FileTypeFilter.Add("*");
        WinRT.Interop.InitializeWithWindow.Initialize(picker,hwnd);
        if(await picker.PickSingleFolderAsync() is not {} folder)return;
        if(destination){engine.Do("setting",new{key="destination",value=folder.Path});settings=engine.Get<Settings>("settings");Render(false);}
        else Import([folder.Path]);
    }
}
