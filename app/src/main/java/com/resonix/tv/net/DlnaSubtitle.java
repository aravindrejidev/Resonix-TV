package com.resonix.tv.net;

/** A subtitle file that a media server offers next to a video. */
public final class DlnaSubtitle {
    public static final String SRT = "srt";
    public static final String VTT = "vtt";
    public static final String SSA = "ssa";

    public final String url;
    /** One of {@link #SRT}, {@link #VTT}, {@link #SSA}. */
    public final String kind;
    public final String label;

    public DlnaSubtitle(String url, String kind, String label) {
        this.url = url;
        this.kind = kind;
        this.label = label;
    }
}
