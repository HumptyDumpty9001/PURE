package io.github.purealarm;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Plans the background check again after a restart or an update. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        CheckJob.schedule(c);
    }
}
