package ru.mehanik88.efir;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.PlaybackException;

import static ru.mehanik88.efir.Ui.*;

final class PlaybackErrorPanel extends LinearLayout {
    private final TextView message;

    PlaybackErrorPanel(Context context, boolean compact, Runnable retry) {
        super(context);
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_HORIZONTAL);
        setBackground(background(context, PANEL, 18, BORDER));
        int inset = compact ? 6 : 16;
        int verticalInset = compact ? 4 : 17;
        padding(this, inset, verticalInset, inset, verticalInset);
        message = text(context, "", compact ? 12 : 15, WHITE, 500);
        message.setGravity(Gravity.CENTER);
        if (compact) {
            message.setMaxLines(3);
            message.setEllipsize(TextUtils.TruncateAt.END);
        }
        addView(message, MATCH, WRAP);
        gap(this, compact ? 4 : 12);
        TextView button = text(context, "Повторить", 14, DARK_MINT, 700);
        button.setGravity(Gravity.CENTER);
        padding(button, 14, compact ? 0 : 10, 14, compact ? 0 : 10);
        click(button, MINT, 11, 0, retry);
        addView(button, WRAP, dp(context, compact ? 36 : 44));
        setVisibility(GONE);
    }

    void showOffline() {
        showMessage("Нет подключения к сети.");
    }

    void showError(PlaybackException error) {
        showMessage(error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                ? "Сервер отклонил запрос на воспроизведение."
                : "Не удалось воспроизвести поток. Проверьте соединение и попробуйте снова.");
    }

    private void showMessage(String text) {
        if (!TextUtils.equals(message.getText(), text)) message.setText(text);
        setVisibility(VISIBLE);
    }
}
