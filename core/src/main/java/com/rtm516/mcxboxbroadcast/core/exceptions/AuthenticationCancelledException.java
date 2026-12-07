package com.rtm516.mcxboxbroadcast.core.exceptions;

public class AuthenticationCancelledException extends AuthenticationException {
    public AuthenticationCancelledException(Throwable cause) {
        super("Xbox authentication was cancelled.", cause);
    }
}
