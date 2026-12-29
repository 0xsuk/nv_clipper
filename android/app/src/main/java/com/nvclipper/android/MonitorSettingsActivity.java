package com.nvclipper.android;

import android.app.Activity;
import android.text.TextUtils;
import android.content.IntentSender;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.List;
import java.util.Set;

/** Phone-side screen for choosing which apps the monitor may show. */
public class MonitorSettingsActivity extends Activity implements PlaylistSync.Listener {
    private static final int REQUEST_CONSENT = 1;

    private TextView syncStatus;
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int pad = Math.round(18 * getResources().getDisplayMetrics().density);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.monitor_settings_title);
        title.setTextSize(20);
        list.addView(title);

        Button accessibility = new Button(this);
        accessibility.setText(R.string.monitor_open_accessibility);
        accessibility.setAllCaps(false);
        accessibility.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        list.addView(accessibility);

        Button notices = new Button(this);
        notices.setText(R.string.open_notices);
        notices.setAllCaps(false);
        notices.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        list.addView(notices);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);      // keys are typed here
        addKeyField(list, R.string.openai_key, MusicAssistant.KEY_OPENAI);
        addKeyField(list, R.string.youtube_key, MusicAssistant.KEY_YOUTUBE);
        addSyncButton(list);
        addPlaylistField(list);
        Button wake = new Button(this);
        wake.setText(R.string.record_wake);
        wake.setOnClickListener(v -> startActivity(new Intent(this, WakeRecorderActivity.class)));
        list.addView(wake);
        CheckBox listen = new CheckBox(this);
        listen.setText(R.string.wake_on);
        listen.setTextSize(17);
        listen.setChecked(WakeListener.isOn(this));
        listen.setOnCheckedChangeListener((view, checked) -> WakeListener.setOn(this, checked));
        list.addView(listen);

        PackageManager pm = getPackageManager();
        Set<String> allowed = MonitorApps.allowed(this);
        List<ResolveInfo> apps = MonitorApps.launchable(this);
        Collator collator = Collator.getInstance();
        apps.sort((a, b) -> {
            boolean first = allowed.contains(a.activityInfo.packageName);
            boolean second = allowed.contains(b.activityInfo.packageName);
            return first != second ? (first ? -1 : 1)
                    : collator.compare(a.loadLabel(pm).toString(), b.loadLabel(pm).toString());
        });
        for (ResolveInfo app : apps) {
            String name = app.activityInfo.packageName;
            if (name.equals(getPackageName())) {
                continue;
            }
            CheckBox box = new CheckBox(this);
            box.setText(app.loadLabel(pm));
            box.setTextSize(17);
            box.setMinHeight(Math.round(48 * getResources().getDisplayMetrics().density));
            box.setChecked(allowed.contains(name));
            box.setOnCheckedChangeListener((view, checked) -> {
                if (checked) {
                    allowed.add(name);
                } else {
                    allowed.remove(name);
                }
                MonitorApps.save(this, allowed);
            });
            list.addView(box);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return insets;
        });
        setContentView(scroll);
    }

    /** Shows only whether a key is stored, never the key itself. An empty field keeps the stored one. */
    private void addKeyField(LinearLayout list, int label, String name) {
        TextView title = new TextView(this);
        LinearLayout row = new LinearLayout(this);
        EditText field = new EditText(this);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        Button save = new Button(this);
        save.setText(R.string.key_save);
        Runnable refresh = () -> title.setText(getString(label) + ": "
                + getString(MusicAssistant.key(this, name).isEmpty() ? R.string.key_missing : R.string.key_present));
        save.setOnClickListener(v -> {
            String value = field.getText().toString().trim();
            if (!value.isEmpty()) {
                MusicAssistant.saveKey(this, name, value);
                field.setText("");
                refresh.run();
            }
        });
        refresh.run();
        row.addView(field, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        row.addView(save);
        list.addView(title);
        list.addView(row);
    }

    private void addPlaylistField(LinearLayout list) {
        TextView title = new TextView(this);
        title.setText(R.string.playlists);
        EditText field = new EditText(this);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setText(MusicAssistant.playlistText(this));
        Button save = new Button(this);
        save.setText(R.string.key_save);
        save.setOnClickListener(v -> {
            MusicAssistant.savePlaylistText(this, field.getText().toString());
            Toast.makeText(this, getString(R.string.playlists_saved, MusicAssistant.playlists(this).size()),
                    Toast.LENGTH_SHORT).show();
        });
        list.addView(title);
        list.addView(field);
        list.addView(save);
    }

    private void addSyncButton(LinearLayout list) {
        syncStatus = new TextView(this);
        showSyncStatus();
        Button sync = new Button(this);
        sync.setText(R.string.sync_playlists);
        sync.setOnClickListener(v -> {
            syncStatus.setText(R.string.sync_running);
            PlaylistSync.start(this, this);
        });
        list.addView(syncStatus);
        list.addView(sync);
    }

    private void showSyncStatus() {
        syncStatus.setText(MusicAssistant.lastSyncMs(this) == 0 ? getString(R.string.sync_never)
                : getString(R.string.sync_done, MusicAssistant.playlists(this).size(),
                        TextUtils.join("、", MusicAssistant.playlists(this).keySet())));
    }

    @Override
    public void needsConsent(PendingIntent consent) {
        try {
            startIntentSenderForResult(consent.getIntentSender(), REQUEST_CONSENT, null, 0, 0, 0);
        } catch (IntentSender.SendIntentException exc) {
            failed(String.valueOf(exc.getMessage()));
        }
    }

    @Override
    public void finished(int count) {
        showSyncStatus();
    }

    @Override
    public void failed(String detail) {
        syncStatus.setText(getString(R.string.sync_failed, detail));
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQUEST_CONSENT) {
            PlaylistSync.consentReturned(this, data, this);
        }
    }
}
