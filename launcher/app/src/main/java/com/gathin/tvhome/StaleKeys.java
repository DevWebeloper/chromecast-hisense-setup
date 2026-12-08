package com.gathin.tvhome;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.input.InputManager;

/**
 * Ends button presses whose release can no longer arrive. A game controller that falls asleep or drops off
 * Bluetooth with a button held never sends that button's UP, and neither does any button held while the device
 * goes to standby. Left alone, a combo stays half pressed (its other button alone then fires it), a hold fires
 * after the controller is gone, and a held volume button keeps stepping. So a device's buttons are forgotten when
 * it goes away, and every press ends when the screen goes off or comes back on.
 */
final class StaleKeys extends BroadcastReceiver implements InputManager.InputDeviceListener {
    private final Context service;
    private final InputManager input;
    /** The helper's own state to clear along (its combos). */
    private final Runnable more;

    private StaleKeys(Context service, Runnable more) {
        this.service = service;
        this.input = (InputManager) service.getSystemService(Context.INPUT_SERVICE);
        this.more = more;
    }

    /** Call on the main thread, where the helpers get their keys: both callbacks then run there too. */
    static StaleKeys start(Context service, Runnable more) {
        StaleKeys s = new StaleKeys(service, more);
        s.input.registerInputDeviceListener(s, null);
        // Protected system broadcasts, so Android 14 needs no exported flag.
        service.registerReceiver(s, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        service.registerReceiver(s, new IntentFilter(Intent.ACTION_SCREEN_ON));
        return s;
    }

    void stop() {
        input.unregisterInputDeviceListener(this);
        service.unregisterReceiver(this);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        RemoteKeys.reset();
        VolumeKeys.stop();   // consume_volume_keys: a held Volume key's UP is lost the same way
        more.run();
    }

    @Override
    public void onInputDeviceRemoved(int deviceId) {
        RemoteKeys.deviceGone(deviceId);
        more.run();   // combos are kept by keycode, not by device
    }

    @Override
    public void onInputDeviceAdded(int deviceId) {
    }

    @Override
    public void onInputDeviceChanged(int deviceId) {
    }
}
