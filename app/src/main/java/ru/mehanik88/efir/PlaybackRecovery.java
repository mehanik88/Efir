package ru.mehanik88.efir;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.SystemClock;
import android.view.View;

import androidx.annotation.OptIn;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.HttpDataSource;

@OptIn(markerClass = UnstableApi.class)
final class PlaybackRecovery implements Player.Listener {
    private static final long OFFLINE_NOTICE_DELAY_MS = 3_000;

    private final Player player;
    private final PlaybackErrorPanel panel;
    private final ConnectivityManager connectivity;
    private final Handler handler;
    private final Runnable retry = this::retryPlayback;
    private final Runnable offlineNotice = this::update;
    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) { handler.post(PlaybackRecovery.this::refreshNetwork); }
        @Override public void onLost(Network network) { handler.post(PlaybackRecovery.this::refreshNetwork); }
    };

    private boolean closed, panelEnabled = true, retryScheduled;
    private long offlineSince = -1;
    private int retryCount;

    PlaybackRecovery(Context context, Player player, PlaybackErrorPanel panel) {
        this.player = player;
        this.panel = panel;
        handler = new Handler(player.getApplicationLooper());
        connectivity = context.getApplicationContext().getSystemService(ConnectivityManager.class);
        connectivity.registerDefaultNetworkCallback(networkCallback, handler);
        player.addListener(this);
        refreshNetwork();
    }

    private void refreshNetwork() {
        if (closed) return;
        boolean wasOffline = offlineSince >= 0;
        // A default network can still reach a local IPTV server without validated Internet.
        if (connectivity.getActiveNetwork() != null) offlineSince = -1;
        else if (!wasOffline) offlineSince = SystemClock.elapsedRealtime();
        if (wasOffline && offlineSince < 0 && shouldRetry()) retryPlayback();
        update();
    }

    @Override public void onEvents(Player changed, Player.Events events) { update(); }

    void setPanelEnabled(boolean enabled) {
        panelEnabled = enabled;
        update();
    }

    void close() {
        closed = true;
        handler.removeCallbacksAndMessages(null);
        connectivity.unregisterNetworkCallback(networkCallback);
        player.removeListener(this);
        panel.setVisibility(View.GONE);
    }

    private void update() {
        if (closed) return;
        if (player.getPlaybackState() == Player.STATE_READY || !player.getPlayWhenReady()) retryCount = 0;
        if (shouldRetry()) {
            if (!retryScheduled) {
                retryScheduled = true;
                long delay = Math.min(30_000L, 2_000L << Math.min(retryCount, 4));
                handler.postDelayed(retry, delay);
            }
        } else {
            cancelRetry();
        }

        handler.removeCallbacks(offlineNotice);
        boolean watching = player.getPlayWhenReady() && player.getCurrentMediaItem() != null
                && player.getPlaybackState() != Player.STATE_ENDED;
        PlaybackException error = player.getPlayerError();
        if (panelEnabled && watching && offlineSince >= 0) {
            long remaining = OFFLINE_NOTICE_DELAY_MS - (SystemClock.elapsedRealtime() - offlineSince);
            if (remaining <= 0) {
                panel.showOffline();
                return;
            }
            handler.postDelayed(offlineNotice, remaining);
        } else if (panelEnabled && offlineSince < 0 && error != null && !isRetryable(error)) {
            panel.showError(error);
            return;
        }
        panel.setVisibility(View.GONE);
    }

    private boolean shouldRetry() {
        PlaybackException error = player.getPlayerError();
        return !closed && player.getPlayWhenReady() && player.getCurrentMediaItem() != null
                && error != null && isRetryable(error);
    }

    private void retryPlayback() {
        cancelRetry();
        if (!shouldRetry()) return;
        retryCount = Math.min(retryCount + 1, 4);
        if (player.getPlayerError().errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition();
        }
        player.prepare();
    }

    private void cancelRetry() {
        handler.removeCallbacks(retry);
        retryScheduled = false;
    }

    private static boolean isRetryable(PlaybackException error) {
        switch (error.errorCode) {
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT:
            case PlaybackException.ERROR_CODE_IO_UNSPECIFIED:
            case PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW:
                return true;
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS:
                Throwable cause = error.getCause();
                if (cause instanceof HttpDataSource.InvalidResponseCodeException) {
                    int status = ((HttpDataSource.InvalidResponseCodeException) cause).responseCode;
                    return status == 404 || status == 408 || status == 410 || status == 429 || status >= 500;
                }
                return false;
            default:
                return false;
        }
    }
}
