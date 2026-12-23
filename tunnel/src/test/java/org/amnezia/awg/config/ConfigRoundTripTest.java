/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.amnezia.awg.backend.SplitPlan;
import org.junit.Ignore;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

public class ConfigRoundTripTest {
    private static final String PRIVATE = "TFlmmEUC7V7VtiDYLKsbP5rySTKLIZq1yn8lMqK83wo=";
    private static final String PUBLIC = "vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg=";
    private static final String OTHER = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=";

    private static final String FULL = String.join("\n",
            "[Interface]",
            "Address = 10.0.0.2/32, 2001:db8::2/128",
            "DNS = 10.0.0.1, corp.example",
            "ExcludedApplications = org.a, org.b",
            "ListenPort = 51820",
            "MTU = 1380",
            "Jc = 4",
            "Jmin = 40",
            "Jmax = 70",
            "S1 = 11",
            "S2 = 12",
            "S3 = 13",
            "S4 = 14",
            "H1 = 101",
            "H2 = 102",
            "H3 = 103",
            "H4 = 104",
            "I1 = <b 0x01>",
            "I2 = <b 0x02>",
            "I3 = <b 0x03>",
            "I4 = <b 0x04>",
            "I5 = <b 0x05>",
            "HeaderProtectionKey = " + OTHER,
            "ContentPaddingAddition = 1-9",
            "RekeyAfterTime = 120",
            "RekeyTimeout = 5",
            "RejectAfterTime = 180",
            "KeepaliveTimeout = 10",
            "MaxHandshakeAttempts = 18",
            "RandomTrailers = on",
            "DisableCookies = off",
            "PrivateKey = " + PRIVATE,
            "",
            "[Peer]",
            "AllowedIPs = 0.0.0.0/0, ::/0",
            "Endpoint = 192.0.2.1:51820",
            "PersistentKeepalive = 22-30",
            "PreSharedKey = " + OTHER,
            "PublicKey = " + PUBLIC,
            "");

    private static Config parse(final String text) throws IOException, BadConfigException {
        return Config.parse(new BufferedReader(new StringReader(text)));
    }

    private static String minimal(final String interfaceLines, final String peerLines) {
        return "[Interface]\nPrivateKey = " + PRIVATE + "\n" + interfaceLines
                + "\n[Peer]\nPublicKey = " + PUBLIC + "\n" + peerLines;
    }

    private static void assertRejected(final String text) throws IOException {
        try {
            parse(text);
            fail("accepted: " + text);
        } catch (final BadConfigException ignored) {
        }
    }

    private static String hex(final String base64) {
        final StringBuilder sb = new StringBuilder();
        for (final byte b : Base64.getDecoder().decode(base64))
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    @Test
    public void savedConfigKeepsEveryAttribute() throws Exception {
        final Config config = parse(FULL);
        final String written = config.toAwgQuickString();
        for (final String line : FULL.split("\n"))
            if (!line.startsWith("Address") && !line.startsWith("AllowedIPs"))
                assertTrue("lost line: " + line, Arrays.asList(written.split("\n")).contains(line));
        assertEquals(written, parse(written).toAwgQuickString());
        assertEquals(config.toAwgUserspaceString(), parse(written).toAwgUserspaceString());
    }

    @Test
    public void backendReceivesEveryValueUnderItsOwnKey() throws Exception {
        final List<String> lines = Arrays.asList(parse(FULL).toAwgUserspaceString().split("\n"));
        for (final String expected : new String[]{
                "private_key=" + hex(PRIVATE), "listen_port=51820", "jc=4", "jmin=40", "jmax=70",
                "s1=11", "s2=12", "s3=13", "s4=14", "h1=101", "h2=102", "h3=103", "h4=104",
                "i1=<b 0x01>", "i2=<b 0x02>", "i3=<b 0x03>", "i4=<b 0x04>", "i5=<b 0x05>",
                "header_protection_key=" + hex(OTHER), "content_padding_addition=1-9",
                "rekey_after_time=120", "rekey_timeout=5", "reject_after_time=180",
                "keepalive_timeout=10", "max_handshake_attempts=18", "random_trailers=1", "disable_cookies=0",
                "replace_peers=true", "public_key=" + hex(PUBLIC), "allowed_ip=0.0.0.0/0",
                "endpoint=192.0.2.1:51820", "persistent_keepalive_interval=22-30", "preshared_key=" + hex(OTHER)})
            assertTrue("missing " + expected, lines.contains(expected));
        final int peerStart = lines.indexOf("public_key=" + hex(PUBLIC));
        assertTrue(lines.indexOf("replace_peers=true") < peerStart);
        for (final String key : new String[]{"allowed_ip=", "endpoint=", "preshared_key="})
            for (int i = 0; i < peerStart; ++i)
                assertFalse("peer key before public_key", lines.get(i).startsWith(key));
    }

    @Test
    public void onAndOffSwitchesReachBackendAsOneAndZero() throws Exception {
        for (final String value : new String[]{"on", "ON", "1", "true", "yes"})
            assertTrue(value, parse(minimal("RandomTrailers = " + value + "\n", "")).toAwgUserspaceString().contains("random_trailers=1\n"));
        for (final String value : new String[]{"off", "0", "false", "no"})
            assertTrue(value, parse(minimal("DisableCookies = " + value + "\n", "")).toAwgUserspaceString().contains("disable_cookies=0\n"));
    }

    @Test
    public void includedAndExcludedApplicationsTogetherAreRejected() throws IOException {
        assertRejected(minimal("IncludedApplications = org.a\nExcludedApplications = org.b\n", ""));
    }

    @Test
    public void outOfRangeNumbersAreRejected() throws IOException {
        assertRejected(minimal("ListenPort = 65536\n", ""));
        assertRejected(minimal("ListenPort = -1\n", ""));
        assertRejected(minimal("MTU = -1\n", ""));
        assertRejected(minimal("Address = 10.0.0.2/33\n", ""));
        assertRejected(minimal("Address = 2001:db8::2/129\n", ""));
        assertRejected(minimal("", "AllowedIPs = 0.0.0.0/64\n"));
        assertRejected(minimal("", "Endpoint = 192.0.2.1:70000\n"));
        assertRejected(minimal("", "Endpoint = 192.0.2.1\n"));
    }

    @Test
    public void endpointWithPathOrQueryIsRejected() throws IOException {
        assertRejected(minimal("", "Endpoint = 192.0.2.1:51820/x\n"));
        assertRejected(minimal("", "Endpoint = 192.0.2.1:51820?x=1\n"));
    }

    @Test
    public void ipv6EndpointSurvivesSaving() throws Exception {
        final Config config = parse(minimal("", "Endpoint = [2001:db8::1]:51820\n"));
        assertTrue(config.toAwgQuickString().contains("Endpoint = [2001:db8::1]:51820\n"));
        assertEquals(config.getPeers(), parse(config.toAwgQuickString()).getPeers());
        assertTrue(config.toAwgUserspaceString().contains("endpoint=[2001:db8:0:0:0:0:0:1]:51820\n"));
    }

    @Test
    public void commentsAreIgnored() throws Exception {
        final Config config = parse("# header\n[Interface] # main\nPrivateKey = " + PRIVATE
                + " # secret\n#MTU = 9000\n[Peer]\nPublicKey = " + PUBLIC + "\n");
        assertFalse(config.getInterface().getMtu().isPresent());
    }

    @Test
    public void eachPeerKeepsOnlyItsOwnValues() throws Exception {
        final Config config = parse(minimal("", "AllowedIPs = 10.1.0.0/16\nEndpoint = 192.0.2.1:1\n")
                + "[Peer]\nPublicKey = " + OTHER + "\nAllowedIPs = 10.2.0.0/16\n");
        assertEquals(2, config.getPeers().size());
        assertFalse(config.getPeers().get(1).getEndpoint().isPresent());
        assertEquals(Collections.singleton(InetNetwork.parse("10.2.0.0/16")), config.getPeers().get(1).getAllowedIps());
    }

    @Test
    public void zeroAndOffMeanUnset() throws Exception {
        final Config config = parse(minimal("MTU = 0\nListenPort = 0\n", "PersistentKeepalive = off\n"));
        assertFalse(config.getInterface().getMtu().isPresent());
        assertFalse(config.getInterface().getListenPort().isPresent());
        assertFalse(config.getPeers().get(0).getPersistentKeepalive().isPresent());
    }

    @Test
    public void keysAreRecognisedUnderTurkishLocale() throws Exception {
        final Locale previous = Locale.getDefault();
        Locale.setDefault(new Locale("tr", "TR"));
        try {
            final Config config = parse("[INTERFACE]\nPRIVATEKEY = " + PRIVATE + "\nLISTENPORT = 5\nI1 = x\n"
                    + "[PEER]\nPUBLICKEY = " + PUBLIC + "\nALLOWEDIPS = 0.0.0.0/0\nENDPOINT = 192.0.2.1:1\n");
            assertEquals(Integer.valueOf(5), config.getInterface().getListenPort().get());
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    public void dnsSearchDomainsSurviveSavingNextToAServer() throws Exception {
        final Config config = parse(minimal("DNS = 10.0.0.1, corp.example\n", ""));
        assertEquals(Collections.singleton("corp.example"), config.getInterface().getDnsSearchDomains());
        assertEquals(config.getInterface().getDnsSearchDomains(), parse(config.toAwgQuickString()).getInterface().getDnsSearchDomains());
    }

    @Ignore("BUG: KeyPair has no equals, so identical configs compare unequal and an unchanged save restarts the tunnel")
    @Test
    public void identicalConfigsAreEqual() throws Exception {
        assertEquals(parse(FULL), parse(FULL));
    }

    @Ignore("BUG: DNS line with only search domains is dropped when the config is saved")
    @Test
    public void dnsSearchDomainsSurviveSavingWithoutAServer() throws Exception {
        final Config config = parse(minimal("DNS = corp.example\n", ""));
        assertEquals(config.getInterface().getDnsSearchDomains(), parse(config.toAwgQuickString()).getInterface().getDnsSearchDomains());
    }

    @Ignore("BUG: negative prefix length is accepted and silently becomes a host route")
    @Test
    public void negativeMaskIsRejected() throws IOException {
        assertRejected(minimal("", "AllowedIPs = 10.0.0.0/-8\n"));
    }

    @Ignore("BUG: an empty IncludedApplications line yields one blank app and cancels every exclusion")
    @Test
    public void emptyIncludedApplicationsDoesNotCancelExclusions() throws Exception {
        final Interface iface = parse(minimal("IncludedApplications =\n", "")).getInterface();
        final SplitPlan plan = new SplitPlan(new LinkedHashSet<>(Collections.singleton("org.bank")),
                Collections.emptySet(), Collections.emptyList(), null)
                .merge(iface.getExcludedApplications(), iface.getIncludedApplications());
        assertEquals(Collections.singleton("org.bank"), plan.getExcludedApps());
    }

    @Test
    public void configAppListsMergeWithTheSplitPlanWithoutMixingModes() {
        final SplitPlan plan = new SplitPlan(Collections.singleton("plan.excluded"), Collections.emptySet(),
                Collections.emptyList(), null);
        assertEquals(new LinkedHashSet<>(Arrays.asList("conf.excluded", "plan.excluded")),
                plan.merge(Collections.singleton("conf.excluded"), Collections.emptySet()).getExcludedApps());
        final SplitPlan included = plan.merge(Collections.emptySet(), Collections.singleton("conf.included"));
        assertEquals(Collections.singleton("conf.included"), included.getIncludedApps());
        assertTrue(included.getExcludedApps().isEmpty());
    }
}
