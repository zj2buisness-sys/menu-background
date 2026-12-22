package dev.loopmenu.music;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Something with the hub went wrong. The message is a sentence for the player. */
@SuppressWarnings("serial")
final class HubException extends IOException {
    /** The hub's own short code for the error, or "". */
    final String code;
    /** The HTTP status of the answer, or 0 if there was none. */
    final int status;

    HubException(String sentence) { this(sentence, "", 0, null); }

    HubException(String sentence, Throwable cause) { this(sentence, "", 0, cause); }

    HubException(String sentence, String code, int status, Throwable cause) {
        super(sentence, cause);
        this.code = code;
        this.status = status;
    }

    /** What a failed future carries, unwrapped, for whenComplete and handle. Never null. */
    static HubException of(Throwable t) {
        while ((t instanceof CompletionException || t instanceof ExecutionException) && t.getCause() != null) t = t.getCause();
        if (t instanceof HubException h) return h;
        if (t instanceof CancellationException) return new HubException("Cancelled.", "cancelled", 0, t);
        return new HubException("Something went wrong with the hub. Try again later.", t);
    }

    boolean cancelled() { return code.equals("cancelled"); }
}
