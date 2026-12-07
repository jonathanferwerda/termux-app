package com.jawnos.app;

import android.net.VpnService;
import android.util.Log;

import libtailscale.ParcelFileDescriptor;
import libtailscale.VPNServiceBuilder;

/** The Go backend's view of Android's {@link VpnService.Builder}. */
public class JawnTailnetBuilder implements VPNServiceBuilder {
    private static final String TAG = "JawnTailnetBuilder";
    private final VpnService.Builder builder;

    public JawnTailnetBuilder(VpnService.Builder builder) {
        this.builder = builder;
    }

    @Override
    public void setMTU(int mtu) {
        builder.setMtu(mtu);
        Log.i(TAG, "setMTU " + mtu);
    }

    @Override
    public void addAddress(String address, int prefixLength) {
        builder.addAddress(address, prefixLength);
        Log.i(TAG, "addAddress " + address + "/" + prefixLength);
    }

    @Override
    public void addDNSServer(String address) {
        builder.addDnsServer(address);
        Log.i(TAG, "addDNSServer " + address);
    }

    @Override
    public void addSearchDomain(String domain) {
        builder.addSearchDomain(domain);
        Log.i(TAG, "addSearchDomain " + domain);
    }

    @Override
    public void addRoute(String address, int prefixLength) {
        builder.addRoute(address, prefixLength);
        Log.i(TAG, "addRoute " + address + "/" + prefixLength);
    }

    @Override
    public void excludeRoute(String address, int prefixLength) {
        // VpnService.Builder.excludeRoute needs API 33; the house has no split
        // routes that require it, so leaving the route in is correct here.
    }

    @Override
    public ParcelFileDescriptor establish() {
        android.os.ParcelFileDescriptor pfd;
        try {
            pfd = builder.establish();
        } catch (Throwable t) {
            Log.e(TAG, "establish threw " + t.getClass().getSimpleName() + ": " + t.getMessage());
            throw t;
        }
        Log.i(TAG, "establish -> " + (pfd == null ? "null" : ("fd=" + pfd.getFd())));
        return pfd == null ? null : new JawnTailnetParcel(pfd);
    }
}
