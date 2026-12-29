package com.nvclipper.android;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.provider.Settings;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.Collator;
import java.util.List;
import java.util.Set;

/** Phone-side screen for choosing which apps the monitor may show. */
public class MonitorSettingsActivity extends Activity {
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
}
