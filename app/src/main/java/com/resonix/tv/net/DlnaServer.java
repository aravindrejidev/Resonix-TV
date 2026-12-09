package com.resonix.tv.net;

/**
 * A media server found on the network: a DLNA / UPnP "MediaServer" that offers a ContentDirectory
 * service (Plex, Jellyfin, MiniDLNA, Synology, Windows Media Sharing ...).
 * Plain Java on purpose: the whole protocol layer runs on a computer too (tools/DlnaSelfTest.java).
 */
public final class DlnaServer {
    /** The server's unique name (its UDN, "uuid:..."): the same server keeps the same id. */
    public final String id;
    /** The name the server gives itself ("friendly name"). */
    public final String name;
    /** The server's address, for the screen and the log. */
    public final String host;
    /** Full http address that Browse requests are sent to. */
    public final String controlUrl;
    /** The exact service type the server announced, e.g. "urn:schemas-upnp-org:service:ContentDirectory:1". */
    public final String serviceType;
    /** Maker and model ("Microsoft Corporation Windows Media Player Sharing"). May be empty. */
    public final String model;

    public DlnaServer(String id, String name, String host, String controlUrl, String serviceType, String model) {
        this.id = id;
        this.name = name;
        this.host = host;
        this.controlUrl = controlUrl;
        this.serviceType = serviceType;
        this.model = model;
    }
}
