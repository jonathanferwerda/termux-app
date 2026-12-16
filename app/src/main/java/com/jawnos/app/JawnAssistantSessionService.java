package com.jawnos.app;

import android.os.Bundle;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;

/**
 * Creates the session the system shows for one assist invocation. Each show
 * gets a fresh JawnAssistantSession; it forwards to JawnAssistantActivity
 * rather than drawing a window of its own.
 */
public class JawnAssistantSessionService extends VoiceInteractionSessionService {

    @Override
    public void onCreate() {
        super.onCreate();
        JawnLog.append("assistant session service: created");
    }

    @Override
    public VoiceInteractionSession onNewSession(Bundle args) {
        JawnLog.append("assistant session service: new session"
            + (args == null ? "" : " keys=" + args.keySet()));
        return new JawnAssistantSession(this);
    }

    @Override
    public void onDestroy() {
        JawnLog.append("assistant session service: destroyed");
        super.onDestroy();
    }
}
