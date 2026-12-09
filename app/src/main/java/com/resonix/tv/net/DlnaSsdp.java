package com.resonix.tv.net;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * SSDP, the "who is there?" call of UPnP: send a search to the multicast address 239.255.255.250,
 * every media server answers with the address of its description.
 *
 * One object = one UDP socket. Use it from two threads: one sends ({@link #sendSearches}), one
 * listens ({@link #receiveLocation}). {@link #close} ends both. Plain Java, no Android classes.
 */
public final class DlnaSsdp implements Closeable {
    public static final String MULTICAST_ADDRESS = "239.255.255.250";
    public static final int PORT = 1900;

    /** How long {@link #receiveLocation} waits for one answer. */
    private static final int LISTEN_TIMEOUT_MS = 500;

    private static final String[] SEARCH_TARGETS = {
            "urn:schemas-upnp-org:device:MediaServer:1",
            "urn:schemas-upnp-org:service:ContentDirectory:1",
    };

    private final MulticastSocket socket;
    private final InetSocketAddress target;
    private final byte[] buffer = new byte[4096];

    /**
     * @param networkInterface the network card to send on (null = the system's choice)
     * @param host where the search goes (the multicast address; a test can use a single address)
     */
    public DlnaSsdp(NetworkInterface networkInterface, String host, int port) throws IOException {
        InetSocketAddress destination = new InetSocketAddress(InetAddress.getByName(host), port);
        MulticastSocket created = new MulticastSocket();
        try {
            created.setTimeToLive(4);
            created.setSoTimeout(LISTEN_TIMEOUT_MS);
            if (networkInterface != null) {
                try {
                    created.setNetworkInterface(networkInterface);
                } catch (IOException e) {
                    // this card cannot send multicast: the system's choice stays
                }
            }
        } catch (IOException | RuntimeException e) {
            created.close();
            throw e;
        }
        this.target = destination;
        this.socket = created;
    }

    /** Asks for media servers (twice, for two kinds of answer). UDP can lose a packet: call this a few times. */
    public void sendSearches() throws IOException {
        for (String searchTarget : SEARCH_TARGETS) {
            byte[] data = searchMessage(searchTarget).getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(data, data.length, target));
        }
    }

    /**
     * Waits up to half a second for one answer and returns the address of the server's description
     * (the LOCATION line), or null when nothing useful came. Throws when the socket was closed.
     */
    public String receiveLocation() throws IOException {
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        try {
            socket.receive(packet);
        } catch (SocketTimeoutException e) {
            return null;
        }
        return locationOf(new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8));
    }

    @Override
    public void close() {
        socket.close();
    }

    static String searchMessage(String searchTarget) {
        return "M-SEARCH * HTTP/1.1\r\n"
                + "HOST: " + MULTICAST_ADDRESS + ":" + PORT + "\r\n"
                + "MAN: \"ssdp:discover\"\r\n"
                + "MX: 2\r\n"
                + "ST: " + searchTarget + "\r\n"
                + "USER-AGENT: " + DlnaProtocol.USER_AGENT + "\r\n"
                + "\r\n";
    }

    /** The LOCATION of an answer to a search ("HTTP/1.1 200 OK ..."), or null for anything else. */
    static String locationOf(String message) {
        String[] lines = message.split("\r?\n");
        if (lines.length == 0 || !lines[0].toUpperCase(Locale.ROOT).startsWith("HTTP/1.")) return null;
        if (!lines[0].contains(" 200")) return null;
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            if (line.substring(0, colon).trim().equalsIgnoreCase("LOCATION")) {
                String value = line.substring(colon + 1).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }
}
