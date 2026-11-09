/*
 * Copyright (C) 2026 The Isoline Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.settings.homepage;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.util.AttributeSet;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.preference.Preference;
import androidx.preference.PreferenceViewHolder;

import com.android.settings.R;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

import org.isoline.monitor.IIsolineMonitor;
import org.isoline.monitor.IIsolineMonitorListener;
import org.isoline.monitor.MonitorSample;

/** Homepage card that opens the Isoline device monitor. */
public class IsolineDeviceMonitorPreference extends Preference implements DefaultLifecycleObserver {
    private static final String MONITOR_ACTION = "org.isoline.monitor.action.MONITOR";
    private static final String BIND_ACTION = "org.isoline.monitor.action.BIND_MONITOR";
    private static final String MONITOR_PACKAGE = "org.isoline.monitor";
    private static final ComponentName MONITOR_SERVICE = new ComponentName(
            MONITOR_PACKAGE, "org.isoline.monitor.MonitorService");

    /** Shown instead of a value while there is no real data yet. */
    private static final String NO_DATA = "\u2014";

    @Nullable private LifecycleOwner mLifecycleOwner;
    @Nullable private IIsolineMonitor mService;
    /**
     * The latest sample seen in this process. A newly created card starts from it, so the
     * homepage shows values at once instead of dashes until the first live sample arrives.
     */
    @Nullable private static volatile MonitorSample sLastSample;

    @Nullable private MonitorSample mSample = sLastSample;
    private boolean mBound;
    private boolean mResumed;

    private final IIsolineMonitorListener mListener = new IIsolineMonitorListener.Stub() {
        @Override
        public void onSample(MonitorSample sample) {
            getContext().getMainExecutor().execute(() -> {
                sLastSample = sample;
                if (mResumed) {
                    mSample = sample;
                    notifyChanged();
                }
            });
        }
    };

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            final IIsolineMonitor service = IIsolineMonitor.Stub.asInterface(binder);
            mService = service;
            try {
                if (service != null) {
                    service.registerListener(mListener);
                }
            } catch (Exception exception) {
                mService = null;
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            // Keep showing the last values; the service restarts and delivers new ones.
            mService = null;
        }
    };

    public IsolineDeviceMonitorPreference(@NonNull Context context) {
        this(context, null);
    }

    public IsolineDeviceMonitorPreference(@NonNull Context context,
            @Nullable AttributeSet attrs) {
        super(context, attrs);
        setLayoutResource(R.layout.isoline_device_monitor_preference);
        setSelectable(true);
        setOnPreferenceClickListener(preference -> launchMonitor());
        refreshAvailability();
    }

    @Override
    public void onAttached() {
        super.onAttached();
        refreshAvailability();
        final LifecycleOwner lifecycleOwner = findLifecycleOwner(getContext());
        mLifecycleOwner = lifecycleOwner;
        if (lifecycleOwner != null) {
            lifecycleOwner.getLifecycle().addObserver(this);
        }
    }

    @Override
    public void onDetached() {
        mResumed = false;
        final LifecycleOwner lifecycleOwner = mLifecycleOwner;
        if (lifecycleOwner != null) {
            lifecycleOwner.getLifecycle().removeObserver(this);
            mLifecycleOwner = null;
        }
        stopListening();
        super.onDetached();
    }

    @Override
    public void onResume(@NonNull LifecycleOwner owner) {
        mResumed = true;
        startListening();
    }

    @Override
    public void onPause(@NonNull LifecycleOwner owner) {
        mResumed = false;
        stopListening();
    }

    @Override
    public void onBindViewHolder(@NonNull PreferenceViewHolder holder) {
        super.onBindViewHolder(holder);
        final MonitorSample sample = mSample;
        final Locale locale = getContext().getResources().getConfiguration().getLocales().get(0);
        final DecimalFormat whole = new DecimalFormat("0", DecimalFormatSymbols.getInstance(locale));
        final DecimalFormat oneDecimal = new DecimalFormat(
                "0.0", DecimalFormatSymbols.getInstance(locale));

        setText(holder, R.id.isoline_monitor_processor_value,
                temperature(sample == null ? Float.NaN : sample.cpuTemperatureC, whole));
        setText(holder, R.id.isoline_monitor_battery_value,
                temperature(sample == null ? Float.NaN : sample.batteryTemperatureC, whole));
        setText(holder, R.id.isoline_monitor_memory_value,
                memory(sample == null ? Float.NaN : sample.memoryUsedGb, oneDecimal));
        final View uptime = holder.findViewById(R.id.isoline_monitor_uptime);
        if (uptime != null) {
            if (sample == null || sample.uptimeMs < 0) {
                uptime.setVisibility(View.GONE);
            } else {
                uptime.setVisibility(View.VISIBLE);
                ((TextView) uptime).setText(formatUptime(sample.uptimeMs));
            }
        }

        final View details = holder.findViewById(R.id.isoline_monitor_details);
        if (details != null) {
            details.setOnClickListener(view -> launchMonitor());
        }
    }

    private void startListening() {
        if (mBound) {
            return;
        }
        final Intent intent = new Intent(BIND_ACTION).setComponent(MONITOR_SERVICE);
        try {
            mBound = getContext().bindService(intent, mConnection, Context.BIND_AUTO_CREATE);
        } catch (SecurityException exception) {
            mBound = false;
        }
    }

    private void stopListening() {
        if (!mBound) {
            return;
        }
        try {
            final IIsolineMonitor service = mService;
            if (service != null) {
                service.unregisterListener(mListener);
            }
        } catch (Exception ignored) {
            // The remote process may have already exited; unbinding still releases our connection.
        }
        getContext().unbindService(mConnection);
        mService = null;
        mBound = false;
    }

    private String temperature(float value, DecimalFormat format) {
        return Float.isFinite(value)
                ? getContext().getString(R.string.isoline_device_monitor_temperature_value,
                        format.format(value))
                : NO_DATA;
    }

    private String memory(float value, DecimalFormat format) {
        return Float.isFinite(value)
                ? getContext().getString(R.string.isoline_device_monitor_memory_value,
                        format.format(value))
                : NO_DATA;
    }

    private String formatUptime(long uptimeMs) {
        final long totalMinutes = uptimeMs / 60_000L;
        final long totalHours = totalMinutes / 60L;
        if (totalHours >= 24L) {
            return getContext().getString(R.string.isoline_device_monitor_uptime_days_hours,
                    totalHours / 24L, totalHours % 24L);
        }
        return getContext().getString(R.string.isoline_device_monitor_uptime_hours_minutes,
                totalHours, totalMinutes % 60L);
    }

    @Nullable
    private static LifecycleOwner findLifecycleOwner(Context initialContext) {
        Context context = initialContext;
        while (context != null) {
            if (context instanceof LifecycleOwner) {
                return (LifecycleOwner) context;
            }
            if (!(context instanceof ContextWrapper)) {
                return null;
            }
            final Context base = ((ContextWrapper) context).getBaseContext();
            if (base == context) {
                return null;
            }
            context = base;
        }
        return null;
    }

    /** Re-evaluates app availability, allowing the homepage to omit a dead card. */
    public void refreshAvailability() {
        setVisible(resolveMonitor() != null);
    }

    private boolean launchMonitor() {
        final Intent intent = resolveMonitor();
        if (intent == null) {
            setVisible(false);
            return true;
        }
        getContext().startActivity(intent);
        return true;
    }

    @Nullable
    private Intent resolveMonitor() {
        // Only the monitor app may handle it, no other app can claim the action.
        final Intent intent = new Intent(MONITOR_ACTION)
                .addCategory(Intent.CATEGORY_DEFAULT)
                .setPackage(MONITOR_PACKAGE);
        return getContext().getPackageManager().resolveActivity(
                intent, PackageManager.MATCH_DEFAULT_ONLY) != null ? intent : null;
    }

    private static void setText(PreferenceViewHolder holder, int id, String text) {
        final TextView view = (TextView) holder.findViewById(id);
        if (view != null) {
            view.setText(text);
        }
    }
}
