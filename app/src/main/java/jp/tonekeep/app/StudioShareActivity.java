package jp.tonekeep.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/** Accepts the URI grant from Android Sharesheet, then delegates to the local Studio UI. */
public final class StudioShareActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent share = getIntent();
        String mime = share.getType();
        if (Intent.ACTION_SEND.equals(share.getAction()) && mime != null && mime.startsWith("audio/")) {
            @SuppressWarnings("deprecation") Uri uri = share.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri == null && share.getClipData() != null) uri = share.getClipData().getItemAt(0).getUri();
            if (uri != null && "content".equals(uri.getScheme())) {
                Intent studio = new Intent(this, StudioActivity.class).setAction(Intent.ACTION_SEND).setType(mime)
                        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                studio.setClipData(ClipData.newRawUri("Audio", uri));
                startActivity(studio);
            }
        }
        finish();
    }
}
