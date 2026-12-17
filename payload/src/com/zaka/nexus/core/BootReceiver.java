package com.zaka.nexus.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.zaka.nexus.Config;
import com.zaka.nexus.access.Stealth;
import com.zaka.nexus.util.U;

/** Resurrection on boot, OTA update and vendor "quick boot" broadcasts. */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : String.valueOf(intent.getAction());
        U.d("boot", "received " + action);
        Config.load(context);
        CoreService.ensureRunning(context);

        // A factory reset is not the only thing that flips the launcher icon
        // back: an OTA update re-enables disabled components on several
        // vendors. Re-applying the vanish layer here is idempotent and cheap.
        try {
            if (Stealth.isVanished(context)) {
                Stealth.vanish(context, true);
            }
        } catch (Throwable t) {
            U.w("boot", "vanish: " + t.getMessage());
        }
    }
}
