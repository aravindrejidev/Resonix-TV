package com.resonix.tv.net;

import java.io.IOException;

/** The one exception type that leaves the media-server layer. {@link #problem} says what went wrong. */
public final class DlnaException extends IOException {
    public final DlnaProblem problem;

    public DlnaException(DlnaProblem problem) {
        super(problem.text);
        this.problem = problem;
    }

    public DlnaException(DlnaProblem problem, Throwable cause) {
        super(problem.text, cause);
        this.problem = problem;
    }
}
