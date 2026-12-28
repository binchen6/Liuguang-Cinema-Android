package com.fongmi.android.tv;

import com.github.catvod.proxy.Proxy;

/** Minimal FongMi Server shim. */
public final class Server {
    private static final Server INSTANCE = new Server();
    public static Server get() { return INSTANCE; }
    public int getPort() { return Proxy.getPort(); }
    public String getAddress() { return Proxy.getUrl(); }
    public String getAddress(boolean local) { return Proxy.getUrl(local); }
}
