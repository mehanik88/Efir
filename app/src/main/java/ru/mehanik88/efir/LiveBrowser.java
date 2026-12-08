package ru.mehanik88.efir;

import android.content.Context;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import static ru.mehanik88.efir.Ui.*;

final class LiveBrowser {
    static final String RECENT = "\nrecent";
    static final class Group {
        final String key, title;
        final int count;

        Group(String key, String title, int count) {
            this.key = key;
            this.title = title;
            this.count = count;
        }
    }

    static List<Group> groups(List<Playlist.Entry> channels, int recentCount) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Playlist.Entry channel : channels) counts.merge(channel.group, 1, Integer::sum);
        List<Group> result = new ArrayList<>();
        result.add(new Group(null, "Все каналы", channels.size()));
        result.add(new Group(RECENT, "Избранное", recentCount));
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            String key = entry.getKey();
            result.add(new Group(key, key.isEmpty() ? "Без группы" : key, entry.getValue()));
        }
        return result;
    }

    static String channelKey(Playlist.Entry channel) { return channel.channelKey(); }

    private final Context context;
    private final Posters channelLogos;
    private final Rows<Group> groupRows;
    private final Rows<Playlist.Entry> channelRows;
    private final Rows<Guide.Programme> programmeRows;
    private final LinearLayout root;
    private final TextView channelTitle, guideStatus;
    private final ChannelLogo selectedLogo;
    private final View watch, refresh;
    private Guide guide = new Guide();
    private long now;
    private Playlist.Entry selected;
    private boolean loading, checked, showPlayButton;

    LiveBrowser(Context context, Posters channelLogos, Consumer<String> selectGroup, Consumer<Playlist.Entry> selectChannel,
                Consumer<Playlist.Entry> play, BiConsumer<Playlist.Entry, Guide.Programme> showProgramme,
                Runnable refreshGuide, boolean playOnTouch) {
        this.context = context;
        this.channelLogos = channelLogos;
        root = row(context);
        root.setGravity(Gravity.TOP);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        padding(root, 12, 4, 12, 8);
        groupRows = new Rows<>(group -> group.title, group -> Integer.toString(group.count), false);
        channelRows = new Rows<>(channel -> channel.title, channel -> {
            Guide.Programme programme = guide.current(channel, now);
            return programme == null ? "" : programme.title;
        }, false, channel -> channel);
        programmeRows = new Rows<>(programme -> {
            String time = MainActivity.format(MainActivity.CLOCK, programme.start) + "–" + MainActivity.format(MainActivity.CLOCK, programme.end);
            return (programme.isOn(now) ? "Сейчас · " : MainActivity.format(MainActivity.SHORT_DATE, programme.start) + " · ")
                    + time + "\n" + programme.title;
        }, programme -> programme.info.description, true);

        LinearLayout groups = pane(22);
        heading(groups, "Группы");
        addList(groups, groupRows, position -> selectGroup.accept(groupRows.getItem(position).key));
        gap(root, 8);
        LinearLayout channels = pane(30);
        heading(channels, "Каналы");
        addList(channels, channelRows, position -> {
            previewChannel(position, selectChannel);
            if (playOnTouch || !channelRows.list.isInTouchMode()) play.accept(channelRows.getItem(position));
        });
        groupRows.list.setId(View.generateViewId());
        channelRows.list.setId(View.generateViewId());
        channelRows.list.setNextFocusLeftId(groupRows.list.getId());
        groupRows.list.setNextFocusRightId(channelRows.list.getId());
        channelRows.list.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (parent.hasFocus() && !parent.isInTouchMode() && position >= 0 && position < channelRows.getCount()) {
                    previewChannel(position, selectChannel);
                }
            }

            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        gap(root, 8);
        LinearLayout schedule = pane(48);
        LinearLayout top = row(context);
        padding(top, 12, 3, 5, 0);
        top.addView(text(context, "Телегид", 16, WHITE, 700), new LinearLayout.LayoutParams(0, WRAP, 1));
        refresh = refreshGuide == null ? null : icon("refresh", "Обновить программу передач", refreshGuide);
        if (refresh != null) {
            top.addView(refresh, dp(context, 44), dp(context, 44));
            gap(top, 5);
        }
        watch = icon("play", "Смотреть выбранный канал", () -> { if (selected != null) play.accept(selected); });
        top.addView(watch, dp(context, 44), dp(context, 44));
        schedule.addView(top, MATCH, WRAP);
        channelTitle = text(context, "", 15, MINT, 700);
        channelTitle.setMaxLines(2);
        LinearLayout station = row(context);
        station.setGravity(Gravity.CENTER_VERTICAL);
        padding(station, 12, 5, 8, 8);
        selectedLogo = new ChannelLogo(context, channelLogos, 12);
        station.addView(selectedLogo, dp(context, 34), dp(context, 34));
        gap(station, 8);
        station.addView(channelTitle, new LinearLayout.LayoutParams(0, WRAP, 1));
        schedule.addView(station, MATCH, WRAP);
        guideStatus = text(context, "", 13, SECONDARY, 400);
        padding(guideStatus, 12, 8, 12, 12);
        schedule.addView(guideStatus, MATCH, WRAP);
        addList(schedule, programmeRows, position -> {
            if (selected == null) return;
            if (programmeRows.list.isInTouchMode()) showProgramme.accept(selected, programmeRows.getItem(position));
            else play.accept(selected);
        });
        channelRows.list.setOnKeyListener((view, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                focusRow(groupRows, groupRows.selected);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (programmeRows.getCount() > 0) programmeRows.list.requestFocus();
                else if (refresh != null && refresh.isEnabled()) refresh.requestFocus();
                else if (watch.isShown()) watch.requestFocus();
                return true;
            }
            return false;
        });
        programmeRows.list.setOnKeyListener((view, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN || keyCode != KeyEvent.KEYCODE_DPAD_LEFT) return false;
            focusCurrentChannel();
            return true;
        });
        watch.setOnKeyListener(this::returnToChannels);
        if (refresh != null) refresh.setOnKeyListener(this::returnToChannels);
        groupRows.list.setOnKeyListener((view, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN || keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) return false;
            focusCurrentChannel();
            return true;
        });
    }

    View view() { return root; }

    private boolean returnToChannels(View view, int key, KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN || key != KeyEvent.KEYCODE_DPAD_LEFT) return false;
        if (view == watch && refresh != null && refresh.isEnabled()) refresh.requestFocus();
        else focusCurrentChannel();
        return true;
    }

    private void focusRow(Rows<?> rows, int position) {
        if (rows.getCount() == 0) return;
        rows.list.requestFocus();
        if (position >= 0) rows.list.setSelection(position);
    }

    void setNavigationTarget(int id) { groupRows.list.setNextFocusLeftId(id); }

    void focusGroups() { focusRow(groupRows, groupRows.selected); }

    void focusCurrentChannel() {
        focusRow(channelRows, channelRows.selected);
    }

    void setPanelTransparency(int percent) {
        int alpha = Math.round(255 * (100 - percent) / 100f);
        for (int i = 0; i < root.getChildCount(); i++) {
            View pane = root.getChildAt(i);
            if (pane.getBackground() != null) pane.getBackground().mutate().setAlpha(alpha);
        }
    }

    void show(List<Group> groups, int groupIndex, List<Playlist.Entry> channels, int channelIndex, Guide guide,
              long now, boolean loading, boolean checked, boolean updating, boolean showPlayButton) {
        boolean refreshRows = this.guide != guide || this.now / 30_000L != now / 30_000L;
        this.guide = guide;
        this.now = now;
        this.loading = loading;
        this.checked = checked;
        this.showPlayButton = showPlayButton;
        Playlist.Entry next = channelIndex < 0 ? null : channels.get(channelIndex);
        boolean changed = next != selected;
        selected = next;
        groupRows.set(groups, groupIndex, false);
        boolean sameChannels = channelRows.items.equals(channels);
        int position = channelRows.selected;
        if (!sameChannels || position < 0 || channelRows.index(position) != channelIndex) position = channelIndex;
        channelRows.set(channels, position, refreshRows);
        if (position >= 0 && (!sameChannels || changed)) channelRows.list.setSelection(position);
        updateSchedule(changed, refreshRows);
        if (refresh != null) {
            refresh.setEnabled(!updating);
            refresh.setAlpha(updating ? .45f : 1f);
        }
    }

    private void previewChannel(int position, Consumer<Playlist.Entry> selectionChanged) {
        Playlist.Entry channel = channelRows.getItem(position);
        if (selected != channel) {
            selected = channel;
            now = System.currentTimeMillis();
            channelRows.highlight(position);
            updateSchedule(true, false);
        }
        selectionChanged.accept(channel);
    }

    private void updateSchedule(boolean channelChanged, boolean refreshRows) {
        List<Guide.Programme> upcoming = new ArrayList<>();
        if (selected != null) {
            for (Guide.Programme programme : guide.schedule(selected)) if (programme.end > now) upcoming.add(programme);
        }
        programmeRows.set(upcoming, -1, refreshRows);
        if (channelChanged && !upcoming.isEmpty()) programmeRows.list.setSelection(0);
        channelTitle.setText(selected == null ? "Выберите канал" : selected.title);
        selectedLogo.setVisibility(selected == null ? View.GONE : View.VISIBLE);
        if (selected == null) selectedLogo.bind("", "", "");
        else selectedLogo.bind(selected.title, guide.logo(selected), selected.logo);
        watch.setVisibility(selected != null && showPlayButton ? View.VISIBLE : View.GONE);
        guideStatus.setVisibility(upcoming.isEmpty() ? View.VISIBLE : View.GONE);
        guideStatus.setText(selected == null ? "В этой подборке нет каналов"
                : guide.scheduleStatus(selected, now, loading, checked));
    }

    private LinearLayout pane(float weight) {
        LinearLayout pane = column(context);
        pane.setBackground(background(context, PANEL, 15, BORDER));
        root.addView(pane, new LinearLayout.LayoutParams(0, MATCH, weight));
        return pane;
    }

    private void heading(LinearLayout pane, String title) {
        TextView heading = text(context, title, 16, WHITE, 700);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        padding(heading, 12, 0, 10, 0);
        pane.addView(heading, MATCH, dp(context, 45));
    }

    private <T> void addList(LinearLayout pane, Rows<T> adapter, IntConsumer select) {
        ListView list = new ListView(context);
        list.setDivider(null);
        list.setDividerHeight(dp(context, 3));
        list.setItemsCanFocus(false);
        android.graphics.drawable.Drawable focus = background(context, android.graphics.Color.TRANSPARENT, 9, MINT);
        android.graphics.drawable.Drawable clear = new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT);
        if (adapter.station != null) list.setVerticalScrollBarEnabled(false);
        list.setSelector(clear);
        list.setOnFocusChangeListener((view, focused) -> list.setSelector(focused ? focus : clear));
        list.setDrawSelectorOnTop(true);
        list.setOnItemClickListener((parent, view, position, id) -> select.accept(position));
        list.setAdapter(adapter);
        adapter.list = list;
        pane.addView(list, new LinearLayout.LayoutParams(MATCH, 0, 1));
    }

    private View icon(String kind, String title, Runnable callback) {
        Ui.Icon button = new Ui.Icon(context, kind, MINT, 21);
        button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        button.setContentDescription(title);
        click(button, MINT_PANEL, 10, BORDER, callback);
        return button;
    }

    private final class Rows<T> extends BaseAdapter {
        private final java.util.function.Function<T, String> title, detail;
        private final boolean expanded;
        private final java.util.function.Function<T, Playlist.Entry> station;
        private List<T> items = Collections.emptyList();
        private int selected = -1;
        private ListView list;

        Rows(java.util.function.Function<T, String> title, java.util.function.Function<T, String> detail, boolean expanded) {
            this(title, detail, expanded, null);
        }

        Rows(java.util.function.Function<T, String> title, java.util.function.Function<T, String> detail,
             boolean expanded, java.util.function.Function<T, Playlist.Entry> station) {
            this.title = title;
            this.detail = detail;
            this.expanded = expanded;
            this.station = station;
        }

        void set(List<T> next, int selected, boolean refresh) {
            if (!refresh && this.selected == selected && items.equals(next)) return;
            this.items = next;
            this.selected = selected;
            notifyDataSetChanged();
        }

        void highlight(int position) {
            int previous = selected;
            selected = position;
            updateHighlight(previous);
            updateHighlight(selected);
        }

        private void updateHighlight(int position) {
            int visible = position - list.getFirstVisiblePosition();
            if (visible >= 0 && visible < list.getChildCount()) {
                list.getChildAt(visible).setBackground(rowBackground(position));
            }
        }

        private android.graphics.drawable.Drawable rowBackground(int position) {
            return position == selected ? background(context, MINT_PANEL, 9, BORDER) : null;
        }

        int index(int position) { return items.isEmpty() ? -1 : position % items.size(); }

        @Override public int getCount() {
            return station != null && items.size() > 1 ? Integer.MAX_VALUE : items.size();
        }

        @Override public T getItem(int position) { return items.get(index(position)); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            Lines lines;
            if (recycled == null) {
                LinearLayout item = row(context);
                item.setGravity(Gravity.CENTER_VERTICAL);
                item.setMinimumHeight(dp(context, 49));
                padding(item, 10, 7, 9, 7);
                TextView head = text(context, "", 14, WHITE, 700);
                head.setMaxLines(3);
                head.setEllipsize(android.text.TextUtils.TruncateAt.END);
                LinearLayout copy = column(context);
                copy.addView(head, MATCH, WRAP);
                TextView body = text(context, "", 12, SECONDARY, 400);
                body.setMaxLines(expanded ? 5 : 2);
                body.setEllipsize(android.text.TextUtils.TruncateAt.END);
                padding(body, 0, 4, 0, 0);
                copy.addView(body, MATCH, WRAP);
                ChannelLogo logo = station == null ? null : new ChannelLogo(context, channelLogos, 11);
                if (logo != null) {
                    item.addView(logo, dp(context, 31), dp(context, 31));
                    gap(item, 7);
                }
                item.addView(copy, new LinearLayout.LayoutParams(0, WRAP, 1));
                lines = new Lines(item, head, body, logo);
                item.setTag(lines);
            } else lines = (Lines) recycled.getTag();
            T item = getItem(position);
            if (station != null) {
                Playlist.Entry channel = station.apply(item);
                lines.logo.bind(channel.title, guide.logo(channel), channel.logo);
            }
            lines.head.setText(title.apply(item));
            String sub = detail.apply(item);
            lines.body.setText(sub);
            lines.body.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);
            lines.root.setBackground(rowBackground(position));
            return lines.root;
        }
    }

    private static final class Lines {
        final View root;
        final TextView head, body;
        final ChannelLogo logo;
        Lines(View root, TextView head, TextView body, ChannelLogo logo) {
            this.root = root;
            this.head = head;
            this.body = body;
            this.logo = logo;
        }
    }
}
