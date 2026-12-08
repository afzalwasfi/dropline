package com.dropline.autodj;

import android.content.Context;
import android.view.View;
import android.webkit.WebView;

/**
 * WebView that always reports itself as visible to Chromium, so the page is
 * never treated as hidden (no background timer throttling) while the mixer
 * keeps playing with the app in the background.
 */
public class AudioWebView extends WebView {
    public AudioWebView(Context context) {
        super(context);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(View.VISIBLE);
    }
}
