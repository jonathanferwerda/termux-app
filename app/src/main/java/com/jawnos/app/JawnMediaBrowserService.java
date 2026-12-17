package com.jawnos.app;

import android.media.browse.MediaBrowser;
import android.media.session.MediaSession;
import android.os.Bundle;
import android.service.media.MediaBrowserService;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * The browsing face of {@link JawnMedia}.
 *
 * A MediaSession on its own is invisible to most of the system's media
 * surfaces: Android Auto, the Assistant and the media resumption picker look
 * for a MediaBrowserService and read its session token. This service is that
 * door and nothing more - the root is the single id "jawn" and its children
 * are empty, because the house's Music hands a clip to the app through the
 * device bridge's {@code media.*} verbs rather than browsing a catalog.
 *
 * Exported is required by the platform (a browser is another app), so the
 * root is deliberately empty and carries no token of its own: nothing can be
 * started from here, and playback is still gated by the bridge's token.
 */
public final class JawnMediaBrowserService extends MediaBrowserService {

    private static final String LOG_TAG = "JawnMediaBrowser";
    private static final String ROOT_ID = "jawn";

    @Override
    public void onCreate() {
        super.onCreate();
        JawnMedia media = JawnMedia.get(this);
        MediaSession.Token token = media == null ? null : media.sessionToken();
        if (token == null) {
            Log.w(LOG_TAG, "no media session to publish");
            return;
        }
        // The platform refuses a second call, so the token is set once here;
        // a later JawnMedia.releaseAll() leaves this service holding a dead
        // token until the process (and this service) is rebuilt.
        setSessionToken(token);
    }

    @Override
    public BrowserRoot onGetRoot(String clientPackageName, int clientUid, Bundle rootHints) {
        return new BrowserRoot(ROOT_ID, null);
    }

    @Override
    public void onLoadChildren(String parentId, Result<List<MediaBrowser.MediaItem>> result) {
        result.sendResult(new ArrayList<MediaBrowser.MediaItem>());
    }
}
