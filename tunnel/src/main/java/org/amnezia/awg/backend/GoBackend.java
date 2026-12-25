/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package org.amnezia.awg.backend;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.IpPrefix;
import android.net.Network;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.OsConstants;
import android.util.Log;

import org.amnezia.awg.backend.BackendException.Reason;
import org.amnezia.awg.backend.Tunnel.State;
import org.amnezia.awg.util.SharedLibraryLoader;
import org.amnezia.awg.config.Config;
import org.amnezia.awg.config.InetEndpoint;
import org.amnezia.awg.config.InetNetwork;
import org.amnezia.awg.config.Peer;
import org.amnezia.awg.crypto.Key;
import org.amnezia.awg.crypto.KeyFormatException;
import org.amnezia.awg.util.NonNullForAll;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import androidx.annotation.Nullable;
import androidx.collection.ArraySet;

import static org.amnezia.awg.GoBackend.*;

/**
 * Implementation of {@link Backend} that uses the amneziawg-go userspace implementation to provide
 * AmneziaWG tunnels.
 */
@NonNullForAll
public final class GoBackend implements Backend {
    private static final int DNS_RESOLUTION_RETRIES = 10;
    private static final String TAG = "AmneziaWG/GoBackend";
    @Nullable private static AlwaysOnCallback alwaysOnCallback;
    @Nullable private static SplitTunnelProvider splitTunnelProvider;
    private static volatile GhettoCompletableFuture<VpnService> vpnService = new GhettoCompletableFuture<>();
    private static final long SERVICE_STOP_TIMEOUT_MS = 2000;
    private static final long HANDSHAKE_WATCHDOG_MS = 6000;
    private static final int HANDSHAKE_WATCHDOG_MAX_RETRIES = 2;
    private static final long LIVENESS_POLL_MS = 2000;
    private static final long LIVENESS_STALL_MS = 20000;
    private static final long LIVENESS_MIN_TX_BYTES = 600;
    private static final int LIVENESS_MAX_RETRIES = 3;
    private static final long ANY_GENERATION = -1;
    private static final long[] START_RETRY_DELAYS_MS = {1000, 2000, 5000, 10000, 30000};
    private volatile int watchdogRetries;
    private volatile int livenessRetries;
    private int startFailures;
    private long reconnectRequests;
    private final Context context;
    // Guards the fields below against onDestroy(), which must not wait for the lock of this object: stopService() holds that while waiting for it.
    private final Object stateLock = new Object();
    // Handles are reused by the native side, so only this tells one device from the next.
    private volatile long generation;
    // An interface without a device: traffic waits in it instead of leaving unprotected.
    @Nullable private ParcelFileDescriptor blockedTun;
    @Nullable private volatile Config currentConfig;
    @Nullable private volatile Tunnel currentTunnel;
    private volatile int currentTunnelHandle = -1;
    @Nullable private volatile Thread statusThread;
    @Nullable private StatusCallback statusCallback;

    /**
     * Public constructor for GoBackend.
     *
     * @param context An Android {@link Context}
     */
    public GoBackend(final Context context) {
        SharedLibraryLoader.loadSharedLibrary(context, "wg-go");
        this.context = context;
    }

    /**
     * Sets the provider of the split tunnel plan (apps and routes) applied when a tunnel comes up.
     */
    public static void setSplitTunnelProvider(@Nullable final SplitTunnelProvider provider) {
        splitTunnelProvider = provider;
    }

    /**
     * Set a {@link AlwaysOnCallback} to be invoked when {@link VpnService} is started by the
     * system's Always-On VPN mode.
     *
     * @param cb Callback to be invoked
     */
    public static void setAlwaysOnCallback(final AlwaysOnCallback cb) {
        alwaysOnCallback = cb;
    }



    /**
     * Method to get the names of running tunnels.
     *
     * @return A set of string values denoting names of running tunnels.
     */
    @Override
    public Set<String> getRunningTunnelNames() {
        if (currentTunnel != null) {
            final Set<String> runningTunnels = new ArraySet<>();
            runningTunnels.add(currentTunnel.getName());
            return runningTunnels;
        }
        return Collections.emptySet();
    }

    /**
     * Get the associated {@link State} for a given {@link Tunnel}.
     *
     * @param tunnel The tunnel to examine the state of.
     * @return {@link State} associated with the given tunnel.
     */
    @Override
    public State getState(final Tunnel tunnel) {
        return currentTunnel == tunnel ? State.UP : State.DOWN;
    }

    /**
     * Get the associated {@link Statistics} for a given {@link Tunnel}.
     *
     * @param tunnel The tunnel to retrieve statistics for.
     * @return {@link Statistics} associated with the given tunnel.
     */
    @Override
    public Statistics getStatistics(final Tunnel tunnel) {
        final Statistics stats = new Statistics();
        if (tunnel != currentTunnel || currentTunnelHandle == -1)
            return stats;
        final String config = awgGetConfig(currentTunnelHandle);
        if (config == null)
            return stats;
        Key key = null;
        long rx = 0;
        long tx = 0;
        long latestHandshakeMSec = 0;
        for (final String line : config.split("\\n")) {
            if (line.startsWith("public_key=")) {
                if (key != null)
                    stats.add(key, rx, tx, latestHandshakeMSec);
                rx = 0;
                tx = 0;
                latestHandshakeMSec = 0;
                try {
                    key = Key.fromHex(line.substring(11));
                } catch (final KeyFormatException ignored) {
                    key = null;
                }
            } else if (line.startsWith("rx_bytes=")) {
                if (key == null)
                    continue;
                try {
                    rx = Long.parseLong(line.substring(9));
                } catch (final NumberFormatException ignored) {
                    rx = 0;
                }
            } else if (line.startsWith("tx_bytes=")) {
                if (key == null)
                    continue;
                try {
                    tx = Long.parseLong(line.substring(9));
                } catch (final NumberFormatException ignored) {
                    tx = 0;
                }
            } else if (line.startsWith("last_handshake_time_sec=")) {
                if (key == null)
                    continue;
                try {
                    latestHandshakeMSec += Long.parseLong(line.substring(24)) * 1000;
                } catch (final NumberFormatException ignored) {
                    latestHandshakeMSec = 0;
                }
            } else if (line.startsWith("last_handshake_time_nsec=")) {
                if (key == null)
                    continue;
                try {
                    latestHandshakeMSec += Long.parseLong(line.substring(25)) / 1000000;
                } catch (final NumberFormatException ignored) {
                    latestHandshakeMSec = 0;
                }
            }
        }
        if (key != null)
            stats.add(key, rx, tx, latestHandshakeMSec);
        return stats;
    }


    /**
     * Get the last handshake time for a given {@link Tunnel}.
     *
     * @param tunnel The tunnel to retrieve the last handshake time for.
     * @return Last handshake time in seconds (>=0), -1 if no handshake found, -2 on error, -3 if tunnel not active.
     */
    @Override
    public long getLastHandshake(final Tunnel tunnel) {
        if (tunnel != currentTunnel || currentTunnelHandle == -1)
            return -3; // Tunnel not active
        final String config = awgGetConfig(currentTunnelHandle);
        if (config == null) {
            Log.e(TAG, "Failed to get tunnel config");
            return -2;
        }

        for (final String line : config.split("\\n")) {
            if (line.startsWith("last_handshake_time_sec=")) {
                try {
                    return Long.parseLong(line.substring(24));
                } catch (final NumberFormatException ignored) {
                    Log.e(TAG, "Failed to parse last_handshake_time_sec");
                    return -2;
                }
            }
        }

        Log.e(TAG, "Failed to get last_handshake_time_sec");
        return -1;
    }

    /**
     * Set a callback to be notified when connection status changes.
     *
     * @param callback The callback to invoke on status change
     */
    public void setStatusCallback(@Nullable final StatusCallback callback) {
        this.statusCallback = callback;
    }

    /**
     * Launch a background thread to poll handshake status and determine connection state.
     * This is called after tunnel creation to wait for the first successful handshake.
     */
    private void launchStatusJob() {
        stopStatusJob();
        Log.d(TAG, "Launch status job");
        final Tunnel watchedTunnel = currentTunnel;
        final long watchedGeneration = generation;
        final long startedAt = System.currentTimeMillis();
        statusThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted() && watchedGeneration == generation) {
                final long lastHandshake = getLastHandshake(watchedTunnel);

                // Check if tunnel is no longer active (race condition protection)
                if (lastHandshake == -3L) {
                    Log.d(TAG, "Tunnel is no longer active, stopping status job");
                    break;
                }

                // 0 means no handshake yet, wait and retry
                if (lastHandshake == 0L) {
                    if (System.currentTimeMillis() - startedAt >= HANDSHAKE_WATCHDOG_MS
                            && watchdogRetries < HANDSHAKE_WATCHDOG_MAX_RETRIES) {
                        reconnectAfterStalledHandshake(watchedTunnel, watchedGeneration);
                        break;
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }

                // Only positive handshake time indicates successful connection
                // -1 may be returned if unable to parse output (doesn't mean no connection)
                // -2 indicates command execution error (also doesn't mean no connection)
                if (lastHandshake > 0L) {
                    if (statusCallback != null) {
                        statusCallback.onStatusChanged(true);
                    }
                    monitorLiveness(watchedTunnel, watchedGeneration);
                    break;
                }

                // For -1 or -2, retry after delay instead of reporting disconnected
                try {
                    Thread.sleep(1000);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "StatusJob");
        statusThread.start();
    }

    private void monitorLiveness(final Tunnel tunnel, final long watchedGeneration) {
        final StallDetector detector = new StallDetector(LIVENESS_STALL_MS, LIVENESS_MIN_TX_BYTES);
        boolean stalled = false;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(LIVENESS_POLL_MS);
                if (watchedGeneration != generation)
                    return;
                final Statistics stats = getStatistics(tunnel);
                switch (detector.onSample(System.currentTimeMillis(), stats.totalRx(), stats.totalTx())) {
                    case HEALTHY:
                        livenessRetries = 0;
                        break;
                    case RECOVERED:
                        livenessRetries = 0;
                        stalled = false;
                        if (statusCallback != null)
                            statusCallback.onStatusChanged(true);
                        break;
                    case STALLED:
                        if (!stalled) {
                            stalled = true;
                            if (statusCallback != null)
                                statusCallback.onStatusChanged(false);
                        }
                        if (livenessRetries < LIVENESS_MAX_RETRIES) {
                            reconnectAfterStalledTraffic(tunnel, watchedGeneration);
                            return;
                        }
                        break;
                    default:
                        break;
                }
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // Must not run on the status thread: the swap interrupts it.
    private void reconnectAfterStalledTraffic(final Tunnel tunnel, final long watchedGeneration) {
        new Thread(() -> {
            if (watchedGeneration != generation)
                return;
            final int attempt = ++livenessRetries;
            Log.w(TAG, "Peer silent for " + LIVENESS_STALL_MS + " ms while sending, reconnecting (attempt "
                    + attempt + '/' + LIVENESS_MAX_RETRIES + ')');
            reconnect(tunnel, watchedGeneration, 0);
        }, "LivenessWatchdog").start();
    }

    // Must not run on the status thread: the swap interrupts it.
    private void reconnectAfterStalledHandshake(final Tunnel tunnel, final long watchedGeneration) {
        new Thread(() -> {
            if (watchedGeneration != generation)
                return;
            final int attempt = ++watchdogRetries;
            Log.w(TAG, "No handshake within " + HANDSHAKE_WATCHDOG_MS + " ms, reconnecting (attempt "
                    + attempt + '/' + HANDSHAKE_WATCHDOG_MAX_RETRIES + ')');
            reconnect(tunnel, watchedGeneration, 0);
        }, "HandshakeWatchdog").start();
    }

    /**
     * Replaces a running tunnel with a fresh one, for example after a network change. The VPN
     * interface is handed over instead of being taken down, and if the new device cannot start,
     * traffic stays blocked while it is retried. Does nothing if the given tunnel is not running.
     * May block on DNS; keep off the main thread.
     *
     * @throws Exception if it failed; the tunnel then keeps its old device or is retried in the background.
     */
    public void reconnect(final Tunnel tunnel) throws Exception {
        final long request;
        synchronized (this) {
            if (tunnel != currentTunnel)
                return;
            request = ++reconnectRequests;
            watchdogRetries = 0;
            livenessRetries = 0;
            startFailures = 0;
        }
        final Exception failure = reconnect(tunnel, ANY_GENERATION, request);
        if (failure != null)
            throw failure;
    }

    // Lookups run outside the lock: a slow one must not hold up the user turning the tunnel off.
    @Nullable
    private Exception reconnect(final Tunnel tunnel, final long expectedGeneration, final long request) {
        while (true) {
            final Config config = currentConfig;
            if (tunnel != currentTunnel || config == null)
                return null;
            try {
                refreshEndpoints(config);
            } catch (final RuntimeException e) {
                Log.e(TAG, "Endpoint lookup before reconnecting failed", e);
            }
            final SplitPlan plan = splitPlan(config);
            synchronized (this) {
                if (tunnel != currentTunnel || (expectedGeneration != ANY_GENERATION && expectedGeneration != generation))
                    return null;
                // The newest request read the split settings last; an older one must not put its plan back.
                if (expectedGeneration == ANY_GENERATION && request != reconnectRequests)
                    return null;
                if (config != currentConfig)
                    continue;
                try {
                    replaceTunnel(tunnel, config, plan);
                    startFailures = 0;
                    return null;
                } catch (final Exception e) {
                    Log.e(TAG, "Reconnect failed", e);
                    if (currentTunnel == tunnel) {
                        if (currentTunnelHandle == -1)
                            retryStart(tunnel);
                        else
                            launchStatusJob();
                    }
                    return e;
                }
            }
        }
    }

    private void refreshEndpoints(final Config config) {
        final Network network = UnderlyingNetwork.find(context);
        for (final Peer peer : config.getPeers()) {
            peer.getEndpoint().ifPresent(endpoint -> endpoint.refresh(host -> {
                if (network == null)
                    throw new UnknownHostException(host);
                return network.getAllByName(host);
            }));
        }
    }

    private void replaceTunnel(final Tunnel tunnel, final Config config, final SplitPlan plan) throws Exception {
        final VpnService service = vpnService.get(0, TimeUnit.NANOSECONDS);
        service.setOwner(this);
        final String goConfig = config.toAwgUserspaceString();
        // The system routes to the new interface from here on, so the old device can go first and free its listen port.
        final ParcelFileDescriptor tun = establish(service, tunnel, config, plan);
        Log.i(TAG, "Replacing tunnel " + tunnel.getName());
        stopStatusJob();
        if (statusCallback != null)
            statusCallback.onStatusChanged(false);
        final int oldHandle;
        synchronized (stateLock) {
            if (currentTunnel != tunnel) {
                closeQuietly(tun);
                return;
            }
            oldHandle = currentTunnelHandle;
            currentTunnelHandle = -1;
            ++generation;
            closeQuietly(blockedTun);
            blockedTun = duplicate(tun);
        }
        awgTurnOff(oldHandle);
        final int handle;
        try {
            handle = startDevice(service, tunnel, tun.detachFd(), goConfig);
        } catch (final BackendException e) {
            // Without the spare descriptor the interface is gone and nothing blocks traffic, so do not claim to be up.
            if (blockedTun == null && dropDevice() != null) {
                stopService();
                tunnel.onStateChange(State.DOWN);
            }
            throw e;
        }
        if (!publish(service, tunnel, config, handle)) {
            awgTurnOff(handle);
            throw new BackendException(Reason.UNABLE_TO_START_VPN);
        }
        launchStatusJob();
    }

    private void retryStart(final Tunnel tunnel) {
        if (startFailures >= START_RETRY_DELAYS_MS.length) {
            Log.e(TAG, "Giving up on tunnel " + tunnel.getName() + ", traffic stays blocked until it is turned off or the network changes");
            return;
        }
        final long delay = START_RETRY_DELAYS_MS[startFailures++];
        final long failedGeneration = generation;
        new Thread(() -> {
            try {
                Thread.sleep(delay);
            } catch (final InterruptedException e) {
                return;
            }
            reconnect(tunnel, failedGeneration, 0);
        }, "TunnelRetry").start();
    }

    private static int startDevice(final VpnService service, final Tunnel tunnel, final int tunFd, final String goConfig)
            throws BackendException {
        final int peers = goConfig.indexOf("\npublic_key=") + 1;
        final int handle = awgTurnOn(tunnel.getName(), tunFd, peers == 0 ? goConfig : goConfig.substring(0, peers));
        if (handle < 0)
            throw new BackendException(Reason.GO_ACTIVATION_ERROR_CODE, handle);
        // Peers come after protect(): adding one sends the first handshake, which would otherwise enter the tunnel itself.
        for (final int socket : new int[]{awgGetSocketV4(handle), awgGetSocketV6(handle)}) {
            if (socket >= 0 && !service.protect(socket))
                Log.w(TAG, "Could not protect a tunnel socket");
        }
        if (peers != 0) {
            final int result = awgSetConfig(handle, goConfig.substring(peers));
            if (result < 0) {
                awgTurnOff(handle);
                throw new BackendException(Reason.GO_ACTIVATION_ERROR_CODE, result);
            }
        }
        return handle;
    }

    // False if the service went away while the device was starting; nobody else knows that device then.
    private boolean publish(final VpnService service, final Tunnel tunnel, final Config config, final int handle) {
        synchronized (stateLock) {
            if (service.destroyed)
                return false;
            currentTunnel = tunnel;
            currentConfig = config;
            currentTunnelHandle = handle;
            ++generation;
            closeQuietly(blockedTun);
            blockedTun = null;
            return true;
        }
    }

    // Returns the tunnel that was running, or null.
    @Nullable
    private Tunnel dropDevice() {
        final Tunnel tunnel;
        final int handle;
        synchronized (stateLock) {
            tunnel = currentTunnel;
            handle = currentTunnelHandle;
            currentTunnel = null;
            currentTunnelHandle = -1;
            currentConfig = null;
            ++generation;
            closeQuietly(blockedTun);
            blockedTun = null;
        }
        if (handle != -1)
            awgTurnOff(handle);
        return tunnel;
    }

    @Nullable
    private static ParcelFileDescriptor duplicate(final ParcelFileDescriptor descriptor) {
        try {
            return descriptor.dup();
        } catch (final IOException e) {
            Log.w(TAG, "Could not keep a spare descriptor", e);
            return null;
        }
    }

    private static void closeQuietly(@Nullable final ParcelFileDescriptor descriptor) {
        if (descriptor == null)
            return;
        try {
            descriptor.close();
        } catch (final IOException ignored) {
        }
    }

    /**
     * Stop the status polling thread if running.
     */
    private void stopStatusJob() {
        if (statusThread != null) {
            statusThread.interrupt();
            statusThread = null;
        }
    }

    /**
     * Get the version of the underlying amneziawg-go library.
     *
     * @return {@link String} value of the version of the amneziawg-go library.
     */
    @Override
    public String getVersion() {
        return awgVersion();
    }

    /**
     * Change the state of a given {@link Tunnel}, optionally applying a given {@link Config}.
     *
     * @param tunnel The tunnel to control the state of.
     * @param state  The new state for this tunnel. Must be {@code UP}, {@code DOWN}, or
     *               {@code TOGGLE}.
     * @param config The configuration for this tunnel, may be null if state is {@code DOWN}.
     * @return {@link State} of the tunnel after state changes are applied.
     * @throws Exception Exception raised while changing tunnel state.
     */
    @Override
    public synchronized State setState(final Tunnel tunnel, State state, @Nullable final Config config) throws Exception {
        watchdogRetries = 0;
        livenessRetries = 0;
        startFailures = 0;
        final State originalState = getState(tunnel);

        if (state == State.TOGGLE)
            state = originalState == State.UP ? State.DOWN : State.UP;
        if (state == originalState && tunnel == currentTunnel && config == currentConfig)
            return originalState;
        if (state == State.UP) {
            final Config originalConfig = currentConfig;
            final Tunnel originalTunnel = currentTunnel;
            if (currentTunnel != null)
                setStateInternal(currentTunnel, null, State.DOWN);
            try {
                setStateInternal(tunnel, config, state);
            } catch (final Exception e) {
                if (originalTunnel != null) {
                    try {
                        setStateInternal(originalTunnel, originalConfig, State.UP);
                    } catch (final Exception restoreFailure) {
                        e.addSuppressed(restoreFailure);
                    }
                }
                throw e;
            }
        } else if (state == State.DOWN && tunnel == currentTunnel) {
            setStateInternal(tunnel, null, State.DOWN);
        }
        return getState(tunnel);
    }

    private void setStateInternal(final Tunnel tunnel, @Nullable final Config config, final State state)
            throws Exception {
        Log.i(TAG, "Bringing tunnel " + tunnel.getName() + ' ' + state);

        if (state == State.UP) {
            if (config == null)
                throw new BackendException(Reason.TUNNEL_MISSING_CONFIG);

            if (VpnService.prepare(context) != null)
                throw new BackendException(Reason.VPN_NOT_AUTHORIZED);

            final VpnService service;
            if (!vpnService.isDone()) {
                Log.d(TAG, "Requesting to start VpnService");
                context.startService(new Intent(context, VpnService.class));
            }

            try {
                service = vpnService.get(2, TimeUnit.SECONDS);
            } catch (final TimeoutException e) {
                final Exception be = new BackendException(Reason.UNABLE_TO_START_VPN);
                be.initCause(e);
                throw be;
            }
            service.setOwner(this);

            if (currentTunnel != null) {
                Log.w(TAG, "Tunnel already up");
                return;
            }


            dnsRetry: for (int i = 0; i < DNS_RESOLUTION_RETRIES; ++i) {
                // Pre-resolve IPs so they're cached when building the userspace string
                for (final Peer peer : config.getPeers()) {
                    final InetEndpoint ep = peer.getEndpoint().orElse(null);
                    if (ep == null)
                        continue;
                    if (ep.getResolved().orElse(null) == null) {
                        if (i < DNS_RESOLUTION_RETRIES - 1) {
                            Log.w(TAG, "DNS host \"" + ep.getHost() + "\" failed to resolve; trying again");
                            Thread.sleep(1000);
                            continue dnsRetry;
                        } else
                            throw new BackendException(Reason.DNS_RESOLUTION_FAILURE, ep.getHost());
                    }
                }
                break;
            }

            // Build config
            final String goConfig = config.toAwgUserspaceString();

            final ParcelFileDescriptor tun = establish(service, tunnel, config, splitPlan(config));
            Log.d(TAG, "Go backend " + awgVersion());
            final int handle = startDevice(service, tunnel, tun.detachFd(), goConfig);
            if (!publish(service, tunnel, config, handle)) {
                awgTurnOff(handle);
                throw new BackendException(Reason.UNABLE_TO_START_VPN);
            }

            launchStatusJob();
        } else {
            if (currentTunnel == null) {
                Log.w(TAG, "Tunnel already down");
                return;
            }
            stopStatusJob();
            dropDevice();
            stopService();
        }

        tunnel.onStateChange(state);
    }

    private static SplitPlan splitPlan(final Config config) {
        SplitPlan plan = SplitPlan.EMPTY;
        final SplitTunnelProvider provider = splitTunnelProvider;
        if (provider != null) {
            try {
                plan = provider.getPlan(config);
            } catch (final Exception e) {
                Log.e(TAG, "Split tunnel provider failed", e);
            }
        }
        return plan;
    }

    private static ParcelFileDescriptor establish(final VpnService service, final Tunnel tunnel, final Config config,
                                                  final SplitPlan splitPlan) throws Exception {
        // Create the vpn tunnel with android API
        final VpnService.Builder builder = service.getBuilder();
        builder.setSession(tunnel.getName());

        final SplitPlan plan = splitPlan.merge(config.getInterface().getExcludedApplications(), config.getInterface().getIncludedApplications());

        for (final String app : plan.getIncludedApps()) {
            try {
                builder.addAllowedApplication(app);
            } catch (final PackageManager.NameNotFoundException e) {
                Log.w(TAG, "Skipping unknown included app " + app);
            }
        }
        for (final String app : plan.getExcludedApps()) {
            try {
                builder.addDisallowedApplication(app);
            } catch (final PackageManager.NameNotFoundException e) {
                Log.w(TAG, "Skipping unknown excluded app " + app);
            }
        }

        for (final InetNetwork addr : config.getInterface().getAddresses())
            builder.addAddress(addr.getAddress(), addr.getMask());

        for (final InetAddress addr : config.getInterface().getDnsServers())
            builder.addDnsServer(addr.getHostAddress());

        for (final String dnsSearchDomain : config.getInterface().getDnsSearchDomains())
            builder.addSearchDomain(dnsSearchDomain);

        boolean sawDefaultRoute = false;
        final java.util.List<String> includedRoutes = plan.getIncludedRoutes();
        if (includedRoutes != null) {
            for (final String route : includedRoutes) {
                try {
                    final InetNetwork net = InetNetwork.parse(route);
                    builder.addRoute(net.getAddress(), net.getMask());
                } catch (final Exception e) {
                    Log.w(TAG, "Skipping invalid included route " + route, e);
                }
            }
            Log.i(TAG, "Included " + includedRoutes.size() + " route(s) in tunnel");
        } else {
            for (final Peer peer : config.getPeers()) {
                for (final InetNetwork addr : peer.getAllowedIps()) {
                    if (addr.getMask() == 0)
                        sawDefaultRoute = true;
                    builder.addRoute(addr.getAddress(), addr.getMask());
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                for (final String route : plan.getExcludedRoutes()) {
                    try {
                        final InetNetwork net = InetNetwork.parse(route);
                        builder.excludeRoute(new IpPrefix(net.getAddress(), net.getMask()));
                    } catch (final Exception e) {
                        Log.w(TAG, "Skipping invalid excluded route " + route, e);
                    }
                }
                for (final String route : plan.getPinnedRoutes()) {
                    final InetNetwork net = InetNetwork.parse(route);
                    builder.addRoute(net.getAddress(), net.getMask());
                }
                Log.i(TAG, "Excluded " + plan.getExcludedRoutes().size() + " route(s) from tunnel");
            }
        }

        // "Kill-switch" semantics
        if (!(sawDefaultRoute && config.getPeers().size() == 1)) {
            builder.allowFamily(OsConstants.AF_INET);
            builder.allowFamily(OsConstants.AF_INET6);
        }

        builder.setMtu(config.getInterface().getMtu().orElse(1280));

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            builder.setMetered(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            service.setUnderlyingNetworks(null);

        builder.setBlocking(true);
        final ParcelFileDescriptor tun = builder.establish();
        if (tun == null)
            throw new BackendException(Reason.TUN_CREATION_ERROR);
        return tun;
    }

    private void stopService() throws ExecutionException, InterruptedException {
        final GhettoCompletableFuture<VpnService> stopping = vpnService;
        try {
            stopping.get(0, TimeUnit.NANOSECONDS).stopSelf();
        } catch (final TimeoutException ignored) { }
        // A quick UP must not reuse the dying service: its protect() no longer keeps the handshake out of the tunnel.
        final long deadline = System.currentTimeMillis() + SERVICE_STOP_TIMEOUT_MS;
        while (vpnService == stopping && stopping.isDone() && System.currentTimeMillis() < deadline)
            Thread.sleep(20);
        if (vpnService == stopping && stopping.isDone())
            Log.w(TAG, "VpnService did not stop within " + SERVICE_STOP_TIMEOUT_MS + " ms");
    }

    // Called off the main thread before establish(); may block briefly.
    public interface SplitTunnelProvider {
        SplitPlan getPlan(Config config);
    }

    /**
     * Callback for {@link GoBackend} that is invoked when {@link VpnService} is started by the
     * system's Always-On VPN mode.
     */
    public interface AlwaysOnCallback {
        void alwaysOnTriggered();
    }

    // TODO: When we finally drop API 21 and move to API 24, delete this and replace with the ordinary CompletableFuture.
    private static final class GhettoCompletableFuture<V> {
        private final LinkedBlockingQueue<V> completion = new LinkedBlockingQueue<>(1);
        private final FutureTask<V> result = new FutureTask<>(completion::peek);

        public boolean complete(final V value) {
            final boolean offered = completion.offer(value);
            if (offered)
                result.run();
            return offered;
        }

        public V get() throws ExecutionException, InterruptedException {
            return result.get();
        }

        public V get(final long timeout, final TimeUnit unit) throws ExecutionException, InterruptedException, TimeoutException {
            return result.get(timeout, unit);
        }

        public boolean isDone() {
            return !completion.isEmpty();
        }

        public GhettoCompletableFuture<V> newIncompleteFuture() {
            return new GhettoCompletableFuture<>();
        }
    }

    /**
     * {@link android.net.VpnService} implementation for {@link GoBackend}
     */
    public static class VpnService extends android.net.VpnService {
        @Nullable private volatile GoBackend owner;
        private volatile boolean destroyed;

        public Builder getBuilder() {
            return new Builder();
        }

        @Override
        public void onCreate() {
            vpnService.complete(this);
            super.onCreate();
        }

        @Override
        public void onDestroy() {
            destroyed = true;
            final GoBackend owner = this.owner;
            if (owner != null) {
                final Tunnel tunnel = owner.dropDevice();
                if (tunnel != null)
                    tunnel.onStateChange(State.DOWN);
            }
            vpnService = vpnService.newIncompleteFuture();
            super.onDestroy();
        }

        @Override
        public int onStartCommand(@Nullable final Intent intent, final int flags, final int startId) {
            vpnService.complete(this);
            if (intent == null || intent.getComponent() == null || !intent.getComponent().getPackageName().equals(getPackageName())) {
                Log.d(TAG, "Service started by Always-on VPN feature");
                if (alwaysOnCallback != null)
                    alwaysOnCallback.alwaysOnTriggered();
            }
            return super.onStartCommand(intent, flags, startId);
        }

        public void setOwner(final GoBackend owner) {
            this.owner = owner;
        }
    }
}
