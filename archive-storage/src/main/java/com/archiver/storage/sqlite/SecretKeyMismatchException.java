package com.archiver.storage.sqlite;

/**
 * 数据源密码解密失败。
 *
 * <p>典型触发场景：
 * <ul>
 *   <li>本地密钥与元数据库不匹配（更换过 {@code archiving.storage.secret-key}）；</li>
 *   <li>元数据库是从其他环境复制过来的；</li>
 *   <li>历史数据由早期的「进程级随机密钥」加密——服务重启后必然解不开。</li>
 * </ul>
 *
 * <p>这类失败必须<b>显式抛出</b>：早期实现里解密失败返回 {@code null}，
 * 上层于是回退到脱敏占位符 {@code ********} 并把它当成真密码发给数据库，
 * 最终报出「Access denied … (using password: YES)」——把「本地密钥丢失」
 * 伪装成「数据库密码错误」，排查方向完全跑偏。
 */
public class SecretKeyMismatchException extends RuntimeException {

    public SecretKeyMismatchException(String message) {
        super(message);
    }

    public SecretKeyMismatchException(String message, Throwable cause) {
        super(message, cause);
    }
}
