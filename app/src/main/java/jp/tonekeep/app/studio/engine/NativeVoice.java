package jp.tonekeep.app.studio.engine;

import java.io.IOException;

public final class NativeVoice {
    static { System.loadLibrary("tonekeep_studio"); }
    public interface Progress { boolean update(double fraction); }

    private NativeVoice() { }
    public static native void correct(String input, String output, String plan, int rate, int channels,
            boolean preserveFormants, Progress progress) throws IOException;

    public static native void render(String input, String output, int rate, int channels,
            double pitch, double tempo, int mode, double formants, Progress progress) throws IOException;
}
