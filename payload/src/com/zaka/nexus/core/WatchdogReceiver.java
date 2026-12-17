package com.zaka.nexus.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.zaka.nexus.access.PermWatch;
import com.zaka.nexus.net.Link;
import com.zaka.nexus.util.U;

/**
 * Alarm tick. Three jobs:
 *  1. make sure the service is alive (cheap, idempotent)
 *  2. if the process is alive but the socket is dead, restart the link
 *  3. re-assert revoked permissions and re-apply the vanish layer
 */
public class WatchdogReceiver extends BroadcastReceiver {

    public static final String ACTION_TICK = "com.zaka.nexus.TICK";

    @Override
    public void onReceive(Context context, Intent intent) {
        U.d("watchdog", "tick");
        if (!CoreService.isRunning()) {
            CoreService.ensureRunning(context);
            return;
        }
        if (!Link.get().isRunning()) {
            Link.get().start(context);
        }

        // Vendor builds revoke permissions without asking; this is the repair.
        try {
            PermWatch.tick(context);
        } catch (Throwable t) {
            U.w("watchdog", "perm watch: " + t.getMessage());
        }
    }
}
