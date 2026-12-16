package com.jawnos.app;

import android.service.voice.VoiceInteractionService;

/**
 * The top-level half of JawnOS as Android's default assistant.
 *
 * When the user picks JawnOS for the Assistant role (API 29+ RoleManager, or
 * the older voice-input settings screen), the system keeps this service
 * running and asks it to show a session for assist gestures, hotwords and
 * voice actions. It owns no UI and does no listening itself: a session
 * (JawnAssistantSession) hands straight to JawnAssistantActivity, which puts
 * the companion overlay's conversation on screen. Listening and speech
 * recognition stay where they already live, in the overlay's recorder and
 * the WebUI, not here.
 */
public class JawnAssistantService extends VoiceInteractionService {

    @Override
    public void onCreate() {
        super.onCreate();
        JawnLog.append("assistant service: created (default assistant bound)");
    }

    @Override
    public void onReady() {
        super.onReady();
        JawnLog.append("assistant service: ready");
    }

    @Override
    public void onDestroy() {
        JawnLog.append("assistant service: destroyed");
        super.onDestroy();
    }
}
