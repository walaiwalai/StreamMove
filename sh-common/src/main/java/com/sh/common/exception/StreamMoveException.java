package com.sh.common.exception;

/**
 * @author caiWen
 * @date 2023/1/30 21:36
 */
public class StreamMoveException extends RuntimeException {
    private final ErrorCode errorCode;

    public StreamMoveException(ErrorCode errorCode) {
        super(errorCode.getMessage());
        this.errorCode = errorCode;
    }

    public StreamMoveException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public StreamMoveException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }
}
