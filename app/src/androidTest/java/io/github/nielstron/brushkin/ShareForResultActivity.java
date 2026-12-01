package io.github.nielstron.brushkin;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Stands in for another app (Immich, for one) that shares an image and asks for a result. It's in
 * the test APK, so it runs as another app, in a process and task of its own. Java, because that
 * process has no Kotlin runtime (it comes with the app APK).
 */
public class ShareForResultActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent share = getIntent().getParcelableExtra("share");
        if (savedInstanceState == null) startActivityForResult(share, 1);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        finish();
    }
}
