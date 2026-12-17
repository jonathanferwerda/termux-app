package com.jawnos.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;

import androidx.credentials.CreateCredentialResponse;
import androidx.credentials.CreatePublicKeyCredentialRequest;
import androidx.credentials.CreatePublicKeyCredentialResponse;
import androidx.credentials.Credential;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.GetPublicKeyCredentialOption;
import androidx.credentials.PublicKeyCredential;
import androidx.credentials.exceptions.CreateCredentialException;
import androidx.credentials.exceptions.GetCredentialException;

import org.json.JSONObject;

/**
 * The Activity half of auth.passkey_create / auth.passkey_get.
 *
 * <p>Credential Manager's selector is a system UI, but its calls still belong to
 * an Activity, so DeviceService starts this translucent one and the answer goes
 * back in-process through {@link JawnPasskeys#deliver}. Below API 34 the result
 * is {ok:false,error:"unsupported"}; nothing crashes and no UI opens.
 *
 * <p>The passkey types come from androidx.credentials, which wraps Android 14's
 * system Credential Manager (and the pre-14 provider path). The request and
 * response JSON are passed through untouched and never logged.
 *
 * <p>The origin is optional. When the caller supplies one it is passed as
 * given; when it does not, the no-origin form is used, which binds the
 * credential to this app. No origin is ever invented here.
 */
public class JawnCredentialActivity extends Activity {

    private String requestId;
    private boolean answered;
    private CancellationSignal signal;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent intent = getIntent();
        requestId = intent == null ? null : intent.getStringExtra(JawnPasskeys.EXTRA_REQUEST_ID);
        if (requestId == null || requestId.isEmpty()) {
            finish();
            return;
        }
        String mode = intent.getStringExtra(JawnPasskeys.EXTRA_MODE);
        String json = intent.getStringExtra(JawnPasskeys.EXTRA_JSON);
        String origin = trimToNull(intent.getStringExtra(JawnPasskeys.EXTRA_ORIGIN));

        if (Build.VERSION.SDK_INT < 34) {
            answer(error("unsupported"));
            return;
        }
        if (json == null || json.trim().isEmpty()) {
            answer(error("json required"));
            return;
        }

        CredentialManager manager;
        try {
            manager = CredentialManager.create(this);
        }
        catch (Throwable t) {
            answer(error(reason(t)));
            return;
        }
        if (manager == null) {
            answer(error("unsupported"));
            return;
        }

        signal = new CancellationSignal();
        try {
            if (JawnPasskeys.MODE_CREATE.equals(mode)) {
                create(manager, json, origin);
            }
            else if (JawnPasskeys.MODE_GET.equals(mode)) {
                get(manager, json, origin);
            }
            else {
                answer(error("mode must be create or get"));
            }
        }
        catch (RuntimeException e) {
            // A non-privileged app cannot set an origin on API 34+: the platform
            // checks android.permission.CREDENTIAL_MANAGER_SET_ORIGIN when the
            // request reaches Credential Manager. Report the refusal instead of
            // dropping the origin and binding a passkey to the wrong relying
            // party.
            answer(error(reason(e)));
        }
    }

    private void create(CredentialManager manager, String json, String origin) {
        CreatePublicKeyCredentialRequest request = origin == null
            ? new CreatePublicKeyCredentialRequest(json)
            : new CreatePublicKeyCredentialRequest(json, null, false, origin);
        manager.createCredentialAsync(this, request, signal, getMainExecutor(),
            new CredentialManagerCallback<CreateCredentialResponse, CreateCredentialException>() {
                @Override
                public void onResult(CreateCredentialResponse response) {
                    String registration = response instanceof CreatePublicKeyCredentialResponse
                        ? ((CreatePublicKeyCredentialResponse) response).getRegistrationResponseJson()
                        : null;
                    answer(registration == null || registration.isEmpty()
                        ? error("no registration response")
                        : success(registration));
                }

                @Override
                public void onError(CreateCredentialException e) {
                    answer(error(reason(e)));
                }
            });
    }

    private void get(CredentialManager manager, String json, String origin) {
        GetCredentialRequest.Builder builder = new GetCredentialRequest.Builder()
            .addCredentialOption(new GetPublicKeyCredentialOption(json));
        if (origin != null) {
            builder.setOrigin(origin);
        }
        manager.getCredentialAsync(this, builder.build(), signal, getMainExecutor(),
            new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
                @Override
                public void onResult(GetCredentialResponse response) {
                    Credential credential = response == null ? null : response.getCredential();
                    String authentication = credential instanceof PublicKeyCredential
                        ? ((PublicKeyCredential) credential).getAuthenticationResponseJson()
                        : null;
                    answer(authentication == null || authentication.isEmpty()
                        ? error("no credential")
                        : success(authentication));
                }

                @Override
                public void onError(GetCredentialException e) {
                    answer(error(reason(e)));
                }
            });
    }

    private static String trimToNull(String value) {
        if (value == null) { return null; }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** The failure text the bridge reports: the provider's own words, or its type. */
    private static String reason(Throwable t) {
        if (t == null) { return "failed"; }
        String message = null;
        if (t instanceof CreateCredentialException) {
            CreateCredentialException e = (CreateCredentialException) t;
            message = asText(e.getErrorMessage());
            if (message == null) { message = e.getType(); }
        }
        else if (t instanceof GetCredentialException) {
            GetCredentialException e = (GetCredentialException) t;
            message = asText(e.getErrorMessage());
            if (message == null) { message = e.getType(); }
        }
        if (message == null) { message = t.getMessage(); }
        message = asText(message);
        if (message == null) { return "failed"; }
        return message.length() > 200 ? message.substring(0, 200) : message;
    }

    private static String asText(Object value) {
        if (value == null) { return null; }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private static JSONObject success(String responseJson) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", true);
            result.put("response_json", responseJson);
        }
        catch (Throwable ignored) { }
        return result;
    }

    private static JSONObject error(String why) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", false);
            result.put("error", why == null ? "failed" : why);
        }
        catch (Throwable ignored) { }
        return result;
    }

    private void answer(JSONObject result) {
        if (answered) { return; }
        answered = true;
        JawnPasskeys.deliver(requestId, result);
        finish();
    }

    @Override
    protected void onDestroy() {
        if (!answered) {
            answered = true;
            if (signal != null) {
                try {
                    signal.cancel();
                }
                catch (Throwable ignored) { }
            }
            JawnPasskeys.deliver(requestId, error("cancelled"));
        }
        super.onDestroy();
    }
}
