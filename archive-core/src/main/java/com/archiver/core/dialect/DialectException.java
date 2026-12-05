package com.archiver.core.dialect;

/** 方言相关异常。 */
public class DialectException extends RuntimeException {
    public DialectException(String message) { super(message); }
    public DialectException(String message, Throwable cause) { super(message, cause); }
}
