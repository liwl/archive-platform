package com.archiver.console.service;

/** 当前操作人上下文。由安全过滤器设置。 */
public final class ThreadLocalOperator {

    private static final ThreadLocal<String> OPERATOR = new ThreadLocal<>();

    private ThreadLocalOperator() {}

    public static void set(String operator) {
        OPERATOR.set(operator);
    }

    public static String get() {
        String v = OPERATOR.get();
        return v == null ? "system" : v;
    }

    public static void clear() {
        OPERATOR.remove();
    }
}
