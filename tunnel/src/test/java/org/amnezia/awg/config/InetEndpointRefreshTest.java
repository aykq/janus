package org.amnezia.awg.config;

import org.junit.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class InetEndpointRefreshTest {
    // A name that cannot exist, so any lookup that skips the given resolver fails.
    private static final String HOST = "server.invalid";

    private static InetAddress address(final int... bytes) throws UnknownHostException {
        final byte[] raw = new byte[bytes.length];
        for (int i = 0; i < bytes.length; ++i)
            raw[i] = (byte) bytes[i];
        return InetAddress.getByAddress(raw);
    }

    private static InetAddress[] offline(final String host) throws UnknownHostException {
        throw new UnknownHostException(host);
    }

    @Test
    public void refreshReplacesTheKnownAddress() throws Exception {
        final InetEndpoint endpoint = InetEndpoint.parse(HOST + ":443");
        endpoint.refresh(host -> new InetAddress[]{address(192, 0, 2, 1)});
        assertEquals("192.0.2.1", endpoint.getResolved().get().getHost());
        endpoint.refresh(host -> new InetAddress[]{address(192, 0, 2, 2)});
        assertEquals("192.0.2.2", endpoint.getResolved().get().getHost());
        assertEquals(443, endpoint.getResolved().get().getPort());
    }

    @Test
    public void failedRefreshKeepsTheLastAddress() throws Exception {
        final InetEndpoint endpoint = InetEndpoint.parse(HOST + ":443");
        endpoint.refresh(host -> new InetAddress[]{address(192, 0, 2, 1)});
        endpoint.refresh(InetEndpointRefreshTest::offline);
        assertEquals("192.0.2.1", endpoint.getResolved().get().getHost());
    }

    @Test
    public void ipv4IsPreferred() throws Exception {
        final InetEndpoint endpoint = InetEndpoint.parse(HOST + ":443");
        final InetAddress v6 = address(0x20, 1, 0xd, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1);
        endpoint.refresh(host -> new InetAddress[]{v6, address(192, 0, 2, 1)});
        assertEquals("192.0.2.1", endpoint.getResolved().get().getHost());
    }

    @Test
    public void numericEndpointsNeedNoLookup() throws Exception {
        final InetEndpoint endpoint = InetEndpoint.parse("192.0.2.9:443");
        endpoint.refresh(host -> {
            fail("looked up a numeric address");
            return new InetAddress[0];
        });
        assertEquals("192.0.2.9", endpoint.getResolved().get().getHost());
    }
}
