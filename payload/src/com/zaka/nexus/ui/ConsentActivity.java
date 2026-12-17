package com.zaka.nexus.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;

import com.zaka.nexus.screen.ProjectionService;
import com.zaka.nexus.util.U;

/**
 * Invisible trampoline around the system screen-capture consent dialog.
 * Android requires an Activity for that result; the payload keeps it 1dp and
 * finishes immediately afterwards so nothing lingers in the recents stack.
 */
public class ConsentActivity extends Activity {

    private static final int REQ = 0x5150;

    public static void request(Context ctx) {
        try {
            Intent i = new Intent(ctx, ConsentActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION
                    | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            ctx.startActivity(i);
        } catch (Throwable t) {
            U.w("consent", "launch: " + t.getMessage());
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            MediaProjectionManager mgr =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ);
        } catch (Throwable t) {
            U.w("consent", "intent: " + t.getMessage());
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ && resultCode == RESULT_OK && data != null) {
            ProjectionService.start(getApplicationContext(), resultCode, data);
        } else {
            U.w("consent", "denied");
        }
        finish();
    }
}
