package ru.mehanik88.efir;

import android.content.Context;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

import static ru.mehanik88.efir.Ui.*;

final class ChannelLogo extends FrameLayout {
    private final Posters images;
    private final TextView initials;
    private final ImageView picture;
    private String primary = "", fallback = "";
    private boolean loading;

    ChannelLogo(Context context, Posters images, int fontSize) {
        super(context);
        this.images = images;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        setBackground(background(context, MINT_PANEL, 8, 0));
        setClipToOutline(true);
        initials = text(context, "", fontSize, MINT, 700);
        initials.setGravity(Gravity.CENTER);
        addView(initials, MATCH, MATCH);
        picture = new ImageView(context);
        picture.setScaleType(ImageView.ScaleType.FIT_CENTER);
        padding(picture, 2, 2, 2, 2);
        addView(picture, MATCH, MATCH);
    }

    void bind(String name, String guideLogo, String playlistLogo) {
        initials.setText(initials(name));
        String first = guideLogo.isEmpty() ? playlistLogo : guideLogo;
        String second = first.equals(playlistLogo) ? "" : playlistLogo;
        if (!primary.equals(first) || !fallback.equals(second)) {
            primary = first;
            fallback = second;
            loading = false;
            picture.setTag(null);
            picture.setImageDrawable(null);
            initials.setVisibility(VISIBLE);
        }
        if (loading || primary.isEmpty() || picture.getDrawable() != null) return;
        loading = true;
        images.load(primary, picture, this::loadFallback, this::showLogo);
    }

    private void loadFallback() {
        if (fallback.isEmpty()) loading = false;
        else images.load(fallback, picture, () -> loading = false, this::showLogo);
    }

    private void showLogo() {
        loading = false;
        initials.setVisibility(INVISIBLE);
    }

    static LinearLayout heading(Context context, Posters images, String name, String guideLogo, String playlistLogo) {
        LinearLayout row = row(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ChannelLogo logo = new ChannelLogo(context, images, 13);
        logo.bind(name, guideLogo, playlistLogo);
        row.addView(logo, dp(context, 36), dp(context, 36));
        gap(row, 10);
        row.addView(text(context, name, 16, WHITE, 700), new LinearLayout.LayoutParams(0, WRAP, 1));
        return row;
    }

    private static String initials(String title) {
        String[] words = title.trim().split("\\s+", 3);
        String first = words[0].isEmpty() ? "•" : new String(Character.toChars(words[0].codePointAt(0)));
        String second = words.length < 2 ? "" : new String(Character.toChars(words[1].codePointAt(0)));
        return (first + second).toUpperCase(Locale.ROOT);
    }
}
