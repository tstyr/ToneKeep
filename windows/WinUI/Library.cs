// SPDX-License-Identifier: GPL-3.0-or-later
using System.Collections.ObjectModel;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;
using Microsoft.UI.Xaml.Media;
using System.Diagnostics;
using System.Text.Json;
using Windows.Storage.Pickers;

namespace ToneKeep;

public sealed partial class MainWindow
{
    DataTemplate MusicTemplate => (DataTemplate)Shell.Resources["MusicTemplate"];
    Style StretchItems => (Style)Shell.Resources["StretchItems"];
    int sort;
    ListView? currentLibraryList;
    string localSearch="";

    Track[] Tracks(int view=4,string query="",int sort=0,long playlist=0)
        => engine.Get<Track[]>("tracks",new{view,query,sort,playlist});
    ListView MusicList(IEnumerable<Row> rows,bool multiselect=false)
    {
        var list=new ListView {ItemsSource=rows,SelectionMode=multiselect?ListViewSelectionMode.Multiple:ListViewSelectionMode.None,
            ItemTemplate=MusicTemplate,ItemContainerStyle=StretchItems};
        list.DoubleTapped+=(_,e)=>
        {
            if (!multiselect && e.OriginalSource is FrameworkElement { DataContext: Row row }) row.Action?.Invoke();
        };
        return list;
    }
    Row LibraryRow(Track track,Track[] collection)
    {
        var info=string.Join("  ·  ",new[]{track.Artist,track.Album}.Where(s=>!string.IsNullOrWhiteSpace(s)));
        if(showRanges&&ReadRange(track) is {} range)
            info+=(info.Length>0?"\n":"")+"音域 "+range.Span()+(range.Source.StartsWith("local-")?"（推定）":"");
        return new Row(track.Title,info,track.Art,Time(track.Duration),PlayGlyph,"再生",
            ()=>PlayFrom(track,collection),()=>TrackMenu(track,collection));
    }
    void PlayFrom(Track track,Track[] collection) => Command("play",new{id=track.Id,queue=collection.Select(t=>t.Id).ToArray()});
    void Favorite(Track track)
    {
        Command("favorite",new{id=track.Id});
        if(page is "Favorites" or "Home" or "Now")Render(false);
    }
    MenuFlyoutItem MenuItem(string text,Action action,string? glyph=null)
    {
        var item=new MenuFlyoutItem{Text=text,Icon=glyph==null?null:Icon(glyph,15)};
        item.Click+=(_,_)=>Guard(action);return item;
    }
    MenuFlyout TrackMenu(Track track,Track[] collection,long playlist=0)
    {
        var menu=new MenuFlyout();
        menu.Items.Add(MenuItem("再生",()=>PlayFrom(track,collection),PlayGlyph));
        menu.Items.Add(MenuItem("次に再生",()=>Command("queueNext",new{id=track.Id}),"\uE8FD"));
        menu.Items.Add(MenuItem(track.Favorite?"お気に入りから外す":"お気に入りに追加",()=>Favorite(track),"\uEB51"));
        var playlists=new MenuFlyoutSubItem{Text="プレイリストに追加"};
        foreach(var entry in engine.Get<JsonElement[][]>("playlists")){
            var id=entry[0].GetInt64();
            playlists.Items.Add(MenuItem(entry[1].GetString()!,()=>Command("playlistAdd",new{playlist=id,id=track.Id})));
        }
        playlists.Items.Add(MenuItem("新規プレイリスト",()=>GuardAsync(()=>NewPlaylist(track.Id))));
        menu.Items.Add(playlists);
        if(playlist!=0)menu.Items.Add(MenuItem("プレイリストから外す",()=>{
            Command("playlistRemove",new{playlist,id=track.Id});Render(false);
        }));
        menu.Items.Add(new MenuFlyoutSeparator());
        menu.Items.Add(MenuItem("キーを変更",()=>{Navigate("Pitch");GuardAsync(()=>LoadWave(track.Path,track.Id));},"\uE9D9"));
        menu.Items.Add(MenuItem("曲の情報を編集",()=>GuardAsync(()=>EditTrack(track)),"\uE70F"));
        menu.Items.Add(MenuItem("画像を設定",()=>GuardAsync(async()=>{
            if(await Picker(".jpg",".jpeg",".png",".webp",".bmp").PickSingleFileAsync() is {} file){
                Command("edit",new{id=track.Id,artPath=file.Path});Render(false);
            }
        })));
        menu.Items.Add(MenuItem("歌詞の取得・編集",()=>GuardAsync(()=>OpenLyricsSettings(track))));
        menu.Items.Add(MenuItem("音域情報",()=>GuardAsync(()=>OpenRange(track))));
        menu.Items.Add(MenuItem("エクスプローラーで表示",()=>Reveal(track.Path),"\uE838"));
        menu.Items.Add(MenuItem("ライブラリから外す",()=>GuardAsync(async()=>{
            if(await Confirm("ライブラリから外しますか？",track.Title+" はライブラリから外れます。音声ファイルは残ります。","外す")){
                Command("remove",new{id=track.Id});Render(false);
            }
        })));
        return menu;
    }
    async Task<bool> PickLyrics(Track track)
    {
        if(await Picker(".lrc",".txt").PickSingleFileAsync() is not {} file)return false;
        var info=new FileInfo(file.Path);
        if(info.Length>1024*1024)throw new IOException("歌詞ファイルは1MBまでです。");
        var content=await File.ReadAllTextAsync(file.Path,new System.Text.UTF8Encoding(false,true));
        SaveLyrics(track,new LyricDocument(content,"",0,"ローカル歌詞ファイル"));
        return true;
    }
    static void Reveal(string path)
    {
        var info=new ProcessStartInfo("explorer.exe"){UseShellExecute=false};
        info.ArgumentList.Add("/select,"+path);
        Process.Start(info);
    }
    async Task<bool> Confirm(string title,string message,string action)
    {
        var note=Text(message);note.TextWrapping=TextWrapping.Wrap;
        return await Dialog(title,note,action)==ContentDialogResult.Primary;
    }
    async Task<ContentDialogResult> Dialog(string title,object content,string? primary)
    {
        if(dialog!=null)return ContentDialogResult.None;
        dialog=new ContentDialog{Title=title,Content=content,PrimaryButtonText=primary??"",CloseButtonText=primary==null?"閉じる":"キャンセル",
            DefaultButton=primary==null?ContentDialogButton.Close:ContentDialogButton.Primary,XamlRoot=Shell.XamlRoot,RequestedTheme=Shell.RequestedTheme};
        try{return await dialog.ShowAsync();}finally{dialog=null;}
    }
    async Task EditTrack(Track t)
    {
        var title=new TextBox{Header="曲名",Text=t.Title,MaxLength=1024};
        var artist=new TextBox{Header="アーティスト",Text=t.Artist,MaxLength=1024};
        var album=new TextBox{Header="アルバム",Text=t.Album,MaxLength=1024};
        var form=Stack();form.Children.Add(title);form.Children.Add(artist);form.Children.Add(album);
        if(await Dialog("曲の情報",form,"保存")!=ContentDialogResult.Primary||string.IsNullOrWhiteSpace(title.Text))return;
        Command("edit",new{id=t.Id,title=title.Text.Trim(),artist=artist.Text.Trim(),album=album.Text.Trim()});
        Render(false);
    }
    StackPanel AddButtons()
    {
        var actions=Inline(8);
        actions.Children.Add(ButtonFor("フォルダーを追加",()=>GuardAsync(()=>PickFolder()),"\uE8B7"));
        actions.Children.Add(ButtonFor("曲を追加",()=>GuardAsync(PickTracks),primary:true));
        return actions;
    }
    Grid PageGrid(FrameworkElement header, FrameworkElement body)
    {
        var grid=Rows(Auto,Star);grid.Margin=new Thickness(34,23,34,20);
        SetRow(grid,header,0);SetRow(grid,body,1);
        return grid;
    }
    Grid WithActions(FrameworkElement heading,FrameworkElement actions)
    {
        var layout=Columns(Star,Auto);
        SetColumn(layout,heading,0);SetColumn(layout,actions,1);return layout;
    }
    FrameworkElement Empty(string glyph,string title,string? detail=null,UIElement? action=null)
    {
        var content=Stack(10);content.Margin=new Thickness(20,46,20,24);
        content.HorizontalAlignment=HorizontalAlignment.Center;
        var icon=Icon(glyph,34);icon.Foreground=Brush("Quiet");content.Children.Add(icon);
        var head=Text(title,21,true);head.TextAlignment=TextAlignment.Center;content.Children.Add(head);
        if(detail!=null){var note=Quiet(detail);note.TextAlignment=TextAlignment.Center;note.TextWrapping=TextWrapping.Wrap;content.Children.Add(note);}
        if(action is FrameworkElement element){element.HorizontalAlignment=HorizontalAlignment.Center;content.Children.Add(action);}
        return content;
    }
    FrameworkElement Library()
    {
        int view=page=="Favorites"?5:page=="Recent"?1:4;
        bool find=page=="Find";
        var title=page switch { "Find"=>"検索","Favorites"=>"お気に入り","Recent"=>"最近再生した曲",_=>"曲" };
        var header=Stack(13);
        header.Children.Add(find?Heading(title):WithActions(Heading(title),AddButtons()));
        var filter=Columns(Star,Auto);
        var search=new TextBox {PlaceholderText="曲名、アーティスト、アルバムを検索",MaxLength=512,Text=find?localSearch:"",HorizontalAlignment=HorizontalAlignment.Stretch,
            Style=(Style)Application.Current.Resources["RoundedInput"]};
        AutomationProperties.SetName(search,"ライブラリを検索"); searchFocus=search;
        var sortBox=new ComboBox{ItemsSource=new[]{"標準","アーティスト","アルバム","再生時間","再生回数"},SelectedIndex=sort,MinWidth=124};
        AutomationProperties.SetName(sortBox,"並び順");
        SetColumn(filter,search,0);SetColumn(filter,sortBox,1);
        header.Children.Add(filter);
        var list=MusicList([]);
        currentLibraryList=list;
        var body=new Grid();body.Children.Add(list);
        var empty=Empty(MusicGlyph,"曲が見つかりません");body.Children.Add(empty);
        void Load()
        {
            var tracks=Tracks(view,search.Text,sort);
            list.ItemsSource=tracks.Select(t=>LibraryRow(t,tracks)).ToArray();
            empty.Visibility=tracks.Length==0?Visibility.Visible:Visibility.Collapsed;
        }
        var delay=DispatcherQueue.CreateTimer();
        delay.Interval=TimeSpan.FromMilliseconds(145);
        delay.IsRepeating=false;
        delay.Tick+=(_,_)=>{if(list==currentLibraryList)Guard(Load);};
        search.TextChanged+=(_,_)=>{
            if(find)localSearch=search.Text;
            delay.Stop();
            delay.Start();
        };
        search.KeyDown+=(_,e)=>{
            if(e.Key!=Windows.System.VirtualKey.Enter)return;
            e.Handled=true;
            delay.Stop();
            Guard(Load);
        };
        list.Unloaded+=(_,_)=>delay.Stop();
        sortBox.SelectionChanged+=(_,_)=>{sort=Math.Max(0,sortBox.SelectedIndex);Guard(Load);};
        Load();return PageGrid(header,body);
    }
    async Task NewPlaylist(long initial=0)
    {
        var name=new TextBox{Header="名前",MaxLength=128,PlaceholderText="プレイリスト名"};
        if(await Dialog("新規プレイリスト",name,"作成")!=ContentDialogResult.Primary||string.IsNullOrWhiteSpace(name.Text))return;
        long id=engine.Get<long>("playlistNew",new{name=name.Text.Trim()});
        if(initial>0)engine.Do("playlistAdd",new{playlist=id,id=initial});
        BuildPlaylistNav();Navigate("Playlist:"+id);
    }
    async Task ImportPlaylist(long playlist=0)
    {
        if(await Picker(".m3u8",".m3u").PickSingleFileAsync() is not {} file)return;
        var id=engine.Get<long>("playlistImport",new{path=file.Path,playlist});
        BuildPlaylistNav();Navigate("Playlist:"+id);
    }
    async Task ExportPlaylist(long playlist)
    {
        var picker=new FileSavePicker{SuggestedFileName="ToneKeep"};
        picker.FileTypeChoices.Add("M3U8",new[]{".m3u8"});
        WinRT.Interop.InitializeWithWindow.Initialize(picker,hwnd);
        if(await picker.PickSaveFileAsync() is {} file)engine.Do("playlistExport",new{path=file.Path,playlist});
    }
    FrameworkElement Playlists()
    {
        var actions=Inline();actions.Children.Add(ButtonFor("M3U8を読み込む",()=>GuardAsync(()=>ImportPlaylist())));
        actions.Children.Add(ButtonFor("新規",()=>GuardAsync(()=>NewPlaylist()),primary:true));
        var entries=engine.Get<JsonElement[][]>("playlists");
        var list=MusicList(entries.Select(p=>
        {
            var id=p[0].GetInt64();return new Row(p[1].GetString()!,"","","","\uE76C","開く",()=>Navigate("Playlist:"+id));
        }).ToArray());
        return PageGrid(WithActions(Heading("プレイリスト"),actions),entries.Length==0?Empty("\uE8FD","プレイリストがありません"):list);
    }
    FrameworkElement PlaylistPage()
    {
        if(!long.TryParse(page["Playlist:".Length..],out long id))return Playlists();
        var entry=engine.Get<JsonElement[][]>("playlists").FirstOrDefault(p=>p[0].GetInt64()==id);
        if(entry==null)return Playlists();
        var actions=Inline();actions.Children.Add(ButtonFor("M3U8に保存",()=>GuardAsync(()=>ExportPlaylist(id))));
        actions.Children.Add(ButtonFor("M3U8を読み込む",()=>GuardAsync(()=>ImportPlaylist(id))));
        var tracks=Tracks(6,playlist:id);
        return PageGrid(WithActions(Heading(entry[1].GetString()!,$"{tracks.Length} 曲"),actions),
            tracks.Length==0?Empty("\uE8FD","まだ曲がありません","曲のメニューから追加できます。"):
                MusicList(tracks.Select(t=>LibraryRow(t,tracks) with {Menu=()=>TrackMenu(t,tracks,id)}).ToArray()));
    }
    bool queueDragging, queueRefreshPending;
    FrameworkElement QueuePage()
    {
        var tracks=engine.Get<Track[]>("queue");
        var header=Heading("再生キュー");
        if(tracks.Length==0)return PageGrid(header,Empty("\\uE8FD","キューは空です"));

        var trackForRow=new Dictionary<Row,Track>(ReferenceEqualityComparer.Instance);
        var rows=new ObservableCollection<Row>();
        foreach(var track in tracks)
        {
            var row=new Row(track.Title,track.Current?"再生中  ·  "+track.Artist:track.Artist,track.Art,
                Time(track.Duration),PlayGlyph,"再生",()=>{Command("queuePlay",new{index=track.Index});Render(false);},()=>{
                var menu=new MenuFlyout();
                foreach(var (label,direction) in new[]{("上へ移動",-1),("下へ移動",1),("キューから外す",0)})
                    menu.Items.Add(MenuItem(label,()=>{Command("queueEdit",new{index=track.Index,direction});Render(false);}));
                return menu;
            });
            trackForRow.Add(row,track);
            rows.Add(row);
        }
        var list=MusicList([]);
        list.ItemsSource=rows;
        list.CanDragItems=true;
        list.CanReorderItems=true;
        list.AllowDrop=true;
        list.DragItemsStarting+=(_,_)=>{queueDragging=true;queueRefreshPending=false;};
        list.DragItemsCompleted+=(_,e)=>
        {
            queueDragging=false;
            if(page!="Queue")return;
            if(e.DropResult==Windows.ApplicationModel.DataTransfer.DataPackageOperation.Move)
            {
                var changed=rows.Select(row=>trackForRow[row]).ToArray();
                if(!changed.Select(track=>track.Index).SequenceEqual(tracks.Select(track=>track.Index)))
                {
                    Command("queueReorder",new{order=changed.Select(track=>track.Index),ids=changed.Select(track=>track.Id)});
                    queueRefreshPending=true;
                }
            }
            if(queueRefreshPending)Render(false);
            queueRefreshPending=false;
        };
        list.Unloaded+=(_,_)=>queueDragging=false;
        return PageGrid(header,list);
    }
}
