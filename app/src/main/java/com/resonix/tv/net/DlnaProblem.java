package com.resonix.tv.net;

import java.io.EOFException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Why a media-server action failed, in a few plain categories. {@link #text} is what the viewer reads. */
public enum DlnaProblem {
    SERVER_NOT_FOUND(
            "The media server was not found. Is it switched on, and is the TV on the same network?"),
    TIMEOUT(
            "The media server did not answer in time. It may be switched off, asleep, or out of Wi-Fi range."),
    REFUSED(
            "The media server refused the connection. Is media sharing (DLNA / UPnP) switched on at the server?"),
    UNREACHABLE(
            "There is no way to reach the media server. Is the TV connected to the same network?"),
    CONNECTION_LOST(
            "The connection to the media server was lost. Check the network and try again."),
    NOT_ALLOWED(
            "The media server does not let this TV browse its files. Check the server's list of allowed devices."),
    FOLDER_GONE(
            "That folder was not found on the media server. It may have been moved or removed."),
    BAD_ANSWER(
            "The media server sent an answer that this TV could not read."),
    SERVER_UNKNOWN(
            "This media server is not known any more. Go back to Network and let the TV search again."),
    OTHER(
            "The media server could not be read.");

    public final String text;

    DlnaProblem(String text) {
        this.text = text;
    }

    /** Turns the many exceptions of the network stack into one problem. */
    public static DlnaProblem classify(Throwable error) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable t = error; t != null && chain.size() < 8; t = t.getCause()) {
            chain.add(t);
        }
        for (Throwable t : chain) {
            if (t instanceof DlnaException) return ((DlnaException) t).problem;
        }
        for (Throwable t : chain) {
            if (t instanceof UnknownHostException) return SERVER_NOT_FOUND;
        }
        for (Throwable t : chain) {
            if (t instanceof NoRouteToHostException) return UNREACHABLE;
        }
        for (Throwable t : chain) {
            if (t instanceof SocketTimeoutException) return TIMEOUT;
        }
        for (Throwable t : chain) {
            String message = lower(t);
            if (message.contains("unreachable") || message.contains("no route")) return UNREACHABLE;
            if (message.contains("timed out") || message.contains("timeout")) return TIMEOUT;
            if (message.contains("refused")) return REFUSED;
        }
        for (Throwable t : chain) {
            if (t instanceof ConnectException) return UNREACHABLE;
        }
        for (Throwable t : chain) {
            if (t instanceof SocketException || t instanceof EOFException) return CONNECTION_LOST;
        }
        return OTHER;
    }

    /** One sentence for the screen. */
    public static String describe(Throwable error) {
        DlnaProblem problem = classify(error);
        if (problem != OTHER) return problem.text;
        Throwable last = error;
        for (int i = 0; i < 8 && last.getCause() != null; i++) {
            last = last.getCause();
        }
        return problem.text + " (" + last.getClass().getSimpleName() + ")";
    }

    /** A short line for the log: the category and exception class names only, no texts from the server. */
    public static String forLog(Throwable error) {
        StringBuilder names = new StringBuilder();
        Throwable t = error;
        for (int i = 0; i < 4 && t != null; i++, t = t.getCause()) {
            if (i > 0) names.append(" < ");
            names.append(t.getClass().getSimpleName());
        }
        return classify(error).name() + " [" + names + "]";
    }

    private static String lower(Throwable t) {
        String message = t.getMessage();
        return message == null ? "" : message.toLowerCase(Locale.ROOT);
    }
}
