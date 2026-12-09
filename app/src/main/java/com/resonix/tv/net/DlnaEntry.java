package com.resonix.tv.net;

import java.util.Collections;
import java.util.List;

/** One line of a media server's folder: a folder, or a video / audio file with its address. */
public final class DlnaEntry {
    /** The server's own id of this folder or file (not a path). */
    public final String id;
    public final String title;
    public final boolean folder;
    /** Address to play the file from (http://...). Empty for a folder. */
    public final String url;
    /** MIME type from the server ("video/x-matroska"). Empty for a folder. */
    public final String mimeType;
    /** 0 when the server does not tell. */
    public final long sizeBytes;
    /** 0 when the server does not tell. */
    public final long durationMs;
    public final boolean audio;
    public final List<DlnaSubtitle> subtitles;

    public DlnaEntry(
            String id, String title, boolean folder, String url, String mimeType,
            long sizeBytes, long durationMs, boolean audio, List<DlnaSubtitle> subtitles) {
        this.id = id;
        this.title = title;
        this.folder = folder;
        this.url = url;
        this.mimeType = mimeType;
        this.sizeBytes = sizeBytes;
        this.durationMs = durationMs;
        this.audio = audio;
        this.subtitles = subtitles == null ? Collections.<DlnaSubtitle>emptyList() : subtitles;
    }
}
