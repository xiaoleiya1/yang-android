package com.yang.controller.controlled;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.telephony.SmsMessage;
import android.telephony.TelephonyManager;
import java.util.LinkedHashMap;
import java.util.Map;

/** Incoming call + SMS forwarding, plus boot recovery. */
public class Receivers {

    /** Reboot / app update: re-raise the standby link and its
     *  foreground service so the phone is controllable again
     *  without anyone opening YANG first. BOOT_COMPLETED is one
     *  of the broadcasts Android allows to start a foreground
     *  service from the background. */
    public static class BootReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Forwarder.appContext = context.getApplicationContext();
            // Standby first, each step guarded: one throwing
            // piece must not keep the foreground service (the
            // thing that survives this receiver) from starting.
            StandbyService.ensure(context, true);
            // After a reinstall-over update (MY_PACKAGE_REPLACED) the
            // notification listener can stay unbound on some
            // ROMs even though it is still enabled: ask the
            // system to rebind it. Accessibility rebinds by
            // itself when enabled; the permission row shows its
            // state either way.
            try {
                Controlled.rebindSystemServices(context);
            } catch (Throwable ignored) {
            }
            try {
                RemoteConfig.start(context);
            } catch (Throwable ignored) {
            }
            try {
                ShareLink.start(context);
            } catch (Throwable ignored) {
            }
        }
    }

    public static class CallReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            // The process may have been started by this broadcast alone,
            // with neither the activity nor the listener ever running;
            // without this the forwarder has no pairing token or record.
            Forwarder.appContext = context.getApplicationContext();
            if (intent == null) return;
            // Cloud master switch off: calls pause with the rest
            // of forwarding (before the dedupe stamp, so a call
            // during the pause does not suppress a later one).
            if (!ControlledStore.notifyEnabled(context)) return;
            String state = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
            if (TelephonyManager.EXTRA_STATE_RINGING.equals(state)) {
                String number = intent.getStringExtra(
                        TelephonyManager.EXTRA_INCOMING_NUMBER);
                // PHONE_STATE can broadcast several times for one call
                // (and the process may restart between them), so the
                // dedupe stamp lives in prefs: same number within a
                // minute is one call. A later broadcast that finally
                // carries the number still goes through.
                long now = System.currentTimeMillis();
                android.content.SharedPreferences prefs =
                        ControlledStore.prefs(context);
                long lastAt = prefs.getLong("last_call_at", 0);
                String lastNumber = prefs.getString("last_call_number", "");
                boolean known = number != null && !number.isEmpty();
                if (now - lastAt < 60_000
                        && (!known || number.equals(lastNumber))) {
                    return;
                }
                prefs.edit().putLong("last_call_at", now)
                        .putString("last_call_number",
                                known ? number : "").apply();
                // Calls are long reminders: keep reminding on iPhone.
                Forwarder.send("安卓来电",
                        (number == null || number.isEmpty() ? "未知号码" : number)
                                + " 正在呼叫你的安卓手机",
                        null, null, true);
            }
        }
    }

    public static class SmsReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            Forwarder.appContext = context.getApplicationContext();
            if (intent == null) return;
            if (!ControlledStore.notifyEnabled(context)) return;
            Bundle bundle = intent.getExtras();
            if (bundle == null) return;
            Object[] pdus = (Object[]) bundle.get("pdus");
            if (pdus == null) return;
            String format = bundle.getString("format");
            // A long SMS arrives as several PDUs; join the fragments per
            // sender so it forwards as one message, not one per fragment.
            Map<String, StringBuilder> bySender = new LinkedHashMap<>();
            for (Object pdu : pdus) {
                if (!(pdu instanceof byte[])) continue;
                SmsMessage message;
                try {
                    message = SmsMessage.createFromPdu((byte[]) pdu, format);
                } catch (Exception e) {
                    continue;
                }
                if (message == null) continue;
                String sender = message.getOriginatingAddress();
                if (sender == null || sender.isEmpty()) sender = "未知号码";
                String body = message.getMessageBody();
                bySender.computeIfAbsent(sender, k -> new StringBuilder())
                        .append(body == null ? "" : body);
            }
            for (Map.Entry<String, StringBuilder> entry : bySender.entrySet()) {
                String title = "安卓短信 · " + entry.getKey();
                String body = entry.getValue().toString();
                Forwarder.send(title, body, null, null,
                        ControlledStore.isLong(context, title, body));
            }
        }
    }
}
