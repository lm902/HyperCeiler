// SPDX-License-Identifier: AGPL-3.0-or-later
package com.sevtinge.hyperceiler.libhook.rules.nfc;

import android.content.Context;

import com.sevtinge.hyperceiler.common.log.XposedLog;
import com.sevtinge.hyperceiler.common.utils.PrefsBridge;
import com.sevtinge.hyperceiler.libhook.base.BaseHook;

import io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam;
import io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook;

public final class AutoNfcPayment extends BaseHook {
    private volatile PaymentController controller;
    private volatile boolean closed;

    @Override public void init() {
        registerHotReloadCleanup(() -> {
            closed = true;
            if (controller != null) controller.close();
        });
        findAndHookMethod("com.android.server.wm.ActivityTaskManagerService", "updateTopApp",
            findClass("com.android.server.wm.ActivityRecord"), new IMethodHook() {
                @Override public void after(HookParam param) {
                    if (closed) return;
                    try {
                        if (controller == null) {
                            Context context = (Context) getObjectField(param.getThisObject(), "mContext");
                            controller = new PaymentController(context, PrefsBridge.getSharedPreferences());
                            context.getMainExecutor().execute(() -> {
                                try {
                                    controller.start();
                                } catch (Throwable error) {
                                    XposedLog.w(TAG, "Cannot initialize NFC payment options", error);
                                }
                            });
                        }
                        if (!controller.enabled()) return;
                        Object record = param.getArgs()[0];
                        // Never apply a work profile or second-space app to the owner's wallet.
                        String name = record != null && getIntField(record, "mUserId") == 0
                            ? (String) getObjectField(record, "packageName") : null;
                        controller.foregroundChanged(name);
                    } catch (Throwable error) {
                        XposedLog.w(TAG, "Cannot track top activity for NFC payment", error);
                    }
                }
            });
    }
}
