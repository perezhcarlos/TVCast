package org.opencast.media.airplay;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import org.opencast.mediarenderer.CastService;

/** Starts both services at boot and after an update. */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        AirPlayService.start(context);
        CastService.start(context);
    }
}
