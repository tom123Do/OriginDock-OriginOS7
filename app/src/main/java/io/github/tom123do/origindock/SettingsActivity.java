package io.github.tom123do.origindock;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Settings UI. Writes the same SharedPreferences the module reads, and asks SystemUI for its
 * current state with an ordered broadcast so the page also lists what is on screen right now.
 */
public final class SettingsActivity extends Activity {
    private static final int KIND_HEADER = 0;
    private static final int KIND_INFO = 1;
    private static final int KIND_TOGGLE = 2;
    private static final int KIND_CHOICE = 3;
    private static final int KIND_NUMBER = 4;
    private static final String TARGET_PREFIX = "t:";
    private static final String INFO_KEY = "info";

    private static final class Row {
        final int kind;
        final String key;
        final String title;
        final String detail;
        final boolean checked;
        final String value;
        final int number;
        final int min;
        final int max;
        final int step;
        final String unit;

        Row(int kind, String key, String title, String detail, boolean checked, String value,
            int number, int min, int max, int step, String unit) {
            this.kind = kind;
            this.key = key;
            this.title = title;
            this.detail = detail;
            this.checked = checked;
            this.value = value;
            this.number = number;
            this.min = min;
            this.max = max;
            this.step = step;
            this.unit = unit;
        }
    }

    private static Row header(String title) {
        return new Row(KIND_HEADER, "", title, "", false, "", 0, 0, 0, 0, "");
    }

    private static Row info(String title, String detail) {
        return new Row(KIND_INFO, INFO_KEY, title, detail, false, "", 0, 0, 0, 0, "");
    }

    private static Row toggle(String key, String title, String detail, boolean checked) {
        return new Row(KIND_TOGGLE, key, title, detail, checked, "", 0, 0, 0, 0, "");
    }

    private static Row choice(String key, String title, String value, String detail) {
        return new Row(KIND_CHOICE, key, title, detail, false, value, 0, 0, 0, 0, "");
    }

    private static Row number(String key, String title, int current, int min, int max, int step,
                              String unit, String detail) {
        return new Row(KIND_NUMBER, key, title, detail, false, current + unit, current, min, max,
                step, unit);
    }

    private final List<Row> uiRows = new ArrayList<>();
    private final List<Row> apps = new ArrayList<>();
    private final Map<String, String> running = new LinkedHashMap<>();

    private SharedPreferences prefs;
    private boolean enabled;
    private boolean probeOn;
    private int mode = Contract.DEF_MODE;
    private int columns = Contract.DEF_COLS;
    private int gridRows = Contract.DEF_ROWS;
    private int sizePct = Contract.DEF_SIZE;
    private int gapDp = Contract.DEF_GAP;
    private int topDp = Contract.DEF_TOP;
    private final Set<String> targets = new HashSet<>();
    private String status = "";
    private String state = "";
    private boolean effective;

    private ListView list;

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override
        public int getCount() {
            return uiRows.size();
        }

        @Override
        public Object getItem(int position) {
            return uiRows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final Row row = uiRows.get(position);
            if (row.kind == KIND_HEADER) {
                TextView header = new TextView(SettingsActivity.this);
                header.setText(row.title);
                header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                header.setTextColor(colour(android.R.attr.textColorSecondary, 0xFF8A8A8A));
                header.setPadding(dp(24), dp(20), dp(24), dp(8));
                return header;
            }
            LinearLayout box = new LinearLayout(SettingsActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(24), dp(12), dp(24), dp(12));
            TypedValue tv = new TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                box.setBackgroundResource(tv.resourceId);
            }
            int primary = colour(android.R.attr.textColorPrimary, 0xFF111111);
            int secondary = colour(android.R.attr.textColorSecondary, 0xFF6A6A6A);

            if (row.kind == KIND_NUMBER) {
                LinearLayout line = new LinearLayout(SettingsActivity.this);
                line.setOrientation(LinearLayout.HORIZONTAL);
                TextView title = new TextView(SettingsActivity.this);
                title.setText(row.title);
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                title.setTextColor(primary);
                line.addView(title, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                final TextView value = new TextView(SettingsActivity.this);
                value.setText(row.value);
                value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                value.setTextColor(secondary);
                line.addView(value);
                box.addView(line);

                final SeekBar bar = new SeekBar(SettingsActivity.this);
                bar.setMax((row.max - row.min) / Math.max(1, row.step));
                bar.setProgress((row.number - row.min) / Math.max(1, row.step));
                bar.setPadding(dp(4), 0, dp(4), 0);
                bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                        int n = row.min + progress * row.step;
                        value.setText(n + row.unit);
                    }

                    @Override
                    public void onStartTrackingTouch(SeekBar seekBar) {}

                    @Override
                    public void onStopTrackingTouch(SeekBar seekBar) {
                        int n = row.min + seekBar.getProgress() * row.step;
                        applyNumber(row.key, n);
                    }
                });
                box.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                if (!TextUtils.isEmpty(row.detail)) {
                    TextView detail = new TextView(SettingsActivity.this);
                    detail.setText(row.detail);
                    detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                    detail.setTextColor(secondary);
                    detail.setPadding(0, dp(2), 0, 0);
                    box.addView(detail);
                }
                return box;
            }

            if (row.kind == KIND_CHOICE) {
                LinearLayout line = new LinearLayout(SettingsActivity.this);
                line.setOrientation(LinearLayout.HORIZONTAL);
                TextView title = new TextView(SettingsActivity.this);
                title.setText(row.title);
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                title.setTextColor(primary);
                line.addView(title, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView value = new TextView(SettingsActivity.this);
                value.setText(row.value);
                value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                value.setTextColor(colour(android.R.attr.colorAccent, 0xFF3F6DF5));
                line.addView(value);
                box.addView(line);
            } else {
                TextView title = new TextView(SettingsActivity.this);
                title.setText(row.kind == KIND_TOGGLE && row.checked ? "✓ " + row.title : row.title);
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                title.setTextColor(primary);
                box.addView(title);
            }
            if (!TextUtils.isEmpty(row.detail)) {
                TextView detail = new TextView(SettingsActivity.this);
                detail.setText(row.detail);
                detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                detail.setTextColor(secondary);
                detail.setPadding(0, dp(4), 0, 0);
                box.addView(detail);
            }
            return box;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.app_name);

        prefs = getSharedPreferences(Contract.PREFS, Context.MODE_PRIVATE);
        load();

        list = new ListView(this);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setClipToPadding(false);
        list.setPadding(0, dp(8), 0, dp(24));
        list.setOnItemClickListener((parent, view, position, id) -> flip(uiRows.get(position)));
        setContentView(list);

        rebuild();
        sync();
        loadApps();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int colour(int attr, int fallback) {
        TypedValue tv = new TypedValue();
        if (getTheme().resolveAttribute(attr, tv, true)) {
            if (tv.type == TypedValue.TYPE_REFERENCE) return getColor(tv.resourceId);
            if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                return tv.data;
            }
        }
        return fallback;
    }

    private void load() {
        enabled = prefs.getBoolean(Contract.KEY_ENABLED, true);
        probeOn = prefs.getBoolean(Contract.KEY_PROBE, false);
        mode = Contract.clamp(prefs.getInt(Contract.KEY_MODE, Contract.DEF_MODE),
                Contract.MODE_OFF, Contract.MODE_HIDE);
        columns = Contract.clamp(prefs.getInt(Contract.KEY_COLS, Contract.DEF_COLS),
                Contract.MIN_COLS, Contract.MAX_COLS);
        gridRows = Contract.clamp(prefs.getInt(Contract.KEY_ROWS, Contract.DEF_ROWS),
                Contract.MIN_ROWS, Contract.MAX_ROWS);
        sizePct = Contract.clamp(prefs.getInt(Contract.KEY_SIZE, Contract.DEF_SIZE),
                Contract.MIN_SIZE, Contract.MAX_SIZE);
        gapDp = Contract.clamp(prefs.getInt(Contract.KEY_GAP, Contract.DEF_GAP),
                Contract.MIN_GAP, Contract.MAX_GAP);
        topDp = Contract.clamp(prefs.getInt(Contract.KEY_TOP, Contract.DEF_TOP),
                Contract.MIN_TOP, Contract.MAX_TOP);
        targets.clear();
        Set<String> saved = prefs.getStringSet(Contract.KEY_TARGETS, Contract.DEFAULT_TARGETS);
        targets.addAll(saved == null ? Contract.DEFAULT_TARGETS : saved);
    }

    private void persist() {
        prefs.edit()
                .putBoolean(Contract.KEY_ENABLED, enabled)
                .putStringSet(Contract.KEY_TARGETS, new HashSet<>(targets))
                .putBoolean(Contract.KEY_PROBE, probeOn)
                .putInt(Contract.KEY_MODE, mode)
                .putInt(Contract.KEY_COLS, columns)
                .putInt(Contract.KEY_ROWS, gridRows)
                .putInt(Contract.KEY_SIZE, sizePct)
                .putInt(Contract.KEY_GAP, gapDp)
                .putInt(Contract.KEY_TOP, topDp)
                .apply();
    }

    private void loadApps() {
        Thread thread = new Thread(() -> {
            final List<Row> loaded = new ArrayList<>();
            try {
                PackageManager pm = getPackageManager();
                Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> found = pm.queryIntentActivities(launcher, 0);
                Map<String, String> labels = new LinkedHashMap<>();
                for (ResolveInfo info : found) {
                    if (info.activityInfo == null) continue;
                    String pkg = info.activityInfo.packageName;
                    if (pkg.equals(Contract.PACKAGE)) continue;
                    CharSequence label = info.loadLabel(pm);
                    labels.put(pkg, label == null ? pkg : label.toString());
                }
                List<Map.Entry<String, String>> entries = new ArrayList<>(labels.entrySet());
                final Collator collator = Collator.getInstance(Locale.CHINA);
                Collections.sort(entries, new Comparator<Map.Entry<String, String>>() {
                    @Override
                    public int compare(Map.Entry<String, String> a, Map.Entry<String, String> b) {
                        return collator.compare(a.getValue(), b.getValue());
                    }
                });
                for (Map.Entry<String, String> e : entries) {
                    loaded.add(toggle(e.getKey(), e.getValue(), e.getKey(), false));
                }
            } catch (Throwable e) {
                // Keep the page usable even if the launcher query failed.
            }
            runOnUiThread(() -> {
                apps.clear();
                apps.addAll(loaded);
                rebuild();
            });
        }, "origindock-apps");
        thread.setDaemon(true);
        thread.start();
    }

    private void rebuild() {
        uiRows.clear();

        String stateTitle = effective ? (enabled ? "状态：已生效" : "状态：已关闭") : "状态：未生效";
        String stateDetail = status + (TextUtils.isEmpty(state) ? "" : "\n" + state);
        uiRows.add(info(stateTitle, stateDetail));

        uiRows.add(header("行为"));
        uiRows.add(toggle(Contract.KEY_ENABLED, "启用", "总开关：关闭后不隐藏通知，也不显示图标", enabled));
        uiRows.add(choice(Contract.KEY_MODE, "工作方式",
                mode == Contract.MODE_HIDE ? "隐藏通知并收纳图标"
                        : mode == Contract.MODE_ICONS_ONLY ? "仅显示图标（不隐藏通知）" : "关闭",
                "点按切换。隐藏模式下被收纳的常驻通知会从列表移除，点图标可临时展开"));
        uiRows.add(toggle(Contract.KEY_PROBE, "探测模式",
                "每 5 秒向 LSPosed 日志写入一次视图结构摘要（不含通知内容）", probeOn));

        uiRows.add(header("图标"));
        uiRows.add(number(Contract.KEY_COLS, "每行个数", columns, Contract.MIN_COLS, Contract.MAX_COLS,
                1, " 个", "最多可容纳的列数，实际个数受剩余宽度限制"));
        uiRows.add(number(Contract.KEY_ROWS, "行数", gridRows, Contract.MIN_ROWS, Contract.MAX_ROWS,
                1, " 行", "两行时与时钟上下居中"));
        uiRows.add(number(Contract.KEY_SIZE, "图标大小", sizePct, Contract.MIN_SIZE, Contract.MAX_SIZE,
                10, " %", "相对自动计算的最大尺寸"));
        uiRows.add(number(Contract.KEY_GAP, "图标间距", gapDp, Contract.MIN_GAP, Contract.MAX_GAP,
                1, " dp", ""));
        uiRows.add(number(Contract.KEY_TOP, "垂直偏移", topDp, Contract.MIN_TOP, Contract.MAX_TOP,
                5, " dp", "负数上移"));

        uiRows.add(header("当前常驻"));
        if (running.isEmpty()) {
            uiRows.add(info("展开通知栏后，这里会列出识别到的常驻通知", ""));
        } else {
            for (Map.Entry<String, String> e : running.entrySet()) {
                uiRows.add(toggle(TARGET_PREFIX + e.getKey(), e.getValue(), e.getKey(),
                        enabled && targets.contains(e.getKey())));
            }
        }

        uiRows.add(header("特殊通知"));
        uiRows.add(toggle(TARGET_PREFIX + Contract.USB, Contract.specialLabel(Contract.USB),
                Contract.USB, targets.contains(Contract.USB)));
        uiRows.add(toggle(TARGET_PREFIX + Contract.LSPOSED, Contract.specialLabel(Contract.LSPOSED),
                Contract.LSPOSED, targets.contains(Contract.LSPOSED)));

        uiRows.add(header("其他应用"));
        for (Row a : apps) {
            uiRows.add(toggle(TARGET_PREFIX + a.key, a.title, a.detail, targets.contains(a.key)));
        }
        adapter.notifyDataSetChanged();
    }

    private void flip(Row row) {
        if (row.kind == KIND_HEADER || row.kind == KIND_NUMBER) return;
        if (row.kind == KIND_INFO) {
            sync();
            return;
        }
        if (row.kind == KIND_CHOICE) {
            if (Contract.KEY_MODE.equals(row.key)) {
                mode = mode == Contract.MODE_HIDE ? Contract.MODE_ICONS_ONLY : Contract.MODE_HIDE;
            } else {
                return;
            }
            save();
            return;
        }
        if (row.kind != KIND_TOGGLE) return;
        if (Contract.KEY_ENABLED.equals(row.key)) {
            if (!effective) {
                sync();
                return;
            }
            enabled = !enabled;
        } else if (Contract.KEY_PROBE.equals(row.key)) {
            probeOn = !probeOn;
        } else if (row.key.startsWith(TARGET_PREFIX)) {
            String target = row.key.substring(TARGET_PREFIX.length());
            if (!targets.remove(target)) targets.add(target);
        } else {
            return;
        }
        save();
    }

    private void applyNumber(String key, int value) {
        if (Contract.KEY_COLS.equals(key)) {
            columns = Contract.clamp(value, Contract.MIN_COLS, Contract.MAX_COLS);
        } else if (Contract.KEY_ROWS.equals(key)) {
            gridRows = Contract.clamp(value, Contract.MIN_ROWS, Contract.MAX_ROWS);
        } else if (Contract.KEY_SIZE.equals(key)) {
            sizePct = Contract.clamp(value, Contract.MIN_SIZE, Contract.MAX_SIZE);
        } else if (Contract.KEY_GAP.equals(key)) {
            gapDp = Contract.clamp(value, Contract.MIN_GAP, Contract.MAX_GAP);
        } else if (Contract.KEY_TOP.equals(key)) {
            topDp = Contract.clamp(value, Contract.MIN_TOP, Contract.MAX_TOP);
        } else {
            return;
        }
        save();
    }

    private void save() {
        persist();
        rebuild();
        sync();
    }

    private void sync() {
        Intent i = new Intent(Contract.ACTION_SYNC);
        i.setPackage(Contract.SYSTEM_UI);
        i.putExtra(Contract.KEY_ENABLED, enabled);
        i.putStringArrayListExtra(Contract.KEY_TARGETS, new ArrayList<>(targets));
        i.putExtra(Contract.KEY_PROBE, probeOn);
        i.putExtra(Contract.KEY_MODE, mode);
        i.putExtra(Contract.KEY_COLS, columns);
        i.putExtra(Contract.KEY_ROWS, gridRows);
        i.putExtra(Contract.KEY_SIZE, sizePct);
        i.putExtra(Contract.KEY_GAP, gapDp);
        i.putExtra(Contract.KEY_TOP, topDp);
        i.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        sendOrderedBroadcast(i, null, new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                Bundle extras = getResultExtras(false);
                running.clear();
                state = "";
                if (extras == null) {
                    effective = false;
                    status = "未生效。请在 LSPosed 中启用并勾选「系统界面」，再重启系统界面";
                } else {
                    String version = extras.getString(Contract.REPLY_VERSION, "");
                    ArrayList<String> keys = extras.getStringArrayList(Contract.REPLY_KEYS);
                    ArrayList<String> labels = extras.getStringArrayList(Contract.REPLY_LABELS);
                    if (keys != null) {
                        for (int n = 0; n < keys.size(); n++) {
                            String key = keys.get(n);
                            String label = labels != null && n < labels.size() ? labels.get(n) : key;
                            running.put(key, label == null ? key : label);
                        }
                    }
                    state = extras.getString(Contract.REPLY_STATE, "");
                    if (!Contract.VERSION.equals(version)) {
                        effective = false;
                        status = "模块版本不一致：设置页 " + Contract.VERSION + "，系统界面 "
                                + (TextUtils.isEmpty(version) ? "未知" : version) + "。请重启系统界面";
                    } else {
                        effective = true;
                        status = enabled ? "已生效" : "已关闭";
                    }
                }
                rebuild();
            }
        }, null, Activity.RESULT_OK, null, null);
    }
}
