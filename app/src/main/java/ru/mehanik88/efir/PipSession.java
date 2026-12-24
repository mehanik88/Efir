package ru.mehanik88.efir;

import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;

import androidx.media3.common.Player;

final class PipSession implements Player.Listener {
    private final Player player;
    private final MediaSession session;

    PipSession(Context context, Player player) {
        this.player = player;
        session = new MediaSession(context.getApplicationContext(), "EfirPiP");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { player.play(); }
            @Override public void onPause() { player.pause(); }
            @Override public void onSeekTo(long position) {
                if (player.isCurrentMediaItemSeekable()) player.seekTo(position);
            }
            @Override public void onRewind() {
                if (player.isCurrentMediaItemSeekable()) player.seekBack();
            }
            @Override public void onFastForward() {
                if (player.isCurrentMediaItemSeekable()) player.seekForward();
            }
        });
        long duration = player.getDuration();
        if (duration > 0) {
            session.setMetadata(new MediaMetadata.Builder().putLong(MediaMetadata.METADATA_KEY_DURATION, duration).build());
        }
        player.addListener(this);
        update();
        session.setActive(true);
    }

    @Override public void onEvents(Player changed, Player.Events events) { update(); }

    void close() {
        player.removeListener(this);
        session.setCallback(null);
        session.release();
    }

    private void update() {
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE;
        if (player.isCurrentMediaItemSeekable()) {
            actions |= PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_REWIND | PlaybackState.ACTION_FAST_FORWARD;
        }
        int state = PlaybackState.STATE_PAUSED;
        if (player.isPlaying()) state = PlaybackState.STATE_PLAYING;
        else if (player.getPlayWhenReady() && player.getPlaybackState() == Player.STATE_BUFFERING) {
            state = PlaybackState.STATE_BUFFERING;
        }
        session.setPlaybackState(new PlaybackState.Builder().setActions(actions)
                .setState(state, player.getCurrentPosition(), player.isPlaying() ? player.getPlaybackParameters().speed : 0f)
                .build());
    }

}
