package com.jawnos.app;

import android.net.Uri;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccountHandle;
import android.util.Log;

/**
 * The self-managed half of the phone app: Telecom asks this service for the
 * house account's calls, and JawnConnection is the call it gets back.
 *
 * This is deliberately separate from JawnInCallService. The InCallService is
 * the default dialer's screen for carrier calls; a self-managed connection is
 * a call the app itself carries, and it exists so a house call can reach the
 * dialer, Bluetooth, the car and the call log without a SIM call behind it.
 * There is no media transport yet, so a connection is placed, answered, held
 * and ended here and the audio is the next piece of work.
 *
 * The service never logs the request's address.
 */
public class JawnConnectionService extends ConnectionService {

    private static final String LOG_TAG = "JawnConnectionService";

    @Override
    public Connection onCreateOutgoingConnection(PhoneAccountHandle account, ConnectionRequest request) {
        try {
            Uri address = request == null ? null : request.getAddress();
            JawnConnection connection = JawnConnection.outgoing(address);
            Log.i(LOG_TAG, "house call created: outgoing");
            return connection;
        }
        catch (Throwable t) {
            Log.w(LOG_TAG, "could not create the outgoing house call (" + t.getClass().getSimpleName() + ")");
            return failed();
        }
    }

    @Override
    public Connection onCreateIncomingConnection(PhoneAccountHandle account, ConnectionRequest request) {
        try {
            Uri address = request == null ? null : request.getAddress();
            JawnConnection connection = JawnConnection.incoming(address);
            Log.i(LOG_TAG, "house call created: incoming");
            return connection;
        }
        catch (Throwable t) {
            Log.w(LOG_TAG, "could not create the incoming house call (" + t.getClass().getSimpleName() + ")");
            return failed();
        }
    }

    @Override
    public void onCreateIncomingConnectionFailed(PhoneAccountHandle account, ConnectionRequest request) {
        // Telecom refused before asking us for a connection: the account is not
        // allowed for incoming calls, or the call was withdrawn. A sentence is
        // left for voip.status rather than an exception.
        JawnVoip.note("Telecom refused the incoming house call; allow the house account once in Settings > Calls > Calling accounts.");
        Log.w(LOG_TAG, "incoming house call refused by Telecom");
    }

    @Override
    public void onCreateOutgoingConnectionFailed(PhoneAccountHandle account, ConnectionRequest request) {
        JawnVoip.note("Telecom refused the outgoing house call; the house account may not be allowed yet.");
        Log.w(LOG_TAG, "outgoing house call refused by Telecom");
    }

    private static Connection failed() {
        return Connection.createFailedConnection(new DisconnectCause(DisconnectCause.ERROR));
    }
}
