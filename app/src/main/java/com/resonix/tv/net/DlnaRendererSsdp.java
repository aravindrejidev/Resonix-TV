package com.resonix.tv.net;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.TimeZone;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Makes the cast receiver findable: answers the "who is there?" searches (M-SEARCH) of phones and
 * announces itself (NOTIFY alive) when it starts, now and then, and says goodbye (byebye) when it stops.
 *
 * One socket on UDP port 1900, joined to the multicast group 239.255.255.250. Plain Java; the
 * self-test points it at a loopback address instead of the multicast group.
 */
public final class DlnaRendererSsdp implements Closeable {
    public static final String MULTICAST_ADDRESS = "239.255.255.250";
    public static final int PORT = 1900;

    private static final int MAX_AGE_SECONDS = 1800;
    private static final long REPEAT_ALIVE_SECONDS = 900;
    private static final int MAX_PENDING_ANSWERS = 64;

    private final String udn;
    private final String serverHeader;
    private final String[] targets; // what a search may ask for
    private final NetworkInterface networkInterface;
    private final int httpPort;
    private final MulticastSocket socket;
    private final InetSocketAddress group;
    private final ScheduledThreadPoolExecutor timer;
    private final AtomicInteger pending = new AtomicInteger();
    private final Random random = new Random();
    private volatile boolean closed;

    /** For the real network: port 1900, joined to the multicast group on [networkInterface]. */
    public static DlnaRendererSsdp forNetwork(String udn, String serverHeader, NetworkInterface networkInterface, int httpPort)
            throws IOException {
        return new DlnaRendererSsdp(udn, serverHeader, networkInterface, httpPort,
                new InetSocketAddress(PORT), MULTICAST_ADDRESS, PORT, true);
    }

    /**
     * @param bind where to listen (the self-test uses a loopback address and a free port)
     * @param groupHost where NOTIFY messages go (the multicast address; the self-test a single address)
     * @param joinGroup false in the self-test
     */
    public DlnaRendererSsdp(String udn, String serverHeader, NetworkInterface networkInterface, int httpPort,
                            InetSocketAddress bind, String groupHost, int groupPort, boolean joinGroup) throws IOException {
        this.udn = udn;
        this.serverHeader = serverHeader;
        this.networkInterface = networkInterface;
        this.httpPort = httpPort;
        List<String> all = new ArrayList<>();
        all.add("upnp:rootdevice");
        all.add(udn);
        all.add(DlnaRenderer.DEVICE_TYPE);
        Collections.addAll(all, DlnaRenderer.SERVICE_TYPES);
        this.targets = all.toArray(new String[0]);
        this.group = new InetSocketAddress(InetAddress.getByName(groupHost), groupPort);

        MulticastSocket created = new MulticastSocket(null);
        try {
            created.setReuseAddress(true);
            created.bind(bind);
            created.setSoTimeout(1000);
            created.setTimeToLive(2);
            if (networkInterface != null) {
                try {
                    created.setNetworkInterface(networkInterface);
                } catch (IOException e) {
                    // the system's choice stays
                }
            }
            if (joinGroup) {
                if (networkInterface != null) created.joinGroup(group, networkInterface);
                else created.joinGroup(group.getAddress());
            }
        } catch (IOException | RuntimeException e) {
            created.close();
            throw e;
        }
        this.socket = created;
        this.timer = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "ssdp-timer");
            thread.setDaemon(true);
            return thread;
        });
        Thread listener = new Thread(this::listen, "ssdp-listen");
        listener.setDaemon(true);
        listener.start();
        // Announce now (three times: UDP may lose one) and then every 15 minutes.
        for (int i = 0; i < 3; i++) timer.schedule(() -> announce(true), i * 400L, TimeUnit.MILLISECONDS);
        timer.scheduleAtFixedRate(() -> announce(true), REPEAT_ALIVE_SECONDS, REPEAT_ALIVE_SECONDS, TimeUnit.SECONDS);
    }

    /** The port of the listening socket (the self-test needs it). */
    public int localPort() {
        return socket.getLocalPort();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        timer.shutdownNow();
        try {
            for (int i = 0; i < 2; i++) sendNotifications(false); // goodbye
        } catch (RuntimeException ignored) {
            // nothing more to do
        }
        socket.close();
    }

    // ------------------------------------------------------------------------------------------

    private void listen() {
        byte[] buffer = new byte[2048];
        while (!closed) {
            try {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                String text = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                answerSearch(text, packet.getAddress(), packet.getPort());
            } catch (SocketTimeoutException e) {
                // just look again whether we are closed
            } catch (IOException e) {
                if (closed) return;
            } catch (RuntimeException e) {
                if (closed) return;
            }
        }
    }

    private void answerSearch(String message, InetAddress from, int port) {
        String[] lines = message.split("\r?\n");
        if (lines.length == 0 || !lines[0].toUpperCase(Locale.ROOT).startsWith("M-SEARCH")) return;
        String search = null;
        String man = null;
        int mx = 1;
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim().toUpperCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if (name.equals("ST")) search = value;
            else if (name.equals("MAN")) man = value;
            else if (name.equals("MX")) {
                try {
                    mx = Integer.parseInt(value);
                } catch (NumberFormatException ignored) {
                    mx = 1;
                }
            }
        }
        if (search == null || man == null || !man.replace("\"", "").equalsIgnoreCase("ssdp:discover")) return;

        final List<String> matches = new ArrayList<>();
        for (String target : targets) {
            if (search.equals("ssdp:all") || search.equalsIgnoreCase(target)) matches.add(target);
        }
        if (matches.isEmpty()) return;
        if (pending.get() >= MAX_PENDING_ANSWERS) return;

        // The answer comes after a random wait of up to MX seconds (at most 2), so that many
        // devices do not answer at the same moment.
        long delayMs = (long) random.nextInt(Math.max(1, Math.min(mx, 2) * 1000));
        pending.incrementAndGet();
        final InetAddress peer = from;
        final int peerPort = port;
        try {
            timer.schedule(() -> {
                pending.decrementAndGet();
                String location = locationFor(peer);
                if (location == null) return;
                for (String target : matches) {
                    String answer = "HTTP/1.1 200 OK\r\n"
                            + "CACHE-CONTROL: max-age=" + MAX_AGE_SECONDS + "\r\n"
                            + "DATE: " + date() + "\r\n"
                            + "EXT:\r\n"
                            + "LOCATION: " + location + "\r\n"
                            + "SERVER: " + serverHeader + "\r\n"
                            + "ST: " + target + "\r\n"
                            + "USN: " + usn(target) + "\r\n\r\n";
                    send(answer, new InetSocketAddress(peer, peerPort));
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            pending.decrementAndGet(); // the timer was shut down
        }
    }

    private void announce(boolean alive) {
        if (closed) return;
        sendNotifications(alive);
    }

    private void sendNotifications(boolean alive) {
        String location = alive ? locationFor(null) : "";
        if (location == null) return;
        for (String target : targets) {
            StringBuilder message = new StringBuilder("NOTIFY * HTTP/1.1\r\n");
            message.append("HOST: ").append(MULTICAST_ADDRESS).append(':').append(PORT).append("\r\n");
            if (alive) {
                message.append("CACHE-CONTROL: max-age=").append(MAX_AGE_SECONDS).append("\r\n");
                message.append("LOCATION: ").append(location).append("\r\n");
            }
            message.append("NT: ").append(target).append("\r\n");
            message.append("NTS: ").append(alive ? "ssdp:alive" : "ssdp:byebye").append("\r\n");
            message.append("SERVER: ").append(serverHeader).append("\r\n");
            message.append("USN: ").append(usn(target)).append("\r\n\r\n");
            send(message.toString(), group);
        }
    }

    private void send(String text, InetSocketAddress to) {
        try {
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(data, data.length, to));
        } catch (IOException ignored) {
            // the network may be down for a moment: the next announcement will do
        }
    }

    private String usn(String target) {
        return target.equals(udn) ? udn : udn + "::" + target;
    }

    private String locationFor(InetAddress peer) {
        InetAddress mine = addressFor(networkInterface, peer);
        if (mine == null) return null;
        return "http://" + mine.getHostAddress() + ":" + httpPort + "/desc.xml";
    }

    private static String date() {
        SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("GMT"));
        return format.format(new Date());
    }

    // ------------------------------------------------------------------------------------------
    // Network helpers
    // ------------------------------------------------------------------------------------------

    /**
     * The IPv4 address of this device that the controller [peer] can reach: the one in the same
     * network as the peer, else the first one. Null when the card has no IPv4 address.
     */
    static InetAddress addressFor(NetworkInterface card, InetAddress peer) {
        if (card == null) return null;
        InetAddress first = null;
        for (InterfaceAddress entry : card.getInterfaceAddresses()) {
            InetAddress address = entry.getAddress();
            if (!(address instanceof Inet4Address)) continue;
            if (first == null) first = address;
            if (peer instanceof Inet4Address && sameNetwork(address, entry.getNetworkPrefixLength(), peer)) return address;
        }
        return first;
    }

    private static boolean sameNetwork(InetAddress a, int prefixLength, InetAddress b) {
        byte[] x = a.getAddress();
        byte[] y = b.getAddress();
        if (x.length != y.length) return false;
        int bits = Math.max(0, Math.min(prefixLength, x.length * 8));
        for (int i = 0; i < bits; i++) {
            int mask = 0x80 >> (i % 8);
            if ((x[i / 8] & mask) != (y[i / 8] & mask)) return false;
        }
        return true;
    }

    /** The network card of the home network when the system does not say which one is in use: up, not loopback, with IPv4 and multicast. */
    public static NetworkInterface pickInterface() {
        try {
            NetworkInterface best = null;
            for (NetworkInterface card : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!card.isUp() || card.isLoopback() || card.isVirtual() || !card.supportsMulticast()) continue;
                if (addressFor(card, null) == null) continue;
                String name = card.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("eth") || name.startsWith("wlan")) return card;
                if (best == null) best = card;
            }
            return best;
        } catch (IOException e) {
            return null;
        }
    }
}
