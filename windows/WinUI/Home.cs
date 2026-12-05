// SPDX-License-Identifier: GPL-3.0-or-later
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using System.Text.Json;

namespace ToneKeep;

public sealed partial class MainWindow
{
    internal record Group(string Name,string Subtitle,Track[] Tracks,string Art,bool Artist=false);
    Group? detailGroup;
    bool groupList;
    internal static MainWindow? Active=>active;

    FrameworkElement Home()
    {
        var added=Tracks(0);
        var root=Stack(19);
        root.Margin=new Thickness(34,17,34,29);
        root.Children.Add(WithActions(Heading("ホーム"),AddButtons()));
        if(added.Length==0)
        {
            root.Children.Add(Empty(MusicGlyph,"ライブラリは空です","曲やフォルダーをドロップして追加できます。"));
            return Scroller(root);
        }

        var albums=AlbumGroups(added).Take(4).ToArray();
        var albumShelf=Stack(8);
        albumShelf.Children.Add(ShelfHeading("最近追加したアルバム","Albums"));
        var tiles=new Grid();
        albumShelf.Children.Add(tiles);
        root.Children.Add(albumShelf);

        int lastSize=0, lastCount=0;
        void LayoutAlbums(double width)
        {
            if(width<100)return;
            int count=Math.Min(albums.Length,width>=900?4:3);
            int cap=(int)Math.Clamp(Shell.ActualHeight*.325,148,276);
            int size=Math.Min(cap,(int)((width-(count-1)*17)/count));
            tiles.ColumnSpacing=count==1?0:Math.Clamp((width-size*count)/(count-1),17,30);
            if(size==lastSize && count==lastCount)return;
            lastSize=size;
            lastCount=count;
            tiles.Children.Clear();
            tiles.ColumnDefinitions.Clear();
            for(int i=0;i<count;i++)
            {
                tiles.ColumnDefinitions.Add(new ColumnDefinition{Width=Auto});
                SetColumn(tiles,GroupCard(albums[i],size),i);
            }
        }
        albumShelf.SizeChanged+=(_,e)=>LayoutAlbums(e.NewSize.Width);
        LayoutAlbums(Math.Max(0,Shell.ActualWidth-Nav.Width-68));

        AddTrackShelf(root,"最近再生した曲","Recent",Tracks(1).Take(6).ToArray());
        AddTrackShelf(root,"お気に入り","Favorites",Tracks(5).Take(6).ToArray());
        AddTrackShelf(root,"よく聴く曲",null,Tracks(4,sort:4).Where(t=>t.Plays>0).Take(6).ToArray());

        var playlists=engine.Get<JsonElement[][]>("playlists");
        if(playlists.Length>0)
        {
            var section=Stack(7);
            section.Children.Add(ShelfHeading("プレイリスト","Playlists"));
            foreach(var entry in playlists.Take(6))
            {
                long id=entry[0].GetInt64();
                section.Children.Add(new MusicRow{DataContext=new Row(entry[1].GetString()!,"","","",
                    "\uE76C","開く",()=>Navigate("Playlist:"+id))});
            }
            root.Children.Add(section);
        }
        return Scroller(root);
    }
    FrameworkElement ShelfHeading(string title,string? destination)
    {
        var label=Text(title,21,true);
        label.VerticalAlignment=VerticalAlignment.Center;
        if(destination==null)return label;

        var link=ButtonFor("すべて見る",()=>Navigate(destination));
        link.FontSize=12;
        link.MinHeight=29;
        link.Padding=new Thickness(8,3,8,3);
        link.Background=new SolidColorBrush(Microsoft.UI.Colors.Transparent);
        link.BorderThickness=new Thickness(0);
        link.Foreground=Brush("Quiet");
        return WithActions(label,link);
    }
    void AddTrackShelf(StackPanel home,string title,string? destination,Track[] tracks)
    {
        if(tracks.Length==0)return;
        var shelf=Stack(5);
        shelf.Children.Add(ShelfHeading(title,destination));
        var songs=new Grid{ColumnSpacing=19};
        var rows=tracks.Select(t=>new MusicRow{DataContext=LibraryRow(t,tracks)}).ToArray();
        foreach(var row in rows)songs.Children.Add(row);
        int columns=0;
        void Layout(double width)
        {
            int count=width>=555?2:1;
            if(count==columns)return;
            columns=count;
            songs.ColumnDefinitions.Clear();
            songs.RowDefinitions.Clear();
            for(int i=0;i<count;i++)songs.ColumnDefinitions.Add(new ColumnDefinition{Width=Star});
            for(int i=0;i<(rows.Length+count-1)/count;i++)songs.RowDefinitions.Add(new RowDefinition{Height=Auto});
            for(int i=0;i<rows.Length;i++)
            {
                Grid.SetColumn(rows[i],i%count);
                Grid.SetRow(rows[i],i/count);
            }
        }
        Layout(Shell.ActualWidth-Nav.Width-68);
        shelf.SizeChanged+=(_,e)=>Layout(e.NewSize.Width);
        shelf.Children.Add(songs);
        home.Children.Add(shelf);
    }
    static IEnumerable<Group> AlbumGroups(IEnumerable<Track> tracks)
        => tracks.GroupBy(t=>(t.Album,t.Artist)).Select(g=>new Group(g.Key.Album.Length>0?g.Key.Album:"アルバム未設定",g.Key.Artist,
            g.ToArray(),g.FirstOrDefault(t=>t.Art.Length>0)?.Art??""));
    internal FrameworkElement GroupCard(Group group,double width)
    {
        var column=Stack(4);
        column.Width=width;
        var image=new Grid{Width=width,Height=width,Margin=new Thickness(0,0,0,4)};
        var open=new Button{Background=new SolidColorBrush(Microsoft.UI.Colors.Transparent),BorderThickness=new Thickness(0),
            Padding=new Thickness(0),CornerRadius=new CornerRadius(10),HorizontalAlignment=HorizontalAlignment.Stretch,
            VerticalAlignment=VerticalAlignment.Stretch,Content=Cover(group.Art,width)};
        AutomationProperties.SetName(open,group.Name+" を開く");
        open.Click+=(_,_)=>Guard(()=>{
            detailGroup=group;
            Navigate(group.Artist?"ArtistDetail":"AlbumDetail");
        });
        image.Children.Add(open);
        var play=IconOnly(PlayGlyph,group.Name+" を再生",()=>PlayFrom(group.Tracks[0],group.Tracks));
        play.Style=(Style)Application.Current.Resources["PlayButton"];
        play.ClearValue(Button.MinHeightProperty);
        play.HorizontalAlignment=HorizontalAlignment.Right;
        play.VerticalAlignment=VerticalAlignment.Bottom;
        play.Margin=new Thickness(0,0,11,11);
        play.Opacity=0;play.IsHitTestVisible=false;
        bool shown=false;
        void Show(bool visible)
        {
            if(visible==shown)return;
            shown=visible;
            play.IsHitTestVisible=visible;
            Fade(play,visible?0:1,visible?1:0,145);
        }
        image.PointerEntered+=(_,_)=>Show(true);
        image.PointerExited+=(_,_)=>Show(false);
        image.GotFocus+=(_,_)=>Show(true);
        image.LostFocus+=(_,_)=>Show(false);
        image.Children.Add(play);
        column.Children.Add(image);
        var name=Text(group.Name,14,true);name.TextTrimming=TextTrimming.CharacterEllipsis;column.Children.Add(name);
        if(group.Subtitle.Length>0)
        {
            var subtitle=Quiet(group.Subtitle,12);
            subtitle.TextTrimming=TextTrimming.CharacterEllipsis;
            column.Children.Add(subtitle);
        }
        return column;
    }
    FrameworkElement Groups(bool artists)
    {
        var tracks=Tracks(4);
        var groups=(artists?tracks.GroupBy(t=>t.Artist).Select(g=>new Group(g.Key.Length>0?g.Key:"アーティスト不明",$"{g.Count()} 曲",g.ToArray(),
            g.FirstOrDefault(t=>t.Art.Length>0)?.Art??"",true)):AlbumGroups(tracks))
            .OrderBy(g=>g.Name,StringComparer.CurrentCultureIgnoreCase).ToArray();
        var viewTools=Inline(5);
        viewTools.Children.Add(IconOnly(groupList?"\uECA5":"\uE8FD",groupList?"グリッド表示":"リスト表示",()=>{groupList=!groupList;Render(false);}));
        var title=WithActions(Heading(artists?"アーティスト":"アルバム",$"{groups.Length} 件"),viewTools);
        if(groups.Length==0)return PageGrid(title,Empty("\uE93C","表示できるアルバムやアーティストがありません"));
        if(groupList)return PageGrid(title,MusicList(groups.Select(g=>new Row(g.Name,g.Subtitle,g.Art,$"{g.Tracks.Length}曲","\uE76C","開く",()=>{
            detailGroup=g;Navigate(artists?"ArtistDetail":"AlbumDetail");
        })).ToArray()));
        var grid=new GridView{ItemsSource=groups,SelectionMode=ListViewSelectionMode.None,ItemTemplate=(DataTemplate)Shell.Resources["GroupTemplate"]};
        grid.ItemsPanel=(ItemsPanelTemplate)Shell.Resources["AlbumPanel"];
        return PageGrid(title,grid);
    }
    FrameworkElement GroupDetail()
    {
        if(detailGroup is not {} group)return Library();
        var header=Stack();
        header.Children.Add(IconOnly("\uE72B","戻る",()=>Navigate(group.Artist?"Artists":"Albums")));
        var data=Columns(Auto,Star);SetColumn(data,Cover(group.Art,108),0);
        var copy=Stack(5);copy.VerticalAlignment=VerticalAlignment.Center;copy.Children.Add(Heading(group.Name,group.Subtitle));
        copy.Children.Add(ButtonFor("再生",()=>PlayFrom(group.Tracks[0],group.Tracks),primary:true));SetColumn(data,copy,1);
        header.Children.Add(data);
        return PageGrid(header,MusicList(group.Tracks.Select(t=>LibraryRow(t,group.Tracks)).ToArray()));
    }
}

public sealed class GroupTile : ContentControl
{
    public GroupTile()
    {
        DataContextChanged+=(_,e)=>
        {
            if(e.NewValue is MainWindow.Group group && MainWindow.Active is {} window)
                Content=window.GroupCard(group,153);
        };
    }
}
