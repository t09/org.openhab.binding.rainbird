package org.openhab.binding.rainbird.internal.net;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/**
 * Result of a manual command issued to the controller via the SIP tunnel.
 */
@NonNullByDefault
public final class RainbirdCommandResult {

    private final boolean success;
    private final int commandEcho;
    private final @Nullable Integer errorCode;
    private final @Nullable String errorMessage;
    private final boolean communicationError;

    public RainbirdCommandResult(boolean success, int commandEcho, @Nullable Integer errorCode) {
        this(success, commandEcho, errorCode, null, false);
    }

    public RainbirdCommandResult(boolean success, int commandEcho, @Nullable Integer errorCode,
            @Nullable String errorMessage, boolean communicationError) {
        this.success = success;
        this.commandEcho = commandEcho;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.communicationError = communicationError;
    }

    public boolean isSuccess() {
        return success;
    }

    public int getCommandEcho() {
        return commandEcho;
    }

    public @Nullable Integer getErrorCode() {
        return errorCode;
    }

    public @Nullable String getErrorMessage() {
        return errorMessage;
    }

    public boolean isCommunicationError() {
        return communicationError;
    }

    public String formatError(String fallback) {
        String msg = errorMessage;
        Integer code = errorCode;
        if (msg != null && !msg.isBlank()) {
            return msg;
        }
        if (code != null) {
            return String.format("%s (NAK 0x%02X)", fallback, code);
        }
        return fallback;
    }
}
