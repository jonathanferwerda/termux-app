package com.jawnos.app;

import android.content.Intent;
import android.os.RemoteException;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;

/**
 * Minimal honest stub for the system speech-recognizer path.
 *
 * JawnOS does not recognize speech natively here: listening lives in the
 * companion overlay's recorder and the WebUI conversation (whisper), which
 * the assistant activity opens. So onStartListening launches that activity
 * and then reports ERROR_CLIENT on the callback (the method is
 * Callback.error(int) in the SDK, not onError), rather than pretending to
 * hear. Callers get a clean, immediate failure they can fall back from,
 * and the user still lands in the real conversation.
 */
public class JawnAssistantRecognitionService extends RecognitionService {

    @Override
    public void onCreate() {
        super.onCreate();
        JawnLog.append("assistant recognition service: created");
    }

    @Override
    protected void onStartListening(Intent recognizerIntent, Callback callback) {
        JawnLog.append("assistant recognition service: startListening"
            + " (no native recognition; opening the assistant activity)");
        try {
            Intent intent = new Intent(this, JawnAssistantActivity.class);
            intent.setAction(Intent.ACTION_VOICE_COMMAND);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable t) {
            JawnLog.append("assistant recognition service: activity launch failed: " + t);
        }
        reportError(callback);
    }

    @Override
    protected void onStopListening(Callback callback) {
        JawnLog.append("assistant recognition service: stopListening (no-op stub)");
    }

    @Override
    protected void onCancel(Callback callback) {
        JawnLog.append("assistant recognition service: cancel (no-op stub)");
    }

    @Override
    public void onDestroy() {
        JawnLog.append("assistant recognition service: destroyed");
        super.onDestroy();
    }

    private static void reportError(Callback callback) {
        if (callback == null) { return; }
        try {
            callback.error(SpeechRecognizer.ERROR_CLIENT);
        } catch (RemoteException e) {
            JawnLog.append("assistant recognition service: error callback failed: " + e);
        } catch (Throwable t) {
            JawnLog.append("assistant recognition service: error callback failed: " + t);
        }
    }
}
