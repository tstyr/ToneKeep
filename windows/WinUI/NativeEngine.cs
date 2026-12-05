// SPDX-License-Identifier: GPL-3.0-or-later
using System.Runtime.InteropServices;
using System.Text.Json;

namespace ToneKeep;

sealed class NativeEngine : IDisposable
{
    static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);
    nint handle;

    [DllImport("ToneKeepEngine.dll")] static extern nint tk_create(nint window, out nint error);
    [DllImport("ToneKeepEngine.dll")] static extern nint tk_call(nint engine,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string action, [MarshalAs(UnmanagedType.LPUTF8Str)] string arguments);
    [DllImport("ToneKeepEngine.dll")] static extern void tk_free(nint memory);
    [DllImport("ToneKeepEngine.dll")] static extern void tk_destroy(nint engine);

    public NativeEngine(nint window)
    {
        handle = tk_create(window, out var error);
        if (handle == 0)
        {
            using var failure = Read(error);
            throw new InvalidOperationException(failure.RootElement.GetProperty("error").GetString());
        }
    }
    static JsonDocument Read(nint pointer)
    {
        try { return JsonDocument.Parse(Marshal.PtrToStringUTF8(pointer) ?? throw new InvalidOperationException("エンジンに接続できません。")); }
        finally { if (pointer != 0) tk_free(pointer); }
    }
    public T Get<T>(string action, object? args = null)
    {
        using var reply = Read(tk_call(handle, action, JsonSerializer.Serialize(args ?? new { }, Json)));
        if (reply.RootElement.TryGetProperty("error", out var error)) throw new InvalidOperationException(error.GetString());
        return reply.RootElement.GetProperty("result").Deserialize<T>(Json)!;
    }
    public void Do(string action, object? args = null) => Get<JsonElement>(action, args);
    public async Task<T> Work<T>(string action, Dictionary<string, object> args, CancellationToken cancellation)
    {
        cancellation.ThrowIfCancellationRequested();
        var token = Guid.NewGuid().ToString("N");
        args["token"] = token;
        using var registration = cancellation.Register(() => Do("cancelOperation", new { token }));
        var result = await Task.Run(() => Get<T>(action,args));
        cancellation.ThrowIfCancellationRequested();
        return result;
    }
    public void Dispose()
    {
        var existing = Interlocked.Exchange(ref handle, 0);
        if (existing != 0) tk_destroy(existing);
    }
}

public record Track(long Id, string Path, string Title, string Artist, string Album, string Art,
    double Duration, bool Favorite, string Codec, int Rate, int Channels, int Index = 0, bool Current = false, long Plays = 0);
public record Playback(Track? Track, double Position, bool Playing, bool Loading, string Error,
    double Volume, bool Shuffle, int Repeat, long Serial, long JobsRevision, bool Studio, double StudioPosition);
public record Settings(string Theme, string Destination, string Root, string Screen, string Format);
public record Lyric(double Seconds, string Text);
public record WaveData(Track Track, float[] Peaks);
public record PreviewData(string Path, double Duration, double Start);
public record Download(string Title, string Artist, string Url, double Duration, string Site, string Thumbnail);
public record Job(long Id, string Kind, string Input, string Title, string State, double Progress, string Message, string Output);
