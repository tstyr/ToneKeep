package jp.tonekeep.app.studio.engine;

import java.io.IOException;

public final class NativeVoice {
    static { System.loadLibrary("tonekeep_studio"); }
    public interface Progress { boolean update(double fraction); }

    private NativeVoice() { }

    public static native void render(String input, String output, int rate, int channels,
            double pitch, double tempo, int mode, double formants, Progress progress) throws IOException;
}
