package com.hideappicon;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CompoundButton;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 应用列表适配器。
 *
 * <p>每行：图标、应用名（包名作为辅助行，同名时用于区分）、隐藏开关、明确的"打开"按钮。
 *
 * <p>开关只表达"是否记录为隐藏"这一意图；真正的写入由界面通过 {@link ConfigStore} 完成，
 * 失败时界面会把列表重新绑定回旧状态（回滚）。
 */
public class AppListAdapter extends BaseAdapter {

    /** 列表交互回调。 */
    public interface Callbacks {
        /** 用户切换了某个应用的隐藏开关。 */
        void onToggleHidden(LaunchableApp app, boolean hide);

        /** 用户点击条目或"打开"按钮，要求在本模块内打开该应用。 */
        void onLaunch(LaunchableApp app);
    }

    private final Context context;
    private final LayoutInflater inflater;
    private final Callbacks callbacks;

    private final List<LaunchableApp> items = new ArrayList<>();
    private Map<String, Drawable> icons = Collections.emptyMap();
    private Set<String> protectedPackages = Collections.emptySet();
    private HiddenSet hiddenSet = new HiddenSet();

    public AppListAdapter(Context context, Callbacks callbacks) {
        this.context = context;
        this.inflater = LayoutInflater.from(context);
        this.callbacks = callbacks;
    }

    public void submit(List<LaunchableApp> apps) {
        items.clear();
        if (apps != null) {
            items.addAll(apps);
        }
        notifyDataSetChanged();
    }

    public void setIcons(Map<String, Drawable> icons) {
        this.icons = icons == null ? Collections.<String, Drawable>emptyMap() : icons;
    }

    public void setProtectedPackages(Set<String> protectedPackages) {
        this.protectedPackages = protectedPackages == null
                ? Collections.<String>emptySet()
                : protectedPackages;
        notifyDataSetChanged();
    }

    public void setHiddenSet(HiddenSet hiddenSet) {
        this.hiddenSet = hiddenSet == null ? new HiddenSet() : hiddenSet;
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return items.size();
    }

    @Override
    public LaunchableApp getItem(int position) {
        return items.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        ViewHolder holder;
        if (convertView == null) {
            convertView = inflater.inflate(R.layout.item_app, parent, false);
            holder = new ViewHolder();
            holder.icon = convertView.findViewById(R.id.appIcon);
            holder.label = convertView.findViewById(R.id.appLabel);
            holder.packageName = convertView.findViewById(R.id.appPackage);
            holder.hint = convertView.findViewById(R.id.appHint);
            holder.openButton = convertView.findViewById(R.id.openButton);
            holder.toggle = convertView.findViewById(R.id.switchHide);
            convertView.setTag(holder);
        } else {
            holder = (ViewHolder) convertView.getTag();
        }

        final LaunchableApp app = getItem(position);
        final boolean isProtected = protectedPackages.contains(app.packageName);
        final boolean launchable = app.isLaunchable();
        final String displayName = app.label.isEmpty() ? app.packageName : app.label;

        holder.label.setText(displayName);
        // 包名常驻辅助行：同名应用靠它区分。
        holder.packageName.setText(app.packageName);

        if (isProtected) {
            holder.hint.setText(R.string.item_protected_hint);
            holder.hint.setVisibility(View.VISIBLE);
        } else if (!launchable) {
            holder.hint.setText(R.string.item_no_entry_hint);
            holder.hint.setVisibility(View.VISIBLE);
        } else {
            holder.hint.setVisibility(View.GONE);
        }

        Drawable icon = icons.get(app.packageName);
        holder.icon.setImageDrawable(icon);

        // 复用视图时必须先摘掉监听器，否则 setChecked 会触发旧条目的回调。
        holder.toggle.setOnCheckedChangeListener(null);
        holder.toggle.setChecked(hiddenSet.contains(app.packageName));
        holder.toggle.setEnabled(!isProtected);
        holder.toggle.setContentDescription(context.getString(
                isProtected ? R.string.a11y_hide_switch_protected : R.string.a11y_hide_switch,
                displayName));
        holder.toggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (callbacks != null) {
                    callbacks.onToggleHidden(app, isChecked);
                }
            }
        });

        holder.openButton.setContentDescription(
                context.getString(R.string.a11y_open_button, displayName));
        holder.openButton.setEnabled(launchable);
        holder.openButton.setAlpha(launchable ? 1f : 0.4f);
        holder.openButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (callbacks != null) {
                    callbacks.onLaunch(app);
                }
            }
        });

        convertView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (callbacks != null) {
                    callbacks.onLaunch(app);
                }
            }
        });

        return convertView;
    }

    private static final class ViewHolder {
        ImageView icon;
        TextView label;
        TextView packageName;
        TextView hint;
        ImageButton openButton;
        Switch toggle;
    }
}
