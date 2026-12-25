// SPDX-License-Identifier: AGPL-3.0-or-later
package com.sevtinge.hyperceiler.libhook.rules.nfc;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;

import com.sevtinge.hyperceiler.common.utils.NfcPayment;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Keep all NFC binder calls and secure settings I/O outside the activity manager lock. */
final class PaymentController implements SharedPreferences.OnSharedPreferenceChangeListener {
    private static final String TAG = "HyperCeiler.NfcPayment";
    private final Context context;
    private final SharedPreferences prefs;
    private final PaymentServices services;
    private final PaymentSession session = new PaymentSession();
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private final AtomicLong revision = new AtomicLong();
    private volatile boolean enabled;
    private volatile String foreground;
    private volatile boolean closed;

    PaymentController(Context context, SharedPreferences prefs) {
        this.context = context;
        this.prefs = prefs;
        services = new PaymentServices(context);
        worker.setKeepAliveTime(15, TimeUnit.SECONDS);
        worker.allowCoreThreadTimeOut(true);
        enabled = prefs.getBoolean(NfcPayment.ENABLED, false);
    }

    synchronized void start() {
        if (closed) return;
        // Only the module can request the list. No component or setting is accepted from intents.
        context.registerReceiver(query, new IntentFilter(NfcPayment.QUERY),
            "hyperceiler.permission.WRITE_SETTINGS", null, Context.RECEIVER_EXPORTED);
        prefs.registerOnSharedPreferenceChangeListener(this);
        onSharedPreferenceChanged(prefs, null);
    }

    private final BroadcastReceiver query = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!isOrderedBroadcast() || !NfcPayment.QUERY.equals(intent.getAction())) return;
            synchronized (worker) {
                if (closed) return;
                PendingResult reply = goAsync();
                worker.execute(() -> answer(reply));
            }
        }

        private void answer(PendingResult reply) {
            try {
                String current = services.current();
                Bundle data = new Bundle();
                data.putStringArrayList(NfcPayment.COMPONENTS, services.options(current));
                data.putString(NfcPayment.CURRENT, current);
                reply.setResult(Activity.RESULT_OK, null, data);
            } catch (Exception | LinkageError error) {
                Log.w(TAG, "Cannot read NFC payment options", error);
            } finally {
                reply.finish();
            }
        }
    };

    boolean enabled() {
        return enabled;
    }

    void foregroundChanged(String packageName) {
        if (closed || !enabled || Objects.equals(foreground, packageName)) return;
        foreground = packageName;
        schedule();
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
        if (closed || (key != null && !NfcPayment.ENABLED.equals(key) && !NfcPayment.PRESET.equals(key))) return;
        boolean previous = enabled;
        enabled = prefs.getBoolean(NfcPayment.ENABLED, false);
        if (!enabled) foreground = null;
        if (previous || enabled) schedule();
    }

    private void schedule() {
        synchronized (worker) {
            if (closed) return;
            long version = revision.incrementAndGet();
            // A short gap with no resumed activity is common during task transitions.
            worker.schedule(() -> apply(version, true), foreground == null && enabled ? 180 : 50,
                TimeUnit.MILLISECONDS);
        }
    }

    private void apply(long version, boolean retry) {
        if (version != revision.get()) return;
        try {
            String top = !closed && enabled ? foreground : null;
            if (top == null && !session.active()) return;
            String preset = prefs.getString(NfcPayment.PRESET, "");
            String current = services.current();
            List<String> options;
            try {
                options = services.options(current);
            } catch (Exception | LinkageError unavailable) {
                // On a persistent NFC outage only restore the previously verified component.
                String previous = session.verifiedPreset();
                if (retry || previous == null || !services.installed(previous)) throw unavailable;
                options = List.of(previous);
                top = null;
            }
            if (version != revision.get()) return;
            session.update(top, preset, options, current, target -> {
                // The NFC binder call may have blocked while the user changed the default.
                if (!Objects.equals(current, services.current()) || version != revision.get()) return false;
                if (!services.write(target)) throw new IllegalStateException("Secure setting write failed");
                return true;
            });
        } catch (Exception | LinkageError error) {
            if (retry && !closed && version == revision.get()) {
                worker.schedule(() -> apply(version, false), 1, TimeUnit.SECONDS);
            } else {
                Log.w(TAG, "Cannot switch NFC payment service", error);
            }
        }
    }

    synchronized void close() {
        synchronized (worker) {
            if (closed) return;
            closed = true;
            enabled = false;
            long version = revision.incrementAndGet();
            worker.execute(() -> apply(version, false));
            worker.shutdown();
        }
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        try {
            context.unregisterReceiver(query);
        } catch (IllegalArgumentException ignored) {
            // The first activity may have arrived just before hot reload.
        }
    }
}
