using Microsoft.UI.Xaml;

namespace ToneKeep;

public partial class App : Application
{
    MainWindow? window;

    public App()
    {
        InitializeComponent();
        UnhandledException += (_, e) =>
        {
            var path = Environment.GetEnvironmentVariable("TONEKEEP_UI_DIAGNOSTICS");
            if (!string.IsNullOrWhiteSpace(path)) File.AppendAllText(path, e.Exception.ToString()+Environment.NewLine);
        };
    }

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        window = new MainWindow();
        window.Activate();
    }
}
