package com.tpe.slorules;

/** An SLO file the generator refuses; the message names the SLO and the field. */
public final class SloFileException extends RuntimeException {

    SloFileException(String message) {
        super(message);
    }
}
