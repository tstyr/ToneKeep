// SPDX-License-Identifier: GPL-3.0-or-later
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace ToneKeep;

public sealed partial class MusicRow : UserControl
{
    Row? model;
    bool pointer, focus;
    void UpdateActions()
    {
        // Keep saved status recognizable and keep invisible-but-focusable controls legible.
        Primary.Opacity=pointer||focus||model?.Action==null?1:.64;
        More.Opacity=pointer||focus?1:.52;
    }
    public MusicRow()
    {
        InitializeComponent();
        PointerEntered+=(_,_)=>{pointer=true;UpdateActions();};
        PointerExited+=(_,_)=>{pointer=false;UpdateActions();};
        GotFocus+=(_,_)=>{focus=true;UpdateActions();};
        LostFocus+=(_,_)=>{focus=false;UpdateActions();};
        Art.ImageFailed+=(_,_)=>ArtPlaceholder.Visibility=Visibility.Visible;
        DataContextChanged += (_, e) =>
        {
            model = e.NewValue as Row;
            Art.Source = null;
            if (model is not { } row) return;
            Title.Text = row.Title;
            Artist.Text = row.Subtitle;
            Length.Text = row.Length;
            Art.Source = MainWindow.Artwork(row.Art, 100);
            ArtPlaceholder.Visibility=Art.Source==null?Visibility.Visible:Visibility.Collapsed;
            Primary.Content = MainWindow.Icon(row.Glyph,16);
            AutomationProperties.SetName(Primary, row.ActionLabel + " " + row.Title);
            ToolTipService.SetToolTip(Primary,row.ActionLabel);
            Primary.IsEnabled = row.Action != null;
            More.Visibility = row.Menu != null ? Visibility.Visible : Visibility.Collapsed;
            UpdateActions();
        };
    }
    void OnPrimary(object sender,RoutedEventArgs e) => model?.Action?.Invoke();
    void OnMore(object sender,RoutedEventArgs e) => model?.Menu?.Invoke().ShowAt(More);
}

public record Row(string Title,string Subtitle,string Art,string Length,string Glyph,string ActionLabel,
                  Action? Action,Func<MenuFlyout>? Menu = null, Download? Download = null)
{
    public override string ToString() => Title;
}
