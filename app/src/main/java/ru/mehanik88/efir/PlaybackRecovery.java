package ru.mehanik88.efir;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.SystemClock;
import android.view.View;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.HttpDataSource;

import java.util.Objects;

@OptIn(markerClass = UnstableApi.class)
final class PlaybackRecovery implements Player.Listener {
    private static final long NOTICE_DELAY_MS = 3_000;

    private final Context app;
    private final Player player;
    private final PlaybackErrorPanel panel;
    private final ConnectivityManager connectivity;
    private final Handler handler;
    private final Runnable retry = this::retryPlayback;
    private final Runnable offlineNotice = this::update;
    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) { handler.post(PlaybackRecovery.this::refreshNetwork); }
        @Override public void onLost(Network network) { handler.post(PlaybackRecovery.this::refreshNetwork); }
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
            handler.post(PlaybackRecovery.this::refreshNetwork);
        }
    };

    private boolean closed, retryScheduled, readyBefore, seeking, networkValidated;
    private long offlineSince = -1, waitingSince = -1;
    private MediaItem item;
    private int retryCount;

    PlaybackRecovery(Context context, Player player, PlaybackErrorPanel panel) {
        app = context.getApplicationContext();
        this.player = player;
        this.panel = panel;
        handler = new Handler(player.getApplicationLooper());
        connectivity = app.getSystemService(ConnectivityManager.class);
        connectivity.registerDefaultNetworkCallback(networkCallback, handler);
        player.addListener(this);
        refreshNetwork();
    }

    private void refreshNetwork() {
        if (closed) return;
        boolean wasOffline = offlineSince >= 0;
        boolean wasValidated = networkValidated;
        Network network = connectivity.getActiveNetwork();
        NetworkCapabilities capabilities = network == null ? null : connectivity.getNetworkCapabilities(network);
        networkValidated = capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        if (network != null) offlineSince = -1;
        else if (!wasOffline) offlineSince = SystemClock.elapsedRealtime();
        if (wasOffline != (offlineSince >= 0) || wasValidated != networkValidated) {
            Diagnostics.log(app, "playback_network", "connected=" + (network != null) + " validated=" + networkValidated);
        }
        if ((wasOffline && network != null || !wasValidated && networkValidated) && shouldRetry()) retryPlayback();
        update();
    }

    @Override public void onPlayerError(PlaybackException error) {
        Throwable cause = error.getCause();
        Diagnostics.log(app, "playback_error", "code=" + error.errorCode + " http=" + httpStatus(error)
                + " retryable=" + isRetryable(error) + " cause=" + (cause == null ? "none" : cause.getClass().getSimpleName()));
    }

    @Override public void onEvents(Player changed, Player.Events events) { update(); }

    @Override public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK && readyBefore) {
            seeking = true;
        }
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
        MediaItem current = player.getCurrentMediaItem();
        if (!Objects.equals(item, current)) {
            item = current;
            readyBefore = false;
            seeking = false;
            waitingSince = -1;
        }
        int state = player.getPlaybackState();
        if (state == Player.STATE_READY) {
            readyBefore = true;
            seeking = false;
        }
        boolean watching = player.getPlayWhenReady() && current != null && state != Player.STATE_ENDED;
        PlaybackException error = player.getPlayerError();
        long now = SystemClock.elapsedRealtime();
        // A connected Wi-Fi/VPN route can be unusable for the stream.
        boolean waiting = watching && (error != null || state == Player.STATE_BUFFERING && !seeking
                && (readyBefore || waitingSince >= 0));
        if (!waiting) waitingSince = -1;
        else if (waitingSince < 0) waitingSince = now;

        long lostSince = watching && offlineSince >= 0 ? offlineSince : waitingSince;
        if (lostSince >= 0) {
            long remaining = NOTICE_DELAY_MS - (now - lostSince);
            if (remaining <= 0) {
                if (offlineSince >= 0) panel.showOffline();
                else if (error != null && !isRetryable(error)) panel.showStopped();
                else panel.showSourcePending();
                return;
            }
            handler.postDelayed(offlineNotice, remaining);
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
        int code = player.getPlayerError().errorCode;
        Diagnostics.log(app, "playback_retry", "code=" + code + " backoff_level=" + retryCount);
        if (code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition();
        }
        player.prepare();
    }

    private void cancelRetry() {
        handler.removeCallbacks(retry);
        retryScheduled = false;
    }

    private static int httpStatus(PlaybackException error) {
        Throwable cause = error.getCause();
        return cause instanceof HttpDataSource.InvalidResponseCodeException
                ? ((HttpDataSource.InvalidResponseCodeException) cause).responseCode : 0;
    }

    private static boolean isRetryable(PlaybackException error) {
        switch (error.errorCode) {
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT:
            case PlaybackException.ERROR_CODE_IO_UNSPECIFIED:
            case PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW:
                return true;
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS:
                int status = httpStatus(error);
                return status == 404 || status == 408 || status == 410 || status == 429 || status >= 500;
            default:
                return false;
        }
    }
}
