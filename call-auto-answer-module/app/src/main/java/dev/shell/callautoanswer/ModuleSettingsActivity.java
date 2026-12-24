package dev.shell.callautoanswer;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import io.github.libxposed.service.XposedService;
import dev.shell.callautoanswer.config.FeatureConfig;

/** One module-owned page for all independent feature switches. */
public final class ModuleSettingsActivity extends Activity
        implements ModuleApplication.ServiceStateListener {

    private static final int PAGE_BACKGROUND = Color.rgb(245, 246, 249);
    private static final int CARD_BACKGROUND = Color.WHITE;
    private static final int PRIMARY_TEXT = Color.rgb(31, 33, 39);
    private static final int SECONDARY_TEXT = Color.rgb(105, 109, 119);
    private static final int DIVIDER = Color.rgb(231, 233, 238);

    private LinearLayout pageContent;
    private TextView connectionStatus;
    private TextView connectionSummary;
    private SharedPreferences currentPreferences;

    private static final class Feature {
        final String key;
        final String title;
        final String summary;

        Feature(String key, String title, String summary) {
            this.key = key;
            this.title = title;
            this.summary = summary;
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        buildShell();
        renderService(ModuleApplication.getService());
    }

    @Override
    protected void onStart() {
        super.onStart();
        ModuleApplication.addServiceStateListener(this, true);
    }

    @Override
    protected void onStop() {
        ModuleApplication.removeServiceStateListener(this);
        super.onStop();
    }

    @Override
    public void onServiceStateChanged(XposedService service) {
        runOnUiThread(() -> renderService(service));
    }

    private void buildShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PAGE_BACKGROUND);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(22), dp(26), dp(22), dp(16));
        header.addView(text("LOS 扩展", 24, PRIMARY_TEXT, true));

        TextView subtitle = text("系统功能管理", 14, SECONDARY_TEXT, false);
        LinearLayout.LayoutParams subtitleParams =
                new LinearLayout.LayoutParams(-1, -2);
        subtitleParams.topMargin = dp(5);
        header.addView(subtitle, subtitleParams);
        root.addView(header);

        LinearLayout connectionCard = new LinearLayout(this);
        connectionCard.setOrientation(LinearLayout.VERTICAL);
        connectionCard.setPadding(dp(16), dp(12), dp(16), dp(12));
        connectionCard.setBackground(cardBackground());
        LinearLayout.LayoutParams connectionParams =
                new LinearLayout.LayoutParams(-1, -2);
        connectionParams.setMargins(dp(16), 0, dp(16), dp(12));
        root.addView(connectionCard, connectionParams);

        connectionStatus = text("正在连接 Xposed 配置服务…", 14, PRIMARY_TEXT, true);
        connectionSummary = text("", 12, SECONDARY_TEXT, false);
        connectionCard.addView(connectionStatus);
        LinearLayout.LayoutParams summaryParams =
                new LinearLayout.LayoutParams(-1, -2);
        summaryParams.topMargin = dp(4);
        connectionCard.addView(connectionSummary, summaryParams);

        ScrollView scroll = new ScrollView(this);
        pageContent = new LinearLayout(this);
        pageContent.setOrientation(LinearLayout.VERTICAL);
        pageContent.setPadding(dp(16), dp(2), dp(16), dp(24));
        scroll.addView(pageContent);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);
    }

    private void renderService(XposedService service) {
        if (pageContent == null) return;
        pageContent.removeAllViews();
        currentPreferences = null;

        if (service == null) {
            connectionStatus.setText("尚未连接 Xposed 服务");
            connectionSummary.setText("请确认 LSPosed 已激活本模块。连接后即可管理全部功能开关。");
            return;
        }

        try {
            currentPreferences = service.getRemotePreferences(FeatureConfig.PREFERENCES_GROUP);
            connectionStatus.setText("Xposed 配置已连接");
            connectionSummary.setText("所有功能独立保存开关，首次安装默认全部启用。");

            addSection("电话与通话记录",
                    new Feature(FeatureConfig.AUTO_ANSWER, "来电自动接听", "来电响铃后自动接听"),
                    new Feature(FeatureConfig.CALL_LOG_EDIT, "通话记录号码编辑", "只修改通话记录中的显示号码"),
                    new Feature(FeatureConfig.CALL_LOG_GEO, "通话记录归属地补充", "原生归属地无有效结果时使用离线数据库补充"),
                    new Feature(FeatureConfig.CALL_LOG_SPECIAL_NAME, "特服号码名称", "联系人没有匹配名称时显示离线特服名称"));

            addSection("短信",
                    new Feature(FeatureConfig.SMS_SPOOF, "短信记录编辑", "编辑短信显示内容和相关记录信息"));

            addSection("日历",
                    new Feature(FeatureConfig.CALENDAR_LUNAR, "农历显示", "在系统日历中启用本地农历数据"));

            addSection("桌面",
                    new Feature(FeatureConfig.LAUNCHER_ICON_EDIT, "图标和名称编辑", "长按桌面应用图标修改名称与图片"));

            TextView note = text(
                    "更改开关后，重启对应应用进程即可生效；不添加常驻服务、轮询或后台监听。",
                    12, SECONDARY_TEXT, false);
            note.setPadding(dp(4), dp(14), dp(4), dp(4));
            pageContent.addView(note);
        } catch (Throwable error) {
            currentPreferences = null;
            connectionStatus.setText("无法读取模块配置");
            connectionSummary.setText("请确认当前 LSPosed 框架支持 libxposed Service API 102。");
            pageContent.removeAllViews();
        }
    }

    private void addSection(String title, Feature... features) {
        TextView sectionTitle = text(title, 13, SECONDARY_TEXT, true);
        sectionTitle.setPadding(dp(4), dp(18), dp(4), dp(8));
        pageContent.addView(sectionTitle);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBackground());
        pageContent.addView(card, new LinearLayout.LayoutParams(-1, -2));

        for (int i = 0; i < features.length; i++) {
            addFeatureRow(card, features[i]);
            if (i != features.length - 1) {
                View divider = new View(this);
                divider.setBackgroundColor(DIVIDER);
                LinearLayout.LayoutParams dividerParams =
                        new LinearLayout.LayoutParams(-1, dp(1));
                dividerParams.setMargins(dp(16), 0, dp(16), 0);
                card.addView(divider, dividerParams);
            }
        }
    }

    private void addFeatureRow(LinearLayout card, Feature feature) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(12), dp(12));
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1f));

        labels.addView(text(feature.title, 15, PRIMARY_TEXT, false));
        TextView summary = text(feature.summary, 12, SECONDARY_TEXT, false);
        LinearLayout.LayoutParams summaryParams =
                new LinearLayout.LayoutParams(-1, -2);
        summaryParams.topMargin = dp(4);
        labels.addView(summary, summaryParams);

        Switch toggle = new Switch(this);
        toggle.setShowText(false);
        row.addView(toggle, new LinearLayout.LayoutParams(-2, -2));
        toggle.setChecked(currentPreferences == null
                || currentPreferences.getBoolean(feature.key, true));
        final boolean[] reverting = {false};
        toggle.setOnCheckedChangeListener((button, enabled) -> {
            if (reverting[0]) return;
            SharedPreferences prefs = currentPreferences;
            if (prefs == null) return;
            if (!prefs.edit().putBoolean(feature.key, enabled).commit()) {
                reverting[0] = true;
                button.setChecked(!enabled);
                reverting[0] = false;
                Toast.makeText(this, "开关保存失败，请重新连接 Xposed 服务", Toast.LENGTH_SHORT).show();
            }
        });
        row.setOnClickListener(view -> toggle.setChecked(!toggle.isChecked()));
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private GradientDrawable cardBackground() {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(CARD_BACKGROUND);
        drawable.setCornerRadius(dp(16));
        drawable.setStroke(dp(1), DIVIDER);
        return drawable;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}